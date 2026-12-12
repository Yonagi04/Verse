package com.yonagi.verse.modules.budget.infra.entity;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;
import java.math.BigDecimal;
/** 成本预算持久化记录。 */
@Data
@TableName("t_cost_budget_invocation")
public class CostBudgetInvocationDO {
    /** 调用接管主键。 */
    private Long id;
    /** 租户标识。 */
    private Long tenantId;
    /** 原调用用户，不随 Key 当前归属变化。 */
    private Long originalUserId;
    /** 采集时核账代次，零保留旧预算恢复语义。 */
    private Long reconciliationGeneration;
    /** 核账归属：CLEAR、TRACKING 或 CASE。 */
    private String reconciliationDisposition;
    /** Key 标识。 */
    private Long apiKeyId;
    /** API_KEY 或 PLAYGROUND。 */
    private String source;
    /** 唯一逻辑请求标识。 */
    private String requestId;
    /** 预分配终态标识。 */
    private String eventId;
    /** 原始请求开始时间。 */
    private LocalDateTime requestStartedAt;
    /** 执行实例标识。 */
    private String ownerId;
    /** 本次进程启动代次。 */
    private String ownerGeneration;
    /** 执行或终态状态。 */
    private String state;
    /** 租约结束。 */
    private LocalDateTime leaseUntil;
    /** 最近执行心跳。 */
    private LocalDateTime lastHeartbeatAt;
    /** 恢复原因。 */
    private String lastErrorCode;
    /** 首个真实终态失败阶段；恢复观察不占据此字段。 */
    private String failureStage;
    /** 首个真实终态错误码，后续恢复不得覆盖。 */
    private String failureCode;
    /** 更新时间。 */
    private LocalDateTime updateTime;
}
