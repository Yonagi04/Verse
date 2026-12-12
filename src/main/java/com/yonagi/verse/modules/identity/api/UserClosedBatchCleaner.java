package com.yonagi.verse.modules.identity.api;

/**
 * 账号注销分批删除参与方，在投影锁与用户资源锁持有期间执行单批幂等删除。
 */
public interface UserClosedBatchCleaner {

    /**
     * 执行单批清理。
     *
     * @param userId 已注销用户 ID
     * @return {@code true} 表示仍有待续跑批次，{@code false} 表示本域当前已清空
     */
    boolean cleanBatch(Long userId);
}
