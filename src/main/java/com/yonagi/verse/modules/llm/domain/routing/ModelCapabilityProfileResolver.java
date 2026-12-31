package com.yonagi.verse.modules.llm.domain.routing;

import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 三层模型能力画像解析器：租户显式覆写 &gt; 平台内置先验目录 &gt; 元数据自动启发式推断。
 *
 * <p>解决多租户 BYOK 场景下异构模型与私有模型的冷启动难题，无需管理员逐一手动填分即可生效。</p>
 */
@Component
public class ModelCapabilityProfileResolver {

    private static final Pattern TIER4_HINT = Pattern.compile(
            "(?:(?<![a-z0-9])r1(?![a-z0-9])(?!.*(?:distill|1\\.5b|7b|8b|14b))|(?<![a-z0-9])(?:reasoner|thinking|qwq|o1|o3|o4|opus)(?![a-z0-9])|(?<![a-z0-9])gpt-5(?:\\.\\d++)?(?!-(?:mini|nano))(?![a-z0-9.]))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TIER1_HINT = Pattern.compile(
            "(?:(?<![a-z0-9])(?:mini|nano|lite|turbo|flash|haiku|air)(?![a-z0-9])|(?<![a-z0-9])(?:0\\.5|1\\.5|[1-9]|1[0-4])b(?![a-z0-9]))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TIER3_HINT = Pattern.compile(
            "(?:(?<![a-z0-9])(?:sonnet|pro|max)(?![a-z0-9])|gpt-4o|gpt-4\\.1|(?<![a-z0-9])(?:110b|235b|405b|480b)(?![a-z0-9])|maverick|kimi-k2|coder-plus|minimax-(?:text-01|m1))",
            Pattern.CASE_INSENSITIVE);

    private final ModelCatalogLookup catalogLookup;

    public ModelCapabilityProfileResolver(ModelCatalogLookup catalogLookup) {
        this.catalogLookup = catalogLookup;
    }

    /**
     * 解析单个候选模型的最终能力画像。
     *
     * @param candidate            候选模型静态视图
     * @param relativePricePercent 该模型在租户已定价模型中的价格分位（0.0~1.0；未定价传 {@code null}）
     * @return 融合后的模型能力画像
     */
    public ModelCapabilityProfile resolve(RouteCandidateDescriptor candidate, Double relativePricePercent) {
        Optional<ModelCatalogEntry> catalogHit = catalogLookup.match(candidate.provider(), candidate.modelName());

        int baseTier;
        int baseGeneral;
        int baseReasoning;
        int baseCoding;
        int baseSpeed;
        String baseSource;

        if (catalogHit.isPresent()) {
            ModelCatalogEntry entry = catalogHit.get();
            baseTier = entry.tier();
            baseGeneral = entry.generalScore();
            baseReasoning = entry.reasoningScore();
            baseCoding = entry.codingScore();
            baseSpeed = entry.speedScore();
            baseSource = ModelCapabilityProfile.SOURCE_CATALOG;
        } else {
            HeuristicBase heuristic = inferHeuristic(candidate, relativePricePercent);
            baseTier = heuristic.tier();
            baseGeneral = heuristic.general();
            baseReasoning = heuristic.reasoning();
            baseCoding = heuristic.coding();
            baseSpeed = heuristic.speed();
            baseSource = ModelCapabilityProfile.SOURCE_HEURISTIC;
        }

        boolean hasOverride = candidate.overrideTier() != null
                || candidate.overrideGeneralScore() != null
                || candidate.overrideReasoningScore() != null
                || candidate.overrideCodingScore() != null;

        int finalTier = candidate.overrideTier() != null ? clamp(candidate.overrideTier(), 1, 4) : baseTier;
        int finalGeneral = candidate.overrideGeneralScore() != null
                ? clamp(candidate.overrideGeneralScore(), 0, 100) : baseGeneral;
        int finalReasoning = candidate.overrideReasoningScore() != null
                ? clamp(candidate.overrideReasoningScore(), 0, 100) : baseReasoning;
        int finalCoding = candidate.overrideCodingScore() != null
                ? clamp(candidate.overrideCodingScore(), 0, 100) : baseCoding;
        int boost = clamp(candidate.priorityBoost(), -20, 20);
        String source = hasOverride ? ModelCapabilityProfile.SOURCE_TENANT_OVERRIDE : baseSource;

        return new ModelCapabilityProfile(
                finalTier, finalGeneral, finalReasoning, finalCoding, baseSpeed, boost, source);
    }

    private HeuristicBase inferHeuristic(RouteCandidateDescriptor candidate, Double relativePricePercent) {
        String modelName = candidate.modelName() == null ? "" : candidate.modelName().toLowerCase(Locale.ROOT);
        boolean hasReasoningTag = candidate.hasTag(RequestFeatureExtractor.TAG_REASONING);

        int tier;
        int general;
        int reasoning;
        int coding;
        int speed;

        if (hasReasoningTag || TIER4_HINT.matcher(modelName).find()) {
            tier = 4;
            general = 86;
            reasoning = 90;
            coding = 86;
            speed = 65;
        } else if (TIER1_HINT.matcher(modelName).find()) {
            tier = 1;
            general = 70;
            reasoning = 64;
            coding = 70;
            speed = 92;
        } else if (TIER3_HINT.matcher(modelName).find()) {
            tier = 3;
            general = 86;
            reasoning = 82;
            coding = 86;
            speed = 76;
        } else {
            tier = 2;
            general = 78;
            reasoning = 74;
            coding = 78;
            speed = 82;
        }

        if (candidate.contextWindow() != null && candidate.contextWindow() >= 128_000L) {
            general = Math.min(95, general + 3);
        }
        if (relativePricePercent != null) {
            if (relativePricePercent >= 0.75D && tier < 3) {
                tier = 3;
                general = Math.min(92, general + 6);
                reasoning = Math.min(90, reasoning + 6);
                coding = Math.min(92, coding + 6);
                speed = Math.max(60, speed - 6);
            } else if (relativePricePercent <= 0.25D && tier == 2) {
                tier = 1;
                speed = Math.min(95, speed + 6);
            }
        }
        return new HeuristicBase(tier, general, reasoning, coding, speed);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private record HeuristicBase(int tier, int general, int reasoning, int coding, int speed) {
    }
}
