# AgentHub 架构与变更约定

AgentHub 采用按业务能力组织的模块化单体。Web 通过 HTTP 使用 Server，Server 管理技能版本、授权能力、任务记录、回归评测与登录鉴权，Runtime 负责一次实际执行。三个 Maven 模块随一个服务部署。

## 谁拥有哪条规则

| 场景 | 规则归属 | 如何扩展 |
| --- | --- | --- |
| 发布技能、编辑草稿 | `server.skill` 拥有草稿与发布版本，`runtime.skill` 负责标准技能包和工作目录 | 发布时复制当时的内容并分配版本 ID。修改草稿后，用旧版本绑定的 Agent 仍应跑出旧版本。`/api/studio` 仅返回 `DraftSummary`，编辑时通过 `GET /api/skills/{name}` 按需加载正文与附件；`PUT /api/skills/{name}` 支持原子更新 `SKILL.md` 及文本附带文件（含 `queries/`），统一经过 `SkillPack` / `QueryManifest` / `SqlGuard` 校验；`DELETE /api/releases/{id}` 经 `SkillUsage` 检查无智能体引用后才允许删除。 |
| 创建 Agent | `server.agent` 拥有系统指令、发布版本 ID 和授权能力 ID | 通过 Skill、Plugin 的业务方法核实引用。Agent 的规则集中在创建或修改用例。修改与删除走同一套校验；历史运行保存的是配置快照，删除智能体不影响已有记录。 |
| 登记与绑定能力 | `server.plugin` 管登记；`plugin.connections` 下每种能力单元一个连接类（HTTP、JDBC 数据源、MCP），`CapabilityConnections` 只做分发；`ToolAssembler` 把授权能力与技能版本组装成工具 | 登记时校验配置（`POST /api/capabilities/check` 可先测试连接）。登记后可以修改描述、操作和连接明细，标识、类型和来源不变，改完重新校验一次连接；删除前确认没有智能体引用，被引用时拒绝。执行时仅把本次快照中获准的能力交给装配器。凭据按引用名在绑定时解析，快照只记录能力配置。新增一种能力单元时加一个连接类和一个分发分支。 |
| 数据源与技能查询 | 能力层只拥有"连到哪个库"（`JdbcConnections`），`runtime.source.QuerySource` 定义怎样安全地查，`runtime.skill.query` 定义技能包里的查询契约，`runtime.tool.query` 把二者装配成工具 | 技能包 `queries/queries.yaml` 声明查询与参数，`queries/*.sql` 写单条只读 SQL。发布与执行时经 `SqlGuard` 校验（无分号、以 SELECT/WITH 开头、无写操作/DDL 关键字）。外部数据源在 PG 上强制只读事务，其余驱动尝试 `Connection.setReadOnly(true)`。一个 Agent 最多绑定一个数据源。 |
| 发起和跟踪执行 | `server.execution` 拥有排队、取消、SSE 实时流（`RunStreamHub`）、运行快照、状态、分页筛选和追加式 Trace 事件（`RunStore` 读写 `runs` / `run_snapshots` / `run_events`） | 入队前固定版本和授权集合，并用 `ToolAssembler.check` 校验工具名唯一与数据源可用。试跑只保留演示来源。事件追加写入 `run_events`（写失败只记警告，不中断主流程）；`POST /api/runs/{id}/cancel` 支持取消排队/运行中任务并原子定态为 `CANCELLED`；`GET /api/runs/{id}/stream` 推送 `snapshot` / `status` / `trace` / `delta` / `done` 事件。启动恢复直接按 `status` 索引批量更新，并对早期 `catalog(kind='run')` 做幂等迁移与兼容读取。 |
| 评测回归 | `server.eval` 拥有评测集（`catalog`）、批量回放（`eval_runs` / `eval_case_results`）、确定性断言（`EvalEvaluator`）与基线对比 | 复用 `ExecutionService` 在独立单线程中顺序回放（遇队列满 429 自动退避重试），避免挤占调试队列。支持发布前用技能草稿运行回归集。 |
| 认证、鉴权与审计 | `server.security` 拥有本地 Origin 校验（`LocalConsoleFilter`）、会话与用户管理（`AuthService` / `PasswordHasher`）、RBAC 拦截（`AuthFilter`）及操作审计（`AuditService`） | `agenthub.auth.enabled=false` 时保持本机单人免登录；开启后采用 `HttpOnly; SameSite=Lax` Cookie 服务端会话、3 级角色（`ADMIN` / `BUILDER` / `VIEWER`），并对 `VIEWER` 强制按 `owner_id` 隔离运行记录。 |
| 模型与 SDK | `runtime.agentscope` 负责模型选择、Harness 生命周期、Token `usage` 解析及 Trace 脱敏/截断（`TraceSanitizer`），`runtime.tool` 负责工具协议 | 草稿生成通过 `SkillDraftGenerator` 调用。SDK 对象留在 Runtime，工具、MCP 客户端和运行临时目录在执行结束时释放清理。 |
| 读取和保存 | `server.storage` 提供低频配置 JSON 读写（`Catalog.Kind<T>`）；高频运行、评测与用户/会话/审计使用独立关系表 | 持久化标识和已保存的 JSON 字段属于兼容契约。数据库迁移脚本放在 `deploy/db/migration/V001`–`V004`，使用标准 ANSI SQL 兼容 H2 与 PostgreSQL。 |

`server.config.RuntimeConfiguration` 是业务接口与运行时实现的装配入口。`ArchitectureTest` 使用 JDK 的 `jdeps` 检查编译产物中的依赖，包括调用返回类型形成的依赖。修改包依赖方向时，在同一次评审中说明新规则的业务理由，并同步更新测试。当前规则：Server 侧只有 `plugin` 包可以直接引用 `runtime.tool.*`（工具装配只发生在能力层），其他业务包只拿工具名或经 `ToolAssembler` 间接使用；`runtime.api` 不依赖 SDK；`execution` 与 `eval` 允许读取 `security` 提供的当前用户上下文。

## 数据源作为能力单元

数据库、MCP 服务、HTTP 接口是同一类东西：一个能力单元对应一个连接，凭据留在部署配置。JDBC 能力的 `operation` 固定为 `datasource`，含义是"一个可查询的库"。Agent 绑定数据源能力并发布技能后，运行时拿到三类数据库工具：技能包里定义的查询（口径、参数、校验随技能版本发布，报表场景走这条）、数据源元数据工具、以及可选的受控自由查询。旧版单参数模板 `production-by-station` 仅为已有数据保留，待演示数据迁移后移除。

连接信息可以按能力登记：`Capability` 记录上的 `http`、`jdbc`、`mcp` 明细分别描述请求模板、库连接与可选的自定义 SQL、MCP 服务地址；缺省时沿用部署默认连接，旧格式记录因此无需迁移。明细里只出现凭据的**引用名**（部署配置中的属性名或环境变量名），`RuntimeCredentials.resolve` 在登记校验和运行装配时解析，能力记录、运行快照和接口响应都不含凭据值。自定义 SQL 复用技能查询的契约（`QueryDefinition` + `SqlGuard`），以能力标识命名成一个工具；参数从 `:param` 识别，类型由 `paramTypes` 声明。HTTP 模板里的 `{{参数名}}` 成为工具参数，路径值 URL 编码、请求头值防 CRLF 注入、请求体值 JSON 转义，鉴权头只能来自鉴权方式配置。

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
| 升级 AgentScope SDK | `HarnessRuntime` 当前依赖已标记废弃的 `Hook` API 采集完整工具入参/返回。 | 升级前验证新版 `MiddlewareBase` 是否完整暴露 `ToolResultBlock` 与 `ChatUsage`，并平滑迁移。 |
