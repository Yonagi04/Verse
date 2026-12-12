package com.yonagi.verse.modules.identity.api;

/**
 * 账号注销最终完成状态与历史补队列门控端口（例如 SkillHub 保留期门控）。
 */
public interface UserAccountCleanupGate {

    /** 判断本域清理是否已全部完成，允许标记账号资源清理完成。 */
    boolean isComplete(Long userId);

    /** 判断本域是否仍处于保留期等待中，阻止历史补队列提前重试。 */
    boolean isWaitingForRetentionPolicy(Long userId);
}
