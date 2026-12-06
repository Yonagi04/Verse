package com.yonagi.verse.modules.usage.infra.adapter;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.usage.api.TokenUsageLookupPort;
import com.yonagi.verse.modules.usage.infra.entity.TokenUsageDO;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 用量记录只读查询适配器，向演练场工作台暴露单次尝试的结算摘要。
 */
@Component
@RequiredArgsConstructor
public class TokenUsageLookupAdapter implements TokenUsageLookupPort {

    private final TokenUsageMapper tokenUsageMapper;

    @Override
    public Optional<PlaygroundUsageSummary> findPlaygroundUsage(Long tenantId, Long userId, String requestId) {
        TokenUsageDO usage = tokenUsageMapper.selectOne(Wrappers.lambdaQuery(TokenUsageDO.class)
                .eq(TokenUsageDO::getTenantId, tenantId)
                .eq(TokenUsageDO::getUserId, userId)
                .eq(TokenUsageDO::getSource, "PLAYGROUND")
                .eq(TokenUsageDO::getRequestId, requestId)
                .last("LIMIT 1"));
        if (usage == null) {
            return Optional.empty();
        }
        return Optional.of(new PlaygroundUsageSummary(
                usage.getInputTokens(),
                usage.getOutputTokens(),
                usage.getUsageSource(),
                usage.getCostStatus(),
                usage.getEstimatedCostFen(),
                usage.getCurrency()));
    }
}
