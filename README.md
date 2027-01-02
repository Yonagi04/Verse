# Verse Gateway

> 面向多租户团队的统一 LLM 网关与 AI 治理平台后端：集多协议模型接入、三档租户套餐与商业化计费、多级 FinOps 成本风控与自动对账、私有 Playground 及 SkillHub 技能市场于一体。

[![Java 21](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Spring Boot 3.2](https://img.shields.io/badge/Spring%20Boot-3.2-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Maven](https://img.shields.io/badge/build-Maven-C71A36?logo=apachemaven&logoColor=white)](https://maven.apache.org/)
[![Architecture](https://img.shields.io/badge/architecture-Modular%20Monolith-0F766E)](#模块化单体架构)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Status](https://img.shields.io/badge/status-active%20development-blue)](#成熟度说明)

Verse 为组织内部应用提供统一的模型访问入口与全链路治理能力。它负责 API Key 认证、租户隔离、模型路由、流量治理、失败恢复、用量计费、成本预算风控、审计溯源、套餐订阅以及团队协作，让业务应用无需分别维护上游厂商的地址、凭证与计费规则。业务方只需接入统一网关地址与一枚 Verse API Key，即可调用租户内已配置的模型服务。

- 管理控制台：[Yonagi04/Verse-FE](https://github.com/Yonagi04/Verse-FE)
- 默认服务端口：`8080`
- OpenAI 兼容调用前缀：`/api/v1/openai`
- 自定义 Rerank 接口：`/api/v1/rerank`

## 核心特性

- **统一多协议接入**：提供 Chat Completions、Responses、Embeddings、图像生成、音频转写、语音生成与 Rerank；按模型能力绑定适配 8 种上游协议（覆盖 OpenAI、Anthropic、Gemini、Azure OpenAI、AWS Bedrock、Ollama、OpenRouter 等 25 类供应商配置）。
- **多租户与三档套餐治理**：内置个人租户与团队租户隔离；支持免费版、标准版、尊享版三档权益策略，由单一事实源统一管控成员/模型/API Key 配额、速率硬顶、功能开关、软超限诊断与到期续费。
- **商业化支付与自动退款闭环**：内置支付宝（CNY）与 Stripe（USD）双支付渠道，具备服务端静态权威定价、10 态订单状态机、Webhook 验签幂等处理、履约幂等账本、定时查单补偿以及履约异常自动原路退款能力。
- **流量治理与多级成本风控**：提供租户 / API Key / 模型多级 RPM/TPM 限流、Resilience4j 熔断、硬超时、流式空闲超时、安全短重试与备用模型降级；支持 API Key、模型、租户（日/周/月）与个人四级成本限额与预警，联动站内信、邮件、短信多通道告警与自动化成本对账补账。
- **可靠用量计费与全量审计**：归一化 10 类主流厂商 Token 用量，支持缓存/推理 Token、价格快照、峰谷分时段计费、事务型 Outbox + RocketMQ 可靠投递、小时聚合报表与 Excel 导出；调用元数据落库，完整请求/响应载荷存放在 S3 兼容对象存储。
- **私有 Playground 与对比工作台**：使用管理面 JWT 即可调试租户模型，支持流式对话、按套餐最高 3 路并行对比、同步/独立参数配置、停止/重试/分叉及版本化个人预设。
- **SkillHub 技能市场**：支持通过 ZIP 上传或公开 GitHub 仓库导入发布技能包，内置包体安全校验与防 SSRF 保护、S3 私有制品与 60 秒短效下载令牌、版本工作区与文件 Diff、私人收藏夹及社区评论互动。
- **身份安全与外部账号登录**：支持 Google、GitHub、GitLab 与飞书账号登录、注册衔接与绑定/解绑；上游密钥与隐私字段 AES 加密存储并支持哈希检索，内置 GeoIP2 登录审计与非本地环境密钥 Fail-Closed 启动守卫。
- **模块化单体与自动化架构守卫**：代码库重构为 `common` 技术底座 + 10 个无环业务模块（DAG），通过 10 条硬阻断 ArchUnit 规则在每次 `mvn test` 自动校验边界。

## 系统边界

```mermaid
flowchart LR
    Client[业务应用 / OpenAI SDK] -->|Verse API Key| Gateway[Verse Gateway]
    Console[Verse 管理控制台] -->|JWT / WebSocket| Gateway
    Reconcile[独立自助补账站点] -->|受限补账会话| Gateway
    PayGW[支付宝 / Stripe Webhook] -->|渠道验签回调| Gateway

    subgraph Core[Modular Monolith 业务域]
        Gateway --> Edge[认证 / 租户上下文 / 套餐门控]
        Edge --> LLM[LLM 路由 / 限流 / 熔断 / 预算拦截]
        Edge --> Biz[Tenant / Billing / Playground / SkillHub / Identity]
    end

    LLM --> Provider[OpenAI / Anthropic / Gemini / Azure / Bedrock / Ollama 等]
    Biz --> PayOut[支付宝 / Stripe 支付网关]
    Core --> MySQL[(MySQL 8)]
    Core --> Redis[(Redis / Redisson)]
    Core --> Outbox[Usage & Domain Outbox]
    Outbox --> MQ[RocketMQ]
    MQ --> Async[用量投影 / 审计 / 通知 / 成本对账]
    Core --> S3[(S3 兼容对象存储)]
    Core --> Msg[SMS / Email 外发通道]
```

同步调用链路聚焦鉴权、套餐校验、预算预占、路由和流式透传；用量投影、审计归档、租户动态、通知与成本对账均通过数据库事实表与事务型 Outbox 异步解耦，确保核心调用稳定与计费事件可靠投递。

## 模块化单体架构

后端采用 **Modular Monolith（模块化单体）** 组织方式：`com.yonagi.verse.common.*` 作为 Layer 0 纯技术底座（严禁反向依赖业务模块），`com.yonagi.verse.modules.{domain}.*` 包含 10 个严格无环的业务模块，跨模块协作只能依赖目标模块的 `.api` 公开契约与 SPI。

```text
common (Layer 0: 安全 / 缓存 / Outbox / MQ / 熔断 / SMS & Email 外发 / 公共响应与异常)
└── identity (Layer 1)
    └── tenant (Layer 2)
        ├── notification (Layer 3)
        ├── apikey (Layer 4)
        │   └── usage (Layer 5)
        │       └── llm (Layer 6)
        │           ├── budget (Layer 7 -> identity/tenant/notification/apikey/usage/llm.api)
        │           └── playground (Layer 8 -> identity/tenant/usage/llm.api)
        ├── skillhub (Layer 9 -> identity/tenant/notification.api)
        └── billing (Layer 10 -> tenant.api，通过 tenant.api SPI 提供支付收银能力)
```

每个业务模块内部统一划分为 `api/`、`web/`、`service/`、`domain/`、`infra/`、`job/`。`ArchitectureRulesTest` 内置 **10 条硬阻断 ArchUnit 规则**，自动守卫无环拓扑、跨模块仅依赖 `.api`、禁止 `web` 直连持久层、禁止 `common` 反向依赖业务、禁止 Service 继承 MyBatis-Plus `IService`/`ServiceImpl` 等架构约束。详细架构规范见 [backend-architecture.md](docs/agent/backend-architecture.md)。

## 功能矩阵

| 模块 | 核心能力 |
| --- | --- |
| `llm` | OpenAI 兼容端点（Chat/Responses 普通与 SSE、Embeddings、图像生成、音频转写、语音生成）与 `/api/v1/rerank`、8 种上游协议路由与能力绑定、非流式进行中重复请求合并、多级 RPM/TPM 限流、熔断/超时/短重试/备用降级、审计元数据与 S3 全量载荷存储 |
| `apikey` | 租户级 API Key 生命周期管理（创建、分页查询、更新、吊销）、调用面 `Bearer` 认证、单 Key 成本状态查询、异步最近使用时间更新 |
| `usage` | 10 类主流厂商 Usage 归一化、价格快照、缓存/推理 Token、峰谷时段计费、事务型 Outbox 可靠投递、小时聚合投影、仪表盘/概览/时序/多维拆分/筛选、EasyExcel 报表导出、个人模型调用活跃度日历 |
| `budget` | API Key / 模型 / 租户（日/周/月）强一致成本预算账本与超限硬拦截、个人跨租户消费阈值预警、站内信/邮件/短信多渠道告警与通道就绪预检、自动化成本对账发现与独立补账源 PKCE 交接会话 |
| `tenant` | 个人/团队租户隔离、三档套餐权益单一事实源（`FREE` / `STANDARD` / `PREMIUM`）、实时配额水位与软超限诊断、套餐履约幂等账本、概览与待办、收藏与置顶、品牌 Logo/Banner、邀请码与加入审批、成员角色与超管转让、租户动态审计 |
| `billing` | 支付宝（CNY）与 Stripe（USD）双支付渠道适配、多币种静态权威定价、10 态订单状态机、单租户活跃单防重、Webhook 验签幂等处理、定时查单补偿与关闭后迟到扣款巡检、履约异常自动原路退款 |
| `playground` | 基于管理面 JWT 的租户成员私有调试空间、流式对话与幂等发送、按套餐 1~3 路并行对比工作台、同步/独立参数、停止/重试/分叉、个人版本化预设保存与恢复、独立限频与中断流恢复 |
| `skillhub` | 技能广场多维检索、ZIP 上传与公开 GitHub 仓库双源导入、压缩包与目录结构安全校验及防 SSRF、S3 私有制品存储与 60 秒短效授权下载、版本工作区与跨版本文件对比、私人收藏夹与社区楼中楼评论/Reaction |
| `notification` | 系统事件通知与租户管理员公告群发、分页与最近通知、已读管理、WebSocket STOMP（`/ws`）实时未读提醒推送 |
| `identity` | 注册（布隆过滤器判重 + 自动创建个人租户）、JWT 认证、个人资料与 S3 头像上传、隐私设置（AES 加密 + 哈希查询）、密码重置、账号注销全链路清理、登录设备与 GeoIP2 历史审计、Google/GitHub/GitLab/飞书外部登录与绑定解绑 |

## 模型能力与上游协议

客户端使用 Verse 中注册的模型名称；网关路由会同时匹配操作类型与已启用的能力绑定，实际可用能力与媒体大小上限取决于模型绑定配置、上游模型支持情况及租户套餐档位。

以下模型调用接口均使用 `Authorization: Bearer <Verse API Key>`：

| 方法与路径 | 操作 | 响应形式 |
| --- | --- | --- |
| `GET /api/v1/openai/models` | 模型列表 | JSON |
| `POST /api/v1/openai/chat/completions` | `CHAT_COMPLETIONS` | JSON / SSE |
| `POST /api/v1/openai/responses` | `RESPONSES` | JSON / 命名 SSE 事件 |
| `POST /api/v1/openai/embeddings` | `EMBEDDINGS` | JSON |
| `POST /api/v1/openai/images/generations` | `IMAGE_GENERATION` | JSON |
| `POST /api/v1/openai/audio/transcriptions` | `TRANSCRIPTION` | Multipart 上传，按格式返回转写结果 |
| `POST /api/v1/openai/audio/speech` | `SPEECH` | 音频二进制 |
| `POST /api/v1/rerank` | `RERANK` | JSON（Verse 自定义接口） |

| 上游协议 | 支持的操作 | 凭据模式与关键配置 |
| --- | --- | --- |
| `OPENAI_COMPAT` | 除 Rerank 外的全部调用操作 | `API_KEY`；`apiUrl` 为含版本前缀的 API 基址 |
| `ANTHROPIC_MESSAGES` | Chat Completions | `API_KEY`；`provider=anthropic` |
| `GEMINI_GENERATE_CONTENT` | Chat Completions、Embeddings、图像生成 | `API_KEY`；`provider=gemini` |
| `AZURE_OPENAI_V1` | 除 Rerank 外的全部调用操作 | `API_KEY`；`provider=azure`（尊享版企业云协议） |
| `AZURE_OPENAI_DEPLOYMENT` | Chat Completions、Embeddings、图像生成、音频转写、语音生成 | `API_KEY`；`provider=azure`，配置 `deployment` 与 `apiVersion` |
| `BEDROCK_CONVERSE` | Chat Completions | `AWS_CHAIN`；`provider=bedrock`，配置 `region`，使用 AWS 默认凭据链 |
| `OLLAMA_NATIVE` | Chat Completions、Embeddings | `NONE`；`provider=ollama`，配置服务地址 |
| `OPENROUTER_RERANK` | Rerank | `API_KEY`；`provider=openrouter` |

> 模型服务通过 `capabilities` 声明 `operation`、`upstreamProtocol` 与 `enabled`，并通过 `credentialMode` 与 `providerSettings` 配置凭据与协议选项（省略 `capabilities` 时兼容默认 `CHAT_COMPLETIONS + OPENAI_COMPAT`）。全局媒体上限默认为 25 MiB（图像 JSON 默认 8 MiB），可通过 `verse.llm.media.*` 与 `spring.servlet.multipart.*` 调整，同时受租户套餐分档限制。

## 技术选型

| 层次 | 组件 |
| --- | --- |
| Runtime | Java 21, Spring Boot 3.2.0, Maven |
| Web & Realtime | Spring MVC, WebFlux / Reactor Netty, WebSocket / STOMP (SockJS), Actuator / Micrometer |
| Security | Spring Security, JJWT 0.12.7, OAuth2 Client, BCrypt, AES-256-GCM, GeoIP2 |
| Persistence | MyBatis-Plus 3.5.5, MySQL 8.x, HikariCP |
| Cache & Resilience | Redis 7.x / Redisson 3.21.3, Resilience4j 2.2.0, 声明式查询缓存 (`@QueryCached`) |
| Messaging & Outbox | RocketMQ 2.3.6, 事务型 Usage / Domain Outbox, 阿里云短信/邮件推送 (dev: sms-dev / Mailpit) |
| Cloud & Storage | AWS SDK for Java v2 (S3 兼容存储 / Bedrock Runtime), Apache HttpClient 5 |
| Billing | Alipay Java SDK 4.40, Stripe Java SDK 28.4 |
| Reporting & Media | EasyExcel 4.0.3, Commons Compress, Thumbnailator, WebP ImageIO |
| Quality & Test | JUnit 5, MockMvc, ArchUnit 1.4.1, Checkstyle, PMD, JaCoCo, CodeQL, CycloneDX + Trivy |

## 本地开发

### 前置条件

- JDK 21 与 Maven 3.9+
- MySQL 8.x
- Redis 7.x
- RocketMQ NameServer 与 Broker
- S3 兼容对象存储（本地开发推荐 MinIO / RustFS，启动时自动初始化 Bucket）
- 可选本地外发模拟器（`dev` / `messaging-dev`）：`sms-dev`（默认 `127.0.0.1:4001`）与 Mailpit（默认 SMTP `127.0.0.1:1025`）

### 数据库初始化

仓库不使用 Flyway/Liquibase。首次启动前直接执行基础表结构脚本（脚本内自动创建 `verse` 库并初始化 83 张表）：

```bash
mysql -u root -p < src/main/resources/schema.sql
```

历史库升级所需的增量 SQL 位于 `src/main/resources/db/migration/`，需按版本手动执行。

### Profile 与安全配置

配置文件位于 `src/main/resources/application.yml`，内置以下 Profile 分组：

- `dev` / `test` → 自动附加 `messaging-dev`（使用本地 `sms-dev` 与 Mailpit）
- `prod` → 自动附加 `messaging-prod`（使用阿里云短信与阿里云邮件推送）

> **安全守卫（Fail-Closed）**：应用内置 `ProductionSecretGuard`。仅当激活 Profile 非空且全部属于本地开发/测试 Profile（`dev`、`test`、`messaging-dev`）时才允许示例密钥；默认无 Profile 或 `prod`/混配环境下若缺少或仍使用公开示例密钥，服务将直接拒绝启动。

主要环境变量一览：

| 分类 | 环境变量 | 说明 |
| --- | --- | --- |
| 数据库与中间件 | `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`、`REDIS_HOST`、`REDIS_PORT`、`MQ_NAME_SRV` | `DB_PASSWORD` 在基础配置中无默认值，必填；`MQ_NAME_SRV` 默认 `127.0.0.1:9876` |
| 核心安全密钥 | `JWT_SECRET`、`AES_KEY`、`HASH_PEPPER`、`TENANT_SETTINGS_CONFIRMATION_SECRET` | 非本地环境必填高熵随机密钥（`JWT_SECRET` UTF-8 至少 32 字节） |
| S3 对象存储 | `S3_ENDPOINT`、`S3_REGION`、`S3_ACCESS_KEY`、`S3_SECRET_KEY`、`S3_BUCKET`、`S3_BASE_URL` | 用于头像、租户品牌图、LLM 审计载荷与 SkillHub 制品 |
| 外部认证（可选） | `VERSE_EXTERNAL_AUTH_ENABLED`、`VERSE_FRONTEND_ORIGIN`、`VERSE_{GOOGLE,GITHUB,GITLAB}_ENABLED/CLIENT_ID/CLIENT_SECRET`、`VERSE_FEISHU_ENABLED/APP_ID/APP_SECRET`、`VERSE_EXTERNAL_AUTH_PROXY_URL` | 生产默认关闭；平台回调地址为 `${VERSE_FRONTEND_ORIGIN}/api/v1/auth/external/callback/{provider}` |
| 租户套餐与支付（可选） | `VERSE_TENANT_DIRECT_UPGRADE_ENABLED`、`VERSE_BILLING_ENABLED`、`VERSE_BILLING_NOTIFY_BASE_URL`、`VERSE_BILLING_ALIPAY_{ENABLED,GATEWAY_URL,APP_ID,PRIVATE_KEY,PUBLIC_KEY,SELLER_ID}`、`VERSE_BILLING_STRIPE_{ENABLED,API_BASE_URL,API_KEY,WEBHOOK_SECRET}` | 生产默认关闭；启用支付渠道时强制校验公网回调/回跳基址与正式凭据 |
| 成本对账（可选） | `COST_RECONCILIATION_BROKER_VERIFIED`、`COST_RECONCILIATION_{TASK,CONTROL}_{TOPIC,GROUP}`、`COST_RECONCILIATION_{DISCOVERY,CHECK}_DELAY_LEVEL` | 需确认 RocketMQ 延迟级别匹配后显式开启 |
| 短信/邮件外发（可选） | dev: `VERSE_SMS_DEV_URL`、`VERSE_MAILPIT_HOST/PORT`<br>prod: `VERSE_SMS_{SIGN_NAME,ENDPOINT,ACCESS_KEY_ID,ACCESS_KEY_SECRET,*_TEMPLATE_CODE}`、`VERSE_EMAIL_{ACCOUNT_NAME,FROM_ALIAS,ENDPOINT,ACCESS_KEY_ID,ACCESS_KEY_SECRET}` | 随 `messaging-dev` / `messaging-prod` 自动生效 |

> 外部认证前端发起来源受检操作时需携带匹配的 `Origin`、`Content-Type: application/json`、`X-Requested-With: XMLHttpRequest` 并保留流程 Cookie，回调后跳转至前端 `/auth/external/callback`。

### 启动与验证

```bash
mvn compile -q
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

在控制台注册、创建租户、接入模型并签发 API Key 后，即可按 OpenAI 协议调用：

```bash
curl http://localhost:8080/api/v1/openai/models \
  -H "Authorization: Bearer sk_your_verse_key"
```

```bash
curl http://localhost:8080/api/v1/openai/chat/completions \
  -H "Authorization: Bearer sk_your_verse_key" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "your-model-name",
    "messages": [{"role": "user", "content": "Explain LLM gateways briefly."}],
    "stream": true
  }'
```

#### 智能路由零改造接入与 Prompt Cache 会话粘性

标准版及以上团队租户可直接将 `model` 设为 `auto`（或 `auto:balanced` / `auto:cost` / `auto:quality` / `auto:speed` / 自定义路由组 `auto:<slug>`），零改造兼容 OpenAI 原生 `prompt_cache_key` 与 Responses `previous_response_id`：

```bash
# 1) Chat Completions：传入 prompt_cache_key 自动触发 Prompt Cache 感知动态粘性（非白名单上游自动剥离该字段）
curl http://localhost:8080/api/v1/openai/chat/completions \
  -H "Authorization: Bearer sk_your_verse_key" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "auto",
    "prompt_cache_key": "agent-session-001",
    "messages": [
      {"role": "system", "content": "You are a helpful coding assistant."},
      {"role": "user", "content": "Explain Verse smart routing briefly."}
    ]
  }'

# 2) Responses API：首轮自动记录 response.id -> 原模型强绑定（默认 TTL 12 小时，不受软粘性开关影响）；次轮严格锁回原模型
curl http://localhost:8080/api/v1/openai/responses \
  -H "Authorization: Bearer sk_your_verse_key" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "auto",
    "previous_response_id": "resp_replace_with_first_id",
    "input": "Expand on the cost budget guard."
  }'
```

- **会话标识优先级**：`previous_response_id`（仅 Responses）> `X-Verse-Session-Id` > `prompt_cache_key`，按租户 + API Key + 路由组 + 来源物理隔离。
- **Responses 响应链异常指引**：
  - `429 A000814`（`rate_limit_error`，携带动态 `Retry-After`）：原绑定模型触发限流冷却或分钟配额饱和，请按 `Retry-After` 秒数退避重试；
  - `400 A000815`（映射不存在或已过期）/ `400 A000816`（原模型停用、移出自定义组、配置漂移、熔断或预算耗尽）：请移除 `previous_response_id` 重建新会话；
  - `503 B000801`：响应链绑定存储暂不可用（Fail-Closed，绝不跨模型转发），请稍后重试。
- **运维一键回退开关**：环境变量 `VERSE_LLM_ROUTING_STICKINESS_MODE` 默认 `DYNAMIC`，紧急可切换为 `STATIC` 秒级回退原静态粘性；`VERSE_LLM_ROUTING_RESPONSES_BINDING_ENABLED`（默认 `true`）与 `VERSE_LLM_ROUTING_RESPONSES_BINDING_TTL_SECONDS`（默认 `43200`）可独立控制 Responses 响应链强绑定。

## 构建、测试与质量门禁

仓库已建立**单元测试与集成测试双轨分离**及完整的静态/安全检查体系：

### 1. 纯单元测试与架构守卫（无需外部数据库或 Redis）

默认 `mvn test` 与 `mvn clean verify` 仅运行纯单元测试（当前包含 246 个测试类及 `ArchitectureRulesTest` 10 条 ArchUnit 守卫，自动排除 `@Tag("integration")`），本地零基础设施依赖即可执行：

```bash
mvn compile -q                 # 编译检查
mvn test                       # 全量单元测试 + ArchUnit 架构守卫
mvn test -Dtest=ClassName      # 指定测试类
mvn clean verify               # 单测 + 生成 JaCoCo 覆盖率报告 (target/site/jacoco/)
mvn clean package -DskipTests  # 构建可执行 JAR
```

### 2. 真实基础设施集成测试（MySQL 8 + Redis 7）

21 个标注 `@Tag("integration")` 的集成测试通过 `-Pintegration` 由 Failsafe 执行。所有数据库集成测试均使用真实 MySQL（每用例自动创建并清理独立临时库 `verse_test_<uuid>`，从 `schema.sql` 初始化），Redis 测试使用隔离测试键并校验 `maxmemory-policy=noeviction`：

```bash
export VERSE_TEST_MYSQL_URL='jdbc:mysql://127.0.0.1:3306?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai'
export VERSE_TEST_MYSQL_USER='<测试账号>'
export VERSE_TEST_MYSQL_PASSWORD='<测试密码>'
export VERSE_BUDGET_TEST_REDIS='redis://127.0.0.1:6379'

mvn --batch-mode --no-transfer-progress clean verify \
  -Pintegration -Dintegration-only=true \
  -Dquery.cache.redis-address=redis://127.0.0.1:6379 \
  -Dmessaging.redis-address=redis://127.0.0.1:6379
```

> `VERSE_TEST_MYSQL_URL` 只能填写服务器地址，禁止附带业务库名，且测试账号需具备 `CREATE/DROP DATABASE` 权限（同时兼容旧环境变量 `VERSE_BUDGET_TEST_URL/USER/PASSWORD`）。

### 3. 代码风格与静态质量检查

```bash
mvn -Pquality checkstyle:checkstyle pmd:pmd
python3 scripts/ci/check_quality.py
```

### 4. GitHub Actions CI/CD 与安全流水线

- **Backend CI（`backend-ci.yml`）**：校验测试分类清单、执行 Checkstyle/PMD 静态质量检查、运行全量单元测试与 ArchUnit 守卫、校验零漏跑/零意外跳过，并归档 JaCoCo 报告与推送 Codecov。
- **Integration Test（`integration-test.yml`）**：拉起 MySQL 8.0 与 Redis 7.2 服务容器执行全部集成测试（仅未部署短信/邮件模拟器的 2 个模拟器用例允许跳过）。
- **Security（`security.yml`）**：执行 CodeQL Java `security-extended` 扫描（高危 Fail-Closed 阻断），并使用 CycloneDX 生成 SBOM 后经 Trivy 扫描依赖漏洞（`HIGH` / `CRITICAL` 阻断）。

## 代码结构

```text
src/main/java/com/yonagi/verse/
├── VerseApplication.java          # Spring Boot 启动类
├── common/                        # Layer 0 技术底座（禁止反向依赖业务模块）
│   ├── async/                     # 领域事件、RocketMQ 统一分发器、事务型 Outbox
│   ├── cache/                     # @QueryCached 声明式查询缓存与写失效栅栏
│   ├── config/                    # Security、WebSocket、S3、调度池隔离、MyBatis-Plus
│   ├── convention/                # Result<T>、领域错误码与异常体系
│   ├── messaging/                 # SMS/Email 外发记录、重试工作器与多适配器
│   ├── resilience/                # Resilience4j 熔断抽象
│   ├── security/                  # JWT/API Key/租户上下文过滤器、Fail-Closed 密钥守卫
│   └── ...                        # constant / enums / persistence / util / validation / web
└── modules/                       # 10 个严格无环的业务模块（api/web/service/domain/infra/job）
    ├── identity/                  # 用户认证、安全中心、外部账号登录与绑定
    ├── tenant/                    # 多租户治理、协作、动态审计、三档套餐权益
    ├── notification/              # 站内通知与 STOMP 实时推送
    ├── apikey/                    # API Key 生命周期与调用面鉴权
    ├── usage/                     # 用量归一化、Outbox 计费、报表导出、个人活跃日历
    ├── llm/                       # 多协议模型网关、路由治理与调用审计
    ├── budget/                    # 多级成本预算拦截、多通道告警与自动对账补账
    ├── playground/                # 成员私有调试与多路对比工作台
    ├── skillhub/                  # 技能广场、ZIP/GitHub 导入、版本工作区、收藏与评论
    └── billing/                   # 支付宝/Stripe 支付下单、Webhook 幂等、补偿与自动退款

src/main/resources/
├── application.yml                # 基础配置与 Profile 分组
├── application-dev.yml            # 本地开发配置
├── application-messaging-*.yml    # 开发/生产短信与邮件外发配置
├── schema.sql                     # 完整初始化表结构（83 张表）
├── db/migration/                  # 需手动执行的增量 SQL
├── mapper/                        # budget / skillhub 复杂 XML Mapper
└── messaging/ & security/         # 消息模板与原子性 Redis Lua 脚本

config/quality/                    # Checkstyle 与 PMD 规则配置
scripts/ci/                        # CI 质量、测试清单与 SARIF 安全门禁脚本
docs/agent/                        # 后端架构、API、缓存一致性与工程规范文档
```

## 接口与响应约定

- **管理面 API**：位于 `/api/v1/**`，除公开端点外使用管理面 JWT，统一返回 `Result<T>`（成功码 `"0"`）。
- **模型调用面**：位于 `/api/v1/openai/**` 与 `/api/v1/rerank`，使用 Verse API Key，直接透传原生 JSON、SSE 或二进制媒体，不包裹 `Result<T>`；所有响应均携带 `x-request-id` 用于日志关联与审计溯源，限流返回 HTTP `429` 与 `Retry-After`。
- **支付渠道 Webhook**：位于 `POST /api/v1/billing/webhooks/{provider}`，免 JWT 并通过渠道签名验证与 256 KiB 有界流保护，直接返回上游协议期望的响应体与状态码。
- **Playground**：使用 JWT，常规接口返回 `Result<T>`，流式生成返回命名 SSE 事件，触发独立限频时在错误体中返回原因与重试等待时间。
- **自助补账会话**：主站通过 `/api/v1/cost-reconciliation-session/handoffs` 签发交接码，独立补账源通过 `/exchanges` 兑换受限批次凭证后处理对账工单。

## 工程文档索引

仓库在根目录与 `docs/agent/` 维护了完整的开发与架构约束文档：

- [AGENTS.md](AGENTS.md) — 仓库开发总入口、规则优先级与单元测试治理边界
- [backend-architecture.md](docs/agent/backend-architecture.md) — 模块化单体规范与 10 模块依赖拓扑
- [api-design.md](docs/agent/api-design.md) — HTTP API 路径、契约与错误码规范
- [data-cache-consistency.md](docs/agent/data-cache-consistency.md) — 事务、数据库与声明式查询缓存规范
- [java-coding-mandatory.md](docs/agent/java-coding-mandatory.md) — Java 强制编码规约 Gate
- [testing-and-delivery.md](docs/agent/testing-and-delivery.md) — 测试矩阵与交付验证标准

## 成熟度说明

Verse 处于积极开发阶段。模块化单体架构、多协议模型网关、多租户分档治理、支付宝/Stripe 支付履约、多级成本预算与自动对账、私有 Playground、SkillHub 技能市场以及完整的 CI/安全门禁均已落地，但部分 API 与数据库 schema 仍可能继续演进。仓库尚未提供统一容器编排（Dockerfile / docker-compose）与正式 Release 流程，生产部署前请结合自身环境完成容量、安全与灾备评估。

## 参与开发

提交改动前请遵循既有模块化分层、ArchUnit 规则与统一响应约定，并至少在本地运行：

```bash
mvn compile -q
mvn test
mvn -Pquality checkstyle:checkstyle pmd:pmd
```

提交 Bug 报告时，请附带复现步骤、期望/实际行为、关联的 `x-request-id` 以及脱敏后的日志。

## 开源许可证

本项目基于 [Apache License 2.0](LICENSE) 开源，版权归属 `Yonagi04`。
