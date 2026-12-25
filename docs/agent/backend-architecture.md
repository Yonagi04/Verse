# 后端架构与职责边界

## 模块化单体（Modular Monolith）目录规范

后端根包 `com.yonagi.verse` 统一划分为两层：**纯技术底座 `common/*`** 与 **11 个业务模块 `modules/{domain}/*`**。禁止重新引入顶层 `controller/`、`service/`、`service/impl/`、`dao/`、`dto/`、`adapter/`、`job/`、`async/`、`resilience/` 混排结构。

```text
com.yonagi.verse
├── VerseApplication.java
├── common/
│   ├── async/           # 通用 Outbox 与可靠事件发布基础设施
│   ├── cache/           # 统一查询缓存切面、写失效拦截器与目录校验
│   ├── config/          # 全局框架配置（Security、MyBatis-Plus、Web、Redis、S3 等）
│   ├── constant/        # 全局常量与缓存键前缀
│   ├── convention/      # Result、基础错误码、业务异常体系
│   ├── enums/           # 跨模块稳定基础枚举（如 RoleEnum）
│   ├── messaging/       # 通用 SMS/Email 外发记录、重试与投递工作器
│   ├── persistence/     # BaseDO、审计字段自动填充等持久层底座
│   ├── resilience/      # 通用熔断与限流抽象
│   ├── security/        # 认证上下文、JWT/API Key/OpenAPI Key 过滤器及安全端口 SPI
│   ├── util/            # 纯工具类（加密、Snowflake、周期日历、数字解析等）
│   ├── validation/      # 通用分页与参数校验规则
│   └── web/             # 全局异常处理、请求上下文提取与脱敏工具
└── modules/{domain}/    # identity, tenant, openapi, notification, apikey, usage, llm, budget, playground, skillhub, billing
    ├── api/             # 模块对外公开契约（Port/SPI、事件、值对象、公共错误码）
    ├── web/             # @RestController 与 web/dto（请求/响应 DTO）
    ├── service/         # 具体业务用例 @Service 与模块内协作组件
    ├── domain/          # 领域策略、状态机、错误码枚举与值对象
    ├── infra/           # entity(@TableName)、mapper(@Mapper)、projection、adapter、config、messaging、provider、resilience
    └── job/             # 定时补偿与后台任务
```

### 11 模块无环依赖拓扑（DAG）

跨模块依赖必须保持严格无环，且**只允许访问目标模块的 `modules.{domain}.api` 包**；下游需要反向触发上游能力时，由上游在自身 `api` 包定义 SPI，由下游在 `infra/adapter` 或 `service` 实现：

```text
common (Layer 0, 零业务模块依赖)
identity (Layer 1)
  <- openapi (Layer 2, -> identity.api)
  <- tenant (Layer 2)
       <- notification (Layer 3)
       <- apikey (Layer 4)
            <- usage (Layer 5)
                 <- llm (Layer 6)
                      <- budget (Layer 7, -> identity/tenant/notification/apikey/usage/llm.api)
                      <- playground (Layer 8, -> identity/tenant/usage/llm.api，不依赖 budget)
       <- skillhub (Layer 9, -> identity/tenant/notification.api)
       <- billing (Layer 10, -> tenant.api，通过 tenant.api SPI 反向暴露支付能力)
```

上述全部边界由 `ArchitectureRulesTest` 的 10 条硬阻断 ArchUnit 规则在 `mvn test` 阶段自动强制校验。

## 依赖方向

常规业务请求遵循：

```text
web (Controller) -> service (Use Case) -> domain (Policy / Port) -> infra (Mapper / Adapter)
```

- `web`：请求绑定、Bean Validation、认证上下文接入、调用用例、返回响应；禁止直接依赖 `infra.mapper` 或 `infra.entity`。
- `service`：用例编排、业务不变量、权限判断和事务边界；禁止依赖 `jakarta.servlet.*`。
- `infra.mapper`：持久化查询与原子更新，必须标注 `@Mapper`，不承载业务决策，禁止依赖 `web` 或 HTTP DTO（复杂联表返回 `infra.projection`）。
- `infra.entity`：数据库结构映射（`@TableName`），不作为 HTTP 请求或响应模型。
- `infra.provider` / `infra.adapter`：Provider 协议转换、能力适配、上游错误归一化及跨模块端口实现。
- `common.async` / `modules.*.infra.messaging`：事件契约、Outbox 发布、消费、重试、幂等和死信处理。
- `common`：真正跨领域且稳定的基础能力，禁止反向依赖任何 `modules.*` 业务代码。

## Controller 基准

- 所有 `@RestController` 必须位于 `modules.{domain}.web` 包，并按子域保持单一职责（禁止堆砌跨子域巨型控制器）。
- Controller 保持薄：不得编写查询、事务、缓存、Provider 选择或复杂业务分支。
- 使用 `web/dto` 请求/响应 DTO，边界输入使用 Jakarta Validation。
- 身份信息取自可信认证上下文，不能相信请求体中的 userId/tenantId 所有权声明。
- Controller 不捕获通用异常转换成功结果；统一交给 `GlobalExceptionHandler`。
- 文件上传、流式响应和协议透传需显式设置媒体类型、大小限制、取消与异常行为。

## Service 与领域逻辑

- Service 以用例命名和组织，直接编写具体 `@Service` 类，避免演变成包含整个领域所有行为的 God Service。
- 事务放在 Service 用例边界；事务方法应明确读写范围和锁/并发策略。
- 复杂且可独立测试的判断提取为 `domain` 策略或值对象，不塞入 Controller、Mapper 或 Util。
- 禁止继承 MyBatis-Plus `IService` / `ServiceImpl` 泄漏持久化能力；统一通过构造器注入 `Mapper` 或跨模块 `.api` Port。
- 接口只在跨模块契约（`api/`）、多实现策略或外部端口扩展点时创建，不得为单实现 Service 创建无意义的 1:1 `*ServiceImpl` 和 `service.impl` 包。
- 敏感账号变更序列化切面使用显式注解 `@UserSecuritySerialized`；`@QueryCached` 在需要稳定监控指标标签时使用显式 `name` 属性。

## LLM Provider 边界

稳定流程应为：

```text
web (Controller) -> service (Forward Use Case) -> DefaultModelResolver -> infra.provider Adapter -> Provider
```

Provider Adapter 负责：

- 项目请求与上游请求的互转；
- 上游响应与项目响应的互转；
- Provider 特有鉴权、协议和错误映射；
- 声明并实现真实支持的模型能力。

Provider Adapter 不负责全局租户权限、计费策略、通用缓存、数据库事务或全局路由。重试必须判断幂等性和重复计费风险。

## 事务、外部调用与异步

- 不在长数据库事务中调用 LLM、S3、OAuth 或其他远程系统；确需如此必须说明一致性理由和超时风险。
- 跨数据库与消息的一致性优先沿用现有 Outbox 机制，不自行发明“双写后补偿”。
- 消费者默认可能重复收到消息，必须设计幂等键、原子状态转换和可观察的失败处理。
- 异步任务不得依赖请求线程中的 ThreadLocal 上下文；必要身份和租户快照进入明确事件契约。
- 定时任务和重试必须有界，支持并发抢占保护，并暴露失败、积压和延迟指标。

## 外部系统基准

每个外部调用应明确：连接/响应超时、可重试错误、最大重试、熔断或限流、降级、取消、资源释放和监控。日志必须脱敏 Authorization、API Key、隐私字段和可能含敏感信息的完整 Prompt/Response。
