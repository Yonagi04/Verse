package com.yonagi.verse.modules.identity.api;

/**
 * 账号注销后的异步分域清理参与方（独立事务且幂等，失败由 MQ 重试）。
 */
public interface UserClosedAsyncCleaner {

    /** 清理顺序（数值越小越先执行）。 */
    int order();

    /** 幂等清理已注销账号在本域的资源。 */
    void cleanClosedUser(Long userId);
}
