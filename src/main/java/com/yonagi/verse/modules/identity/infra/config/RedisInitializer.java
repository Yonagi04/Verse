package com.yonagi.verse.modules.identity.infra.config;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.projection.UserRedisInitProjection;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 存量用户数据 Redis 初始化器。
 *
 * <p>在多实例启动互斥保护下，按主键游标分页同步未删除用户的用户名布隆过滤器
 * 以及手机号/邮箱集合（Set 通过 Pipeline 批量写入），避免深分页与逐行网络往返。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(1)
public class RedisInitializer implements CommandLineRunner {

    private static final int BATCH_SIZE = 1000;
    private static final long LOCK_WAIT_SECONDS = 30L;

    private final UserMapper userMapper;
    private final RBloomFilter<String> usernameBloomFilter;
    private final RedissonClient redissonClient;
    private final StringRedisTemplate stringRedisTemplate;

    @Override
    public void run(String... args) {
        if (allInitialized()) {
            log.info("存量数据已完成初始化，跳过同步");
            return;
        }

        RLock lock = redissonClient.getLock(RedisKeyConstant.INIT_REDIS_LOCK_KEY);
        boolean acquired = false;
        try {
            // 不指定固定 leaseTime，启用 Redisson watchdog 自动续期并在进程崩溃后自动释放。
            acquired = lock.tryLock(LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
            if (!acquired) {
                if (allInitialized()) {
                    log.info("其他实例已完成存量数据初始化，跳过同步");
                } else {
                    log.warn("未能在 {}s 内获取存量数据初始化锁，跳过本次同步以避免阻塞启动", LOCK_WAIT_SECONDS);
                }
                return;
            }

            boolean bloomInitialized = isInitialized(RedisKeyConstant.INIT_BLOOM_FILTER_FLAG_KEY);
            boolean emailSetInitialized = isInitialized(RedisKeyConstant.INIT_EMAIL_SET_FLAG_KEY);
            boolean phoneSetInitialized = isInitialized(RedisKeyConstant.INIT_PHONE_SET_FLAG_KEY);
            if (bloomInitialized && emailSetInitialized && phoneSetInitialized) {
                log.info("存量数据已完成初始化，跳过同步");
                return;
            }
            syncUsers(bloomInitialized, emailSetInitialized, phoneSetInitialized);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("等待存量数据初始化锁时被中断，跳过本次同步");
        } finally {
            if (acquired) {
                try {
                    // unlock 原子校验持锁线程，避免前置远程查询及解锁异常覆盖主异常或中断启动。
                    lock.unlock();
                } catch (RuntimeException ex) {
                    log.warn("释放存量数据初始化锁失败: key={}, type={}",
                            RedisKeyConstant.INIT_REDIS_LOCK_KEY, ex.getClass().getSimpleName(), ex);
                }
            }
        }
    }

    private void syncUsers(boolean bloomInitialized, boolean emailSetInitialized, boolean phoneSetInitialized) {
        log.info("开始将存量用户数据同步到缓存...");
        long startTime = System.currentTimeMillis();
        long afterId = 0L;
        int totalSynced = 0;

        while (true) {
            List<UserRedisInitProjection> users = userMapper.selectRedisInitBatch(afterId, BATCH_SIZE);
            if (users.isEmpty()) {
                break;
            }

            List<SetEntry> setEntries = collectSetEntries(users, emailSetInitialized, phoneSetInitialized);
            if (!setEntries.isEmpty()) {
                writeSetBatch(setEntries);
            }

            if (!bloomInitialized) {
                for (UserRedisInitProjection user : users) {
                    if (user.username() != null) {
                        usernameBloomFilter.add(user.username());
                    }
                }
            }

            totalSynced += users.size();
            afterId = users.get(users.size() - 1).id();

            if (users.size() < BATCH_SIZE) {
                break;
            }
        }

        if (!bloomInitialized) {
            redissonClient.getBucket(RedisKeyConstant.INIT_BLOOM_FILTER_FLAG_KEY).set("1");
        }
        if (!emailSetInitialized) {
            redissonClient.getBucket(RedisKeyConstant.INIT_EMAIL_SET_FLAG_KEY).set("1");
        }
        if (!phoneSetInitialized) {
            redissonClient.getBucket(RedisKeyConstant.INIT_PHONE_SET_FLAG_KEY).set("1");
        }

        log.info("存量数据同步完成，共同步 {} 条，布隆过滤器={}, 邮箱SET={}, 手机号SET={}, 耗时 {}ms",
                totalSynced, !bloomInitialized, !emailSetInitialized, !phoneSetInitialized,
                System.currentTimeMillis() - startTime);
    }

    private List<SetEntry> collectSetEntries(List<UserRedisInitProjection> users,
                                             boolean emailSetInitialized,
                                             boolean phoneSetInitialized) {
        if (emailSetInitialized && phoneSetInitialized) {
            return List.of();
        }
        List<SetEntry> entries = new ArrayList<>(users.size() * 2);
        for (UserRedisInitProjection user : users) {
            if (user.userId() == null) {
                continue;
            }
            String userIdStr = user.userId().toString();
            if (!phoneSetInitialized && user.phoneHash() != null) {
                entries.add(new SetEntry(RedisKeyConstant.USER_PHONE_KEY + user.phoneHash(), userIdStr));
            }
            if (!emailSetInitialized && user.emailHash() != null) {
                entries.add(new SetEntry(RedisKeyConstant.USER_EMAIL_COUNT_KEY + user.emailHash(), userIdStr));
            }
        }
        return entries;
    }

    private void writeSetBatch(List<SetEntry> entries) {
        stringRedisTemplate.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> Object execute(RedisOperations<K, V> operations) throws DataAccessException {
                RedisOperations<String, String> stringOps = (RedisOperations<String, String>) operations;
                for (SetEntry entry : entries) {
                    stringOps.opsForSet().add(entry.key(), entry.member());
                }
                return null;
            }
        });
    }

    private boolean allInitialized() {
        return isInitialized(RedisKeyConstant.INIT_BLOOM_FILTER_FLAG_KEY)
                && isInitialized(RedisKeyConstant.INIT_EMAIL_SET_FLAG_KEY)
                && isInitialized(RedisKeyConstant.INIT_PHONE_SET_FLAG_KEY);
    }

    private boolean isInitialized(String key) {
        return redissonClient.getBucket(key).isExists();
    }

    private record SetEntry(String key, String member) {
    }
}
