package com.yonagi.verse.modules.tenant.web.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/01 10:15
 */
@Data
public class TenantCloseReqDTO {

    @NotBlank
    private String disableToken;

    @NotBlank
    private String confirmText;
}
