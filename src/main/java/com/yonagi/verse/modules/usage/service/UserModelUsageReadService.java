package com.yonagi.verse.modules.usage.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.usage.infra.entity.UserModelUsageDailyDO;
import com.yonagi.verse.modules.usage.infra.mapper.UserModelUsageDailyMapper;
import com.yonagi.verse.modules.usage.infra.mapper.UserModelUsageProjectionMapper;
import com.yonagi.verse.common.util.BudgetPeriodResolver;
import com.yonagi.verse.modules.usage.api.PersonalUsageReadPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** 按本人实时读取有界日汇总，不缓存；只判断已入库调用的处理进度。 */
@Service @RequiredArgsConstructor
public class UserModelUsageReadService implements PersonalUsageReadPort {
    private final UserModelUsageDailyMapper daily;
    private final UserModelUsageProjectionMapper work;
    private final UserModelUsageAccessPolicy access;
    private final BudgetPeriodResolver time;

    @Override
    public Snapshot snapshot(Long userId,LocalDate from,LocalDate to) {
        var rows=daily.selectList(Wrappers.lambdaQuery(UserModelUsageDailyDO.class)
                .eq(UserModelUsageDailyDO::getUserId,userId)
                .ge(UserModelUsageDailyDO::getUsageDate,from).le(UserModelUsageDailyDO::getUsageDate,to));
        Map<LocalDate,DailyUsage> days=new HashMap<>();
        LocalDateTime updatedAt=null;
        for (var row:rows) {
            days.put(row.getUsageDate(),new DailyUsage(row.getSuccessCount(),row.getKnownCostFen(),row.getUnknownCostCount()));
            if (row.getUpdatedAt()!=null && (updatedAt==null || row.getUpdatedAt().isAfter(updatedAt))) updatedAt=row.getUpdatedAt();
        }
        var incomplete=work.incompleteDates(userId,from.atStartOfDay(),to.plusDays(1).atStartOfDay());
        boolean conflict=work.hasConflict(userId), undated=work.hasUndated(userId);
        var oldest=work.oldest(userId);
        long lag=oldest==null ? 0L : Math.max(0,Duration.between(oldest,time.local(time.now())).getSeconds());
        return new Snapshot(Map.copyOf(days),access.collecting() ? "READY" : "UNAVAILABLE",updatedAt,lag,
                conflict,undated,Set.copyOf(incomplete));
    }

    /** 调用者持有用户锁；费用只比较已知累计，未知费用不按零费用宣称完整。 */
    @Override
    @Transactional(propagation=Propagation.MANDATORY,rollbackFor=Exception.class)
    public Optional<PersonalUsageReadPort.PeriodCost> periodCost(Long userId,LocalDate from,LocalDate toExclusive) {
        if (!access.collecting()) return Optional.empty();
        var snapshot=snapshot(userId,from,toExclusive.minusDays(1));
        if (snapshot.conflict() || !"READY".equals(snapshot.availability())) return Optional.empty();
        BigDecimal known=snapshot.days().values().stream().map(DailyUsage::knownCostFen).reduce(BigDecimal.ZERO,BigDecimal::add);
        boolean complete=snapshot.days().values().stream().allMatch(row -> row.unknownCostCount()==0);
        for (var date=from;!date.isAfter(time.local(time.now()).toLocalDate()) && date.isBefore(toExclusive);date=date.plusDays(1))
            complete &= snapshot.complete(date);
        return Optional.of(new PersonalUsageReadPort.PeriodCost(known,complete));
    }
}
