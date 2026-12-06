package com.yonagi.verse.modules.apikey.web.dto;

import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.util.Date;

/**
 * API Key 列表项（不含完整 Key）
 *
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @date 2026/08/16
 */
@Data
public class ApiKeyListRespDTO {

    /**
     * API Key 唯一标识（业务ID）
     */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long apiKeyId;

    /**
     * Key 的备注名
     */
    private String name;

    /**
     * API Key 前缀（明文，用于识别）
     */
    private String keyPrefix;

    /**
     * 状态：0=已吊销, 1=正常, 2=已过期
     */
    private Integer status;

    /**
     * 最近使用时间
     */
    private Date lastUsedAt;

    /**
     * 过期时间（NULL=永不过期）
     */
    private Date expiresAt;

    /**
     * Key 级 RPM 上限（NULL=不限）
     */
    private Integer rateLimitRpm;

    /**
     * Key 级 TPM 上限（NULL=不限）
     */
    private Integer rateLimitTpm;

    /**
     * 创建时间
     */
    private Date createTime;
    /** 正式成本配置。 */
    private CostLimitConfig costLimit;
}
