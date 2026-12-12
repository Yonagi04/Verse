package com.yonagi.verse.modules.usage.api;

import java.time.LocalDate;

/**
 * 个人日用量投影修正通知端口，供补账更正后标记目标日重算。
 */
public interface PersonalUsageProjectionPort {

    /** 标记指定用户在目标日期的个人日汇总需要重新汇总。 */
    void correctedDay(Long userId, LocalDate day);
}
