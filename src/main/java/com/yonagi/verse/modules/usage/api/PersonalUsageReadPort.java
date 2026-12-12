package com.yonagi.verse.modules.usage.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 个人模型周期费用只读端口，供个人消费告警模块在持锁事务内评估阈值与查询周期明细。
 */
public interface PersonalUsageReadPort {

    /** 查询指定用户在 `[from, to]` 闭区间内的逐日汇总与处理完备性快照。 */
    Snapshot snapshot(Long userId, LocalDate from, LocalDate to);

    /** 查询指定用户在 `[from, toExclusive)` 周期内的已知费用及完备状态。 */
    Optional<PeriodCost> periodCost(Long userId, LocalDate from, LocalDate toExclusive);

    /** 个人模型按日汇总与投影完备性快照。 */
    record Snapshot(
            /** 已入库并完成处理的逐日汇总。 */ Map<LocalDate, DailyUsage> days,
            /** 当前统计处理是否可用。 */ String availability,
            /** 当前范围最近汇总时间。 */ LocalDateTime updatedAt,
            /** 最老未完成工作项的年龄秒。 */ Long lagSeconds,
            /** 是否存在同一逻辑请求的矛盾事实。 */ boolean conflict,
            /** 是否存在无法归属日期的调用。 */ boolean undated,
            /** 已入库但尚未处理完成的日期，包含缺少工作项的调用。 */ Set<LocalDate> incomplete) {
        public boolean invalid() {
            return conflict || undated;
        }

        /** 不认证过去是否漏记，只判断已入库调用是否处理完成；费用可计算性另行判断。 */
        public boolean complete(LocalDate date) {
            return "READY".equals(availability) && !invalid() && !incomplete.contains(date);
        }
    }

    /** 单日个人模型用量与已知费用汇总。 */
    record DailyUsage(
            /** 当日成功逻辑调用数。 */ long successCount,
            /** 当日已知预估费用，单位分。 */ BigDecimal knownCostFen,
            /** 当日费用未知的逻辑调用数。 */ long unknownCostCount) {
    }

    /** 周期已知费用与完备性快照。 */
    record PeriodCost(
            /** 周期内已知费用下界（分），保持原始精度。 */ BigDecimal knownCostFen,
            /** 已入库调用是否均已处理且费用可确定。 */ boolean complete) {
    }
}
