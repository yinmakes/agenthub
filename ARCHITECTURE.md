# AgentHub 架构与变更约定

AgentHub 采用按业务能力组织的模块化单体。Web 通过 HTTP 使用 Server，Server 管理技能版本、授权能力、任务记录、回归评测与登录鉴权，Runtime 负责一次实际执行。三个 Maven 模块随一个服务部署。

## 谁拥有哪条规则

| 场景 | 规则归属 | 如何扩展 |
| --- | --- | --- |
| 发布技能、编辑草稿 | `server.skill` 拥有草稿与发布版本，`runtime.skill` 负责标准技能包和工作目录 | 发布时复制当时的内容并分配版本 ID。修改草稿后，用旧版本绑定的 Agent 仍应跑出旧版本。`/api/studio` 仅返回 `DraftSummary`，编辑时通过 `GET /api/skills/{name}` 按需加载正文与附件；`PUT /api/skills/{name}` 支持原子更新 `SKILL.md` 及文本附带文件（含 `queries/`），统一经过 `SkillPack` / `QueryManifest` / `SqlGuard` 校验；`DELETE /api/releases/{id}` 经 `SkillUsage` 检查无智能体引用后才允许删除。 |
| 创建 Agent（含多 Agent 委派） | `server.agent` 拥有系统指令、职责说明（`description`）、发布版本 ID、授权能力 ID、启用的内置基础工具组（`builtinTools`）、可选指定的模型配置 ID（`modelProfileId`）及可委派子智能体列表（`subAgentIds`） | 通过 Skill、Plugin 及 `ModelProfileLookup` 核实引用；`subAgentIds` 保存时强制校验存在性、禁止自引用与 DFS 有向无环图（DAG）防环，删除被委派的子智能体时做引用保护。`modelProfileId` 留空时跟随全局默认模型；指定时运行时通过 `ModelConfig` 仅覆盖单次执行，子专家独立使用自身绑定的模型（天然支持强模型总控 + 轻量模型专家分层）。内置基础工具与外部能力接入、以及 `DemoCatalog` 预置测试数据严格分离，纯 JVM 内存执行，草稿试跑同样可用。历史运行保存配置快照（不含明文密钥），删除智能体不影响已有记录。 |
| 登记与绑定能力 | `server.plugin` 管登记与内置基础工具目录（`BuiltinToolCatalog`）；`plugin.connections` 下每种能力单元一个连接类（HTTP、JDBC 数据源、MCP），`CapabilityConnections` 只做分发；`ToolAssembler` 把授权能力、技能版本、内置基础工具与可委派子智能体组装成工具 | 登记时校验配置（`POST /api/capabilities/check` 可先测试连接），禁止使用 `util_` 等保留前缀。登记后可以修改描述、操作、连接明细和凭据，标识、类型和来源不变，改完重新校验并回收旧 JDBC 连接池；删除前确认没有智能体引用，删除后同步清理 `secrets` 与连接池。子智能体通过 `DelegateTool`（`delegate_<id>`，120s 超时，`boundedElastic` 并发）包装为只读委派工具，支持总控实时单/多专家并行调度。 |
| 数据源与技能查询 | 能力层只拥有"连到哪个库"（`JdbcConnections`），`runtime.source.QuerySource` 定义怎样安全地查，`runtime.skill.query` 定义技能包里的查询契约，`runtime.tool.query` 把二者装配成工具 | 技能包 `queries/queries.yaml` 声明查询与参数，`queries/*.sql` 写单条只读 SQL。发布与执行时经 `SqlGuard` 校验（无分号、以 SELECT/WITH 开头、无写操作/DDL 关键字）。外部数据源统一由 `JdbcConnections` 通过 **HikariCP 连接池**托管（按 URL/用户名/密码 SHA-256 摘要复用，带池数上限、空闲淘汰、`evict` 回收与 `@PreDestroy` 关闭），`check` 使用短连接探活。PG 连接参数强制只读事务，其余驱动尝试 `Connection.setReadOnly(true)`。一个 Agent 最多绑定一个数据源。 |
| 发起和跟踪执行（含多轮对话与子运行树） | `server.execution` 拥有排队、取消（含父子级联取消）、SSE 实时流（`RunStreamHub`）、多轮对话会话（`ConversationStore` / `ConversationService` / `ConversationController`）、运行快照、状态、分页筛选和追加式 Trace 事件（`RunStore` 读写 `runs` / `run_snapshots` / `run_events`） | 入队前固定版本、授权集合与 `SubAgentSpec`，并用 `ToolAssembler.check` 校验工具名唯一与数据源可用。子专家委派在 `boundedElastic` 工作线程上内联执行（不回投主队列避免死锁），落库为带 `parent_run_id` / `depth` 的真实子 `Run`，默认受最大深度 `2`、单次最多 `6` 次委派、共享超时与父取消级联中断保护；顶层 `GET /api/runs` 只列 `parent_run_id IS NULL`，详情返回 `childRuns`。 |
| 评测回归 | `server.eval` 拥有评测集（`catalog`）、批量回放（`eval_runs` / `eval_case_results`）、确定性断言（`EvalEvaluator`）与基线对比 | 复用 `ExecutionService` 在独立单线程中顺序回放（遇队列满 429 自动退避重试），避免挤占调试队列。支持发布前用技能草稿运行回归集。 |
| 开放 API 与 API Key | `server.security` 的 `ApiKeyService` / `ApiKeyController` 维护 `api_keys` 表（`V008__api_keys.sql`）；`server.execution.OpenApiController` 暴露 `/api/v1/**` | 控制台 `/api/api-keys` 管理 API Key（仅存 SHA-256 哈希与脱敏前缀，明文仅创建时返回一次）。无论是否开启控制台登录，`/api/v1/**` 均强制校验 `Authorization: Bearer` 或 `X-API-Key`，且 API Key 不能用于控制台 `/api/**`。调用智能体时取 Key `allowedAgentIds` 与归属用户实时 `AgentService.canUse` 的交集，支持原生 `/invoke`、`GET /v1/agents` 与 OpenAI 兼容 `/v1/models`、`/v1/chat/completions`（同步及零竞态 SSE 流式）。 |
| 认证、鉴权、资源归属与审计 | `server.security` 拥有本地 Origin 校验（`LocalConsoleFilter`）、会话与用户管理（`AuthService` / `PasswordHasher`）、登录失败限流（`LoginRateLimiter`）、RBAC 拦截（`AuthFilter`）、资源归属与可见性判定（`AccessControl`）及操作审计（`AuditService`） | `agenthub.auth.enabled=false` 时保持本机单人免登录（新建资源默认 `SHARED`）；开启后采用 `HttpOnly; SameSite=Lax` Cookie 服务端会话、自助改密（`POST /api/auth/password`，踢出其他会话）、登录失败限流（按 `(IP, 用户名)` 与 IP 维度触发 429）、每小时定时清理过期会话及 3 级角色（`ADMIN` / `BUILDER` / `VIEWER`）。新建技能、能力与智能体默认归属创建人且为 `PRIVATE`（历史数据缺省视为 `SHARED`）：能力与技能支持 `PRIVATE` / `SHARED`（修改草稿可见性同步更新同归属发布版本，且被其他用户引用时禁止收紧），智能体额外支持 `RESTRICTED`（按 `allowedUserIds` / `allowedRoles` 授权，撤销后已有对话立即生效）。`VIEWER` 禁止草稿试跑；多轮对话（`/api/conversations*`）对**所有角色**按 `owner_id` 强制隔离。`agenthub.demo.enabled=false` 可关闭演示数据注入与 `/api/demo/report`。 |
| 模型与 SDK | `runtime.agentscope` 负责模型选择（OpenAI 兼容 SSE 增量流式 + 非流式回退、DashScope 流式）、Harness 生命周期、按需启用 AgentScope 原生 `DockerFilesystemSpec` / `ShellExecuteTool` 沙箱、基于 `MiddlewareBase`（`onModelCall` / `onActing`）的 Trace 与 Token `usage` 采集及脱敏/截断（`TraceSanitizer`），`runtime.tool` 负责工具协议 | 草稿生成通过 `SkillDraftGenerator` 调用并聚合完整流式响应。`DockerSandboxConfig` 放在零依赖的 `runtime.api`，由 Server 装配并仅在服务端与智能体双重开启时投影技能包至断网限额 Docker 容器、放行 `execute` 工具（默认保持 `disableShellTool()` 与 `disableFilesystemTools()`）。SDK 对象留在 Runtime，工具、MCP 客户端、临时容器和运行临时目录在执行结束时释放清理。 |
| 读取和保存 | `server.storage` 提供低频配置 JSON 读写（`Catalog.Kind<T>`）；`server.credential.SecretVault` 提供 AES-256-GCM 加密凭据存储（`secrets` 表）；高频对话、运行、评测与用户/会话/审计使用独立关系表 | 持久化标识和已保存的 JSON 字段属于兼容契约。数据库迁移脚本放在 `deploy/db/migration/V001`–`V008`，由 **Flyway** 管理版本与校验（`baseline-on-migrate: true, baseline-version: 0`），使用标准 ANSI SQL 兼容 H2 与 PostgreSQL。 |

`server.config.RuntimeConfiguration` 是业务接口与运行时实现的装配入口。`ArchitectureTest` 使用 JDK 的 `jdeps` 检查编译产物中的依赖，包括调用返回类型形成的依赖。修改包依赖方向时，在同一次评审中说明新规则的业务理由，并同步更新测试。当前规则：Server 侧只有 `plugin` 包可以直接引用 `runtime.tool.*`（工具装配只发生在能力层），其他业务包只拿工具名或经 `ToolAssembler` 间接使用；`runtime.api` 不依赖 SDK；`agent`、`skill`、`plugin`、`execution` 与 `eval` 允许读取 `security` 提供的当前用户上下文与 `AccessControl` 判定（`security` 本身保持无业务包依赖）。

## 数据源作为能力单元

数据库、MCP 服务、HTTP 接口是同一类东西：一个能力单元对应一个连接，凭据留在部署配置。JDBC 能力的 `operation` 固定为 `datasource`，含义是"一个可查询的库"。Agent 绑定数据源能力并发布技能后，运行时拿到三类数据库工具：技能包里定义的查询（口径、参数、校验随技能版本发布，报表场景走这条）、数据源元数据工具、以及可选的受控自由查询。旧版单参数模板 `production-by-station` 仅为已有数据保留，待演示数据迁移后移除。

连接信息可以按能力登记：`Capability` 记录上的 `http`、`jdbc`、`mcp` 明细分别描述请求模板、库连接与可选的自定义 SQL、MCP 服务地址；缺省时沿用部署默认连接，旧格式记录因此无需迁移。凭据支持通过 `SecretVault` 直接输入并 AES-256-GCM 加密落库（明细仅保留 `hasSecret` 与脱敏尾号 `secretHint`），或填写环境变量**引用名**由 `RuntimeCredentials.resolve` 在校验与装配时解析；能力记录、运行快照和接口响应均不含明文凭据。自定义 SQL 复用技能查询的契约（`QueryDefinition` + `SqlGuard`），以能力标识命名成一个工具；参数从 `:param` 识别，类型由 `paramTypes` 声明。HTTP 模板里的 `{{参数名}}` 成为工具参数，路径值 URL 编码、请求头值防 CRLF 注入、请求体值 JSON 转义，鉴权头只能来自鉴权方式配置。

只读由四层保证：数据库账号权限（部署要求只读账号）、连接层强制只读（PG 连接参数强制只读事务与语句超时，其余驱动尝试 `setReadOnly(true)`）、`SqlGuard` 在发布与执行时各校验一次单条无写关键字的 SELECT/WITH。

## MCP 工具的审批

AgentScope 把 MCP 工具当作需要审批的工具：无人值守的运行会停在审批上，工具不执行，本轮直接结束。运行时按工具名放行本次装配出的 MCP 工具——它们都来自用户显式授权的能力；其他工具的权限判定不变。`HarnessPermissionsTest` 固定了"有放行规则则允许、没有则仍停在审批"这个行为。将来要引入写操作时，按该用例另设审批点，不整体放开。

## 新增能力示例

增加按订单号查询的 HTTP 能力时，协议仍为 HTTP。先在 Plugin 定义可信来源、操作路径、`orderId` 参数及校验规则，再交给已有的 HTTP 适配器。需要查库时不再登记 SQL 模板：在技能包 `queries/` 下加一个 `.sql` 和清单条目，Agent 绑定数据源能力即可。只有接入新的传输协议时，才新增协议适配器。

新操作的验收应同时覆盖合法输入、非法输入和调用权限。只读工具共用 `ReadOnlyTool` 的超时与出错处理。出现需要写操作的真实用例后，按该用例定义输入契约和审批点；现有只读工具继续沿用原契约。

## 合并前验证

从仓库根目录运行 `mvn verify`，本机使用 README 中的 D 盘 Maven 设置。测试需要 JDK 21 和可用的回环临时端口，使用独立 H2 内存库和临时运行目录。

- 改包依赖或 SDK 装配时，运行架构边界测试。
- 改注册、授权、版本或评测规则时，从 HTTP 入口验证发布、绑定、运行、草稿试跑、Eval 回归及登录隔离。检查运行快照、Trace 详情与审计记录。
- 改存储契约时，增加旧版数据样例，验证迁移/兼容读取和后续操作。改协议时，使用本机测试服务验证真实请求与工具结果。

## 下一阶段优先处理

| 触发条件 | 当前限制 | 实施与验收 |
| --- | --- | --- |
| 部署第二个实例或长任务高并发 | 当前为进程内队列与进程内 SSE 订阅（核心 2 线程、队列 8）。启动恢复会把其他实例正在执行的任务也标记为中断。 | 引入跨实例原子领取任务、租约续期、跨节点事件总线与按实例隔离恢复测试。 |
| 开放写操作或人工审批流 | MCP 工具目前整体放行；无运行中挂起/审批/恢复机制。 | 基于 `HarnessPermissionsTest` 按工具风险分级设立审批点，接入持久化检查点与人工确认恢复。 |
