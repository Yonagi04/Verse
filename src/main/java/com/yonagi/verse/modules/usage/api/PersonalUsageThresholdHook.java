package com.yonagi.verse.modules.usage.api;

/**
 * 个人模型用量日汇总更新后的费用提醒触发钩子，由预算域实现。
 */
public interface PersonalUsageThresholdHook {

    /** 在持有用户资源锁的当前事务内评估并捕获是否达到个人费用阈值。 */
    void capture(Long userId);
}
