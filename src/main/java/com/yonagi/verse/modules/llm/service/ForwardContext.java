package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 转发上下文 — 一次上游调用的必要信息，抽象出 provider 协议差异。
 *
 * @author Yonagi
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ForwardContext {

    /**
     * 上游 API 地址（如 https://api.openai.com/v1）
     */
    private String apiUrl;

    /**
     * 上游真实 API Key（已 AES 解密）
     */
    private String apiKey;

    /**
     * 上游模型名（替换请求体中的 model 字段）
     */
    private String modelName;

    /**
     * 原始请求体（OpenAI 兼容 JSON）
     */
    private String body;

    /** 客户端操作。 */
    private ModelOperation operation;

    /** 显式绑定的上游协议。 */
    private UpstreamProtocol protocol;

    /** 服务供应商标识。 */
    private String provider;

    /** 已验证的供应商设置 JSON。 */
    private String providerSettings;

    /** 当前租户方案允许的媒体上传字节上限（可空，非空时与平台全局上限取小值）。 */
    private Integer maxUploadBytes;

    /** 当前租户方案允许的媒体输出字节上限（可空，非空时与平台全局上限取小值）。 */
    private Integer maxOutputBytes;

    /** 当前租户方案允许的图片 JSON 响应字节上限（可空，非空时与平台全局上限取小值）。 */
    private Integer maxImageJsonBytes;
}
