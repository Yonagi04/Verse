package com.yonagi.verse.modules.tenant.infra.projection;

import lombok.Data;
import lombok.experimental.Accessors;

import java.util.Date;

/**
 * 租户邀请码分页列表行投影。
 */
@Data
@Accessors(chain = true)
public class TenantInviteListProjection {

    /** 邀请码记录主键 ID。 */
    private Long id;

    /** 邀请码字符串。 */
    private String code;

    /** 创建者用户 ID。 */
    private Long createdBy;

    /** 创建者用户名。 */
    private String createdByUsername;

    /** 累计使用次数。 */
    private Integer usageCount;

    /** 是否激活（0=停用，1=启用）。 */
    private Integer isActive;

    /** 过期时间。 */
    private Date expiresAt;

    /** 创建时间。 */
    private Date createTime;
}
