package com.yonagi.verse.modules.identity.service;

import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.common.cache.NoQueryAccess;

import cn.hutool.core.bean.BeanUtil;
import com.yonagi.verse.common.cache.QueryCached;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import com.yonagi.verse.modules.identity.infra.entity.LoginHistoryDO;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.LoginHistoryMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.web.dto.LoginHistoryRespDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/09 18:38
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class LoginHistoryService {

    private final LoginHistoryMapper loginHistoryMapper;
    private final StringRedisTemplate stringRedisTemplate;
    private final UserMapper userMapper;

    @QueryCached(name = "LoginHistoryServiceImpl.getLoginHistoryList", keyPrefix = USER_LOGIN_HISTORY_KEY, seconds = HOURS_1, access = NoQueryAccess.class,
            tables = {"t_user", "t_login_history"})
    public LoginHistoryRespDTO getLoginHistoryList(Long userId, Integer pageNum, Integer pageSize) {
        if (pageNum == null) {
            pageNum = 1;
        }
        if (pageSize == null) {
            pageSize = 10;
        }
        PaginationPolicy.validate(pageNum, pageSize);
        UserDO userDO = userMapper.selectOne(Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getUserId, userId));
        Date createTime = userDO.getCreateTime();
        Page<LoginHistoryDO> page = loginHistoryMapper.selectPage(new Page<>(pageNum, pageSize), Wrappers.lambdaQuery(LoginHistoryDO.class)
                .eq(LoginHistoryDO::getUserId, userId)
                .ge(LoginHistoryDO::getLoginTime, createTime)
                .orderByDesc(LoginHistoryDO::getLoginTime));

        LoginHistoryRespDTO respDTO = buildRespDTO(page, pageNum, pageSize);
        return respDTO;
    }

    private LoginHistoryRespDTO buildRespDTO(Page<LoginHistoryDO> page, Integer pageNum, Integer pageSize) {
        List<LoginHistoryDO> records = page.getRecords();
        List<LoginHistoryRespDTO.LoginHistoryInfo> historyInfos = new ArrayList<>();
        for (LoginHistoryDO loginHistoryDO : records) {
            historyInfos.add(BeanUtil.copyProperties(loginHistoryDO, LoginHistoryRespDTO.LoginHistoryInfo.class));
        }

        LoginHistoryRespDTO respDTO = new LoginHistoryRespDTO();
        respDTO.setTotal(page.getTotal());
        respDTO.setTotalPages(page.getPages());
        respDTO.setPage(pageNum);
        respDTO.setPageSize(pageSize);
        respDTO.setHistoryInfos(historyInfos);
        return respDTO;
    }
}
