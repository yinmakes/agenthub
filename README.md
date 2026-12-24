# AgentHub

[![CI](https://github.com/yinmakes/agenthub/actions/workflows/ci.yml/badge.svg)](https://github.com/yinmakes/agenthub/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/yinmakes/agenthub?include_prereleases)](https://github.com/yinmakes/agenthub/releases)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-21-orange.svg)](pom.xml)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.5-6DB33F.svg)](pom.xml)

简体中文 | [English](README_EN.md)

AgentHub 是一个独立运行的 Java 智能体工作台，基于 **Java 21**、**Spring Boot 3.5**、**AgentScope Java 2.0.5** 和零构建步骤的原生 HTML/CSS/ES Modules 前端打造。项目聚焦**模型按业务实时编排、只读安全问数、多 Agent 主从协作、完整可观测 Trace 与确定性回归评测**。

---

## 界面预览

> 以下截图均在离线演示模式下于 `1440×900` 分辨率实机截取。

| 多轮对话与原生 SVG 图表（`#/chat`） | 父子 Run 树与完整 Trace（`#/runs`） |
| --- | --- |
| ![对话与原生 SVG 图表](docs/images/chat-multi-agent.png) | ![运行详情与 Trace](docs/images/run-trace.png) |

| 智能体与多 Agent 委派配置（`#/agents`） | 确定性 Eval 回归评测（`#/evals`） |
| --- | --- |
| ![智能体配置详情](docs/images/agents-config.png) | ![评测回归报告](docs/images/evals-regression.png) |

---

## 核心能力

- **多轮交互对话与真 SSE 流式输出**
  - 提供独立「对话」双栏工作台（`#/chat`），默认支持左侧会话管理（新建、切换、二次确认删除）与主侧栏一键收起/展开。
  - OpenAI 兼容模型（`stream: true` + `stream_options.include_usage`）与 DashScope 模型均已启用真实逐字流式推送，支持分片 `tool_calls` 聚合、尾部 Token 用量采集与兼容回退。
  - 每轮对话自动携带最近 **6 轮 / ≤8000 字符** 的已成功历史上下文，生成中支持实时「停止生成」，回复内置零依赖 **CSP 安全原生 SVG 图表渲染**（柱状图、折线图、饼图）与可折叠执行轨迹。
- **多 Agent 主从动态委派（`Agent-as-a-Tool`）**
  - 任意已配置智能体均可作为领域专家挂载到总控智能体的 `subAgentIds` 下，运行时通过 `DelegateTool`（`delegate_<id>`，120s 独立超时、`boundedElastic` 并发）供总控实时决定单专家、串行或并行委派。
  - **模型分层**：子专家严格使用各自绑定的模型配置（天然支持“强模型总控 + 轻快模型专家”）。
  - **安全护栏**：配置期做存在性校验、禁止自引用与 **DFS 有向无环图（DAG）防环**，删除被委派专家时做引用保护；运行期内联执行避免线程池死锁，支持最大深度 `2`、单次最多委派 `6` 次、共享剩余超时与**父子级联取消**。
  - **父子 `Run` 树**：顶层运行列表仅展示主运行，详情页与对话回复中可直接点开每个子专家的完整轨迹、模型、耗时与 Token。
- **模型管理与按智能体绑定**
  - 支持保存多个 **OpenAI 兼容**（vLLM / Ollama / 私有网关）与 **DashScope** 模型配置，全局默认模型一键切换并持久化恢复。
  - 每个智能体可独立指定所需模型（留空跟随全局默认），删除仍被引用的模型配置会自动拦截。
- **统一外部能力接入与加密凭据**
  - 支持 **HTTP 接口**、**只读 JDBC 数据源** 与 **Streamable HTTP MCP** 三类外部能力，提供在线连通性测试与 MCP 工具发现（`POST /api/capabilities/mcp-tools`）。
  - 外部 JDBC 数据源统一由 **HikariCP 连接池**托管（按连接摘要缓存复用、空闲淘汰、变更/删除回收与优雅关闭），并通过“账号权限 + 连接只读事务 + `SqlGuard` 校验”保证只读安全。
  - 模型 API Key 与 HTTP/JDBC/MCP 凭据统一支持 **AES-256-GCM 加密入库（`SecretVault`）** 或环境变量引用名，接口、日志、运行快照与前端页面永不回显明文密钥。
- **技能包与平台内置基础工具**
  - 技能支持标准 `SKILL.md` 与 `queries/` 在线新建、编辑、ZIP 导入、草稿试跑及不可变版本发布；删除草稿、发布版本或能力前自动检查引用关系。
  - 提供纯 JVM 内存执行的内置基础工具组（`util_*`）：`datetime`（时间与日期区间）、`calculator`（`BigDecimal` 精确计算与分组统计）、`export`（Markdown/CSV 表格与 `chart` 图表块生成，运行详情支持 CSV 一键下载）。
- **完整 Trace、确定性 Eval 回归与多角色鉴权**
  - 每轮对话与任务背后都是标准 `Run`，`runs` / `run_snapshots` / `run_events` 持久化模型决策、工具入参/出参、耗时和 Token 汇总。
  - 内置确定性回归评测集（`eval_runs` / `eval_case_results`），支持任意运行「一键转为评测用例」、草稿回归测试与基线对比。
  - 支持 `ADMIN` / `BUILDER` / `VIEWER` 三级 RBAC、`HttpOnly; SameSite=Lax` 会话、关键操作审计日志及全角色个人对话隔离。
  - **资源归属与可见性授权**：开启登录后，技能、能力与智能体默认归属创建人且为 `PRIVATE`（历史/演示数据为 `SHARED`），支持切换 `PRIVATE` / `SHARED`（智能体额外支持 `RESTRICTED` 按用户或角色精准授权）；收紧可见范围前自动检查其他用户引用，撤销授权立即生效。
  - **开放 API Key 接入（`/api/v1/**`）**：控制台「API 接入」（`#/api-keys`）支持创建、按智能体限定范围、启停、过期与删除 API Key（数据库仅存 SHA-256 哈希，明文仅创建时展示一次）。外部系统与 OpenAI SDK 可通过 `Authorization: Bearer ahk_...` 或 `X-API-Key` 调用 `GET /api/v1/agents`、`GET /api/v1/models`、`POST /api/v1/agents/{id}/invoke`、`POST /api/v1/chat/completions`（均支持同步与 SSE 流式）及 `GET /api/v1/runs/{id}`；实际可调用范围取 Key 授权与归属账号实时权限的交集。
  - 演示数据开关：`AGENTHUB_DEMO_ENABLED=false` 可关闭启动期演示数据注入与 `/api/demo/report`。

---

## 快速启动

前置要求：**JDK 21**、**Maven 3.9+**（或使用 Docker）。

### 方式一：源码一键启动

```bash
# Linux / macOS
./start.sh
```

```powershell
# Windows PowerShell
.\start.ps1
```

启动脚本会自动从 `PATH` / `JAVA_HOME` / `MAVEN_HOME` 查找工具（如需自定义 Maven 参数，例如私服 settings 或本地仓库路径，可设置环境变量 `AGENTHUB_MAVEN_ARGS`）。启动后访问 <http://127.0.0.1:18180>，脚本会自动加载 `deploy/application-local.yml`（如果存在；样例见 [deploy/application-local.example.yml](deploy/application-local.example.yml)）。

### 方式二：Docker Compose 启动

```bash
docker compose up --build
```

### 方式三：拉取预构建镜像（GHCR）或 Release JAR

发布 GitHub Release 后，也可以直接运行容器镜像（支持 `linux/amd64` 与 `linux/arm64`）：

```bash
docker run --rm -p 127.0.0.1:18180:18180 -v ./data:/app/data ghcr.io/yinmakes/agenthub:latest
```

或者从 [GitHub Releases](https://github.com/yinmakes/agenthub/releases) 下载 `agenthub-server-<version>.jar`（需 JDK 21）直接启动：

```bash
java -jar agenthub-server-0.1.0.jar
```

默认使用 `data/catalog.mv.db`（H2）保存配置、多轮对话、运行记录、Trace 事件、评测报告、加密凭据及用户/审计/API Key 数据，单次运行临时目录位于 `data/workspaces/`（结束后自动清理，服务重启时也会自动清扫残留目录）。启动时由 **Flyway** 自动执行 `deploy/db/migration/V001__catalog.sql` 至 `V008__api_keys.sql`（启用 `baseline-on-migrate`，兼容历史库平滑升级）。

切换 **PostgreSQL** 生产库时，先准备专用数据库与账号，再配置环境变量 `AGENTHUB_DB_URL`、`AGENTHUB_DB_USER`、`AGENTHUB_DB_PASSWORD`（或参考 [docker-compose.yml](docker-compose.yml) 中的 PostgreSQL 配置）。

---

## 体验顺序

> 说明：首次启动由 `DemoCatalog` 注入的「综合运营总控助手」「问数与图表分析助手」「生产报表助手」「产量查询助手（数据源版）」及对应能力/技能/回归集均属**演示测试数据**，并非平台内置能力。

1. **对话（推荐入口）**：直接选择预置的 **「综合运营总控助手」**，点击推荐提问即可体验一次提问同时委派「问数与图表分析助手」+「生产报表助手」，实时流式输出并渲染原生 SVG 柱状/折线/饼图；也可切到「问数与图表分析助手」进行多轮追问。
2. **运行记录**：在列表查看所有顶层运行（子专家运行自动收纳进父运行），点击进入详情页可展开每一步模型决策、工具入参/出参、耗时、Token 及委派子专家运行树，并支持「取消运行」与「转为评测用例」。
3. **模型管理**：点击左下角「模型」入口，可保存多个 OpenAI 兼容或 DashScope 模型配置（支持直接加密保存 API Key 或引用环境变量）并随时切换全局默认模型。
4. **智能体**：配置系统指令、路由职责说明（`description`）、绑定技能版本、能力授权、内置基础工具、**使用模型**与**可委派领域专家（子智能体）**。
5. **技能与能力接入**：编辑 `SKILL.md` 及 `queries/` SQL 定义、通过 ZIP 导入技能包或登记新的 HTTP / 只读 JDBC / MCP 能力；在 **评测** 中运行「采油站产量基础回归集」验证版本或草稿变更。

---

## 配置项说明

连接详情与凭据可通过启动环境变量注入（也可通过控制台模型管理/能力接入加密保存）。

| 目的 | 启动环境变量 | 说明 |
| --- | --- | --- |
| 数据库 | `AGENTHUB_DB_URL`、`AGENTHUB_DB_USER`、`AGENTHUB_DB_PASSWORD` | 默认使用本地 H2 `data/catalog.mv.db`；配置后切换 PostgreSQL，由 Flyway 自动迁移 `V001`–`V008` |
| OpenAI 兼容模型 | `AGENTHUB_MODEL_BASE_URL`（默认空）、`AGENTHUB_MODEL`（默认 `qwen-27b`）、`AGENTHUB_MODEL_COMPLETIONS_PATH`（默认 `/v1/chat/completions`）、`AGENTHUB_MODEL_API_KEY`（默认空） | 优先于 DashScope，启用 SSE 真流式推理、Token 用量采集与 AI 技能草稿；未配置且无 DashScope Key 时使用离线演示模式 |
| DashScope 模型 | `DASHSCOPE_API_KEY`、`AGENTHUB_MODEL` | 配置后启用 DashScope 流式推理与 AI 技能草稿 |
| HTTP | `AGENTHUB_HTTP_ORIGIN`、可选 `AGENTHUB_HTTP_TOKEN` | 登记能力时可自定义服务地址、方法、鉴权、请求头、请求体模板和响应路径；留空沿用部署默认来源。`{{参数名}}` 自动转为工具参数 |
| 数据源（JDBC） | `AGENTHUB_QUERY_JDBC_URL`、`AGENTHUB_QUERY_JDBC_USER`、`AGENTHUB_QUERY_JDBC_PASSWORD`、可选 `AGENTHUB_QUERY_ADHOC`（默认 `false`）、`AGENTHUB_QUERY_POOL_MAX_SIZE`（默认 `6`）、`AGENTHUB_QUERY_POOL_MAX_COUNT`（默认 `16`） | 操作固定为 `datasource`。外部数据源自动启用 **HikariCP 只读连接池**并缓存复用、空闲回收；可选自定义只读 SQL（`:param` 命名参数）。PG 连接强制只读事务 |
| MCP | `AGENTHUB_MCP_ENDPOINT`、可选 `AGENTHUB_MCP_TOKEN` | 按官方规范使用 Streamable HTTP。支持按能力填服务地址与令牌发现工具并登记，留空使用部署默认服务 |
| 加密主密钥 | `AGENTHUB_SECRET_KEY`（可选） | 用于 AES-256-GCM 加密模型与能力凭据；未配置时自动在 `data/workspaces/.secret.key` 生成并复用 |
| 登录鉴权与审计 | `AGENTHUB_AUTH_ENABLED`（默认 `false`）、`AGENTHUB_ADMIN_USER`、`AGENTHUB_ADMIN_PASSWORD`（≥8 位）、`AGENTHUB_SESSION_HOURS`（默认 `24`）、`AGENTHUB_LOGIN_MAX_ATTEMPTS`（默认 `5`）、`AGENTHUB_LOGIN_WINDOW_MINUTES`（默认 `15`）、`AGENTHUB_LOGIN_LOCK_MINUTES`（默认 `15`）、`AGENTHUB_ALLOWED_ORIGINS` | 开启后启用多账号登录、`HttpOnly; SameSite=Lax` 会话、自助改密（`POST /api/auth/password`，保留当前会话并下线其他设备）、登录失败限流（429）、定时过期会话清理及操作审计日志 |
| 演示数据开关 | `AGENTHUB_DEMO_ENABLED`（默认 `true`） | 设为 `false` 时禁用启动期 `DemoCatalog` 演示数据注入并关闭 `GET /api/demo/report` 接口，适合生产环境 |
| 出站与 JDBC 安全 | `AGENTHUB_BLOCK_PRIVATE_NETWORK`（默认 `false`）、`AGENTHUB_ALLOWED_OUTBOUND_HOSTS`（默认空）、`AGENTHUB_ALLOW_H2_EXTERNAL`（默认 `true`）、`AGENTHUB_FORWARD_HEADERS_STRATEGY`（默认 `none`） | HTTP/MCP 无条件拦截云元数据/链路本地地址，开启私网拦截后拒绝回环/内网（支持逗号分隔白名单主机或 `.suffix`）；JDBC 强制协议白名单并无条件拦截 `INIT`/`RUNSCRIPT`/`socketFactory`/`autoDeserialize` 等危险参数。反向代理后建议设为 `native` 以正确解析客户端 IP |
| 执行线程池 | `AGENTHUB_EXECUTION_CORE_POOL_SIZE`（默认 `2`）、`AGENTHUB_EXECUTION_MAX_POOL_SIZE`（默认 `2`）、`AGENTHUB_EXECUTION_QUEUE_CAPACITY`（默认 `8`） | 控制进程内并发执行槽位与排队上限（超限返回 HTTP 429） |
| Docker 容器沙箱 | `AGENTHUB_DOCKER_SANDBOX_ENABLED`（默认 `false`）、`AGENTHUB_DOCKER_SANDBOX_IMAGE`（默认 `python:3.12-slim`）、`AGENTHUB_DOCKER_SANDBOX_NETWORK`（默认 `none`）、`AGENTHUB_DOCKER_SANDBOX_MEMORY_MB`（默认 `512`）、`AGENTHUB_DOCKER_SANDBOX_CPUS`（默认 `1`）、`AGENTHUB_DOCKER_SANDBOX_WORKSPACE_ROOT`（默认 `/workspace`）、`AGENTHUB_DOCKER_SANDBOX_ARGS`（默认 `--pids-limit=128,--security-opt=no-new-privileges`） | 开启后允许智能体按需启用 AgentScope 原生 Docker 沙箱执行技能包内的 `scripts/*.py` 等脚本；默认断网、限内存/CPU/PID、禁提权且单次运行结束自动销毁容器 |

---

## 技能包里的查询定义

数据库本身是一个能力单元（连接），查什么由技能包决定。技能包可在 `queries/` 目录下携带 `queries.yaml` 与对应的 `.sql` 文件（单条 `SELECT` / `WITH`，`:param` 命名参数）：

```yaml
queries:
  report_by_name:
    description: 按报表名称模糊查询报表定义
    params:
      keyword:
        description: 报表名称关键字
        pattern: '[\p{L}\p{N}_-]{1,64}'
        type: text        # text | integer | number | date
```

```sql
SELECT id, report_name, report_type
FROM report_catalog
WHERE report_name LIKE '%' || :keyword || '%'
ORDER BY id
LIMIT 20
```

保存草稿与发布时都会校验参数一致性、`SqlGuard` 只读约束与工具名冲突。

如需在技能包内携带并执行 Python 脚本（例如 `scripts/main.py`）：
1. 确保宿主机 Docker Daemon 运行中，并提前拉取基础镜像（如 `docker pull python:3.12-slim` 或自定义带依赖镜像）；
2. 启动服务时开启 `AGENTHUB_DOCKER_SANDBOX_ENABLED=true`（或 `--agenthub.sandbox.docker.enabled=true`）；
3. 在智能体编辑页勾选「代码执行沙箱（Docker）」。运行时 AgentScope 会将技能目录投影至容器内 `<workspace-root>/published-skills/<skill-name>` 并放行沙箱内的 `execute` 工具，执行结束后自动销毁临时容器。

---

## 模块与代码组织

| 目录 | 职责 |
| --- | --- |
| `agenthub-server` | Spring Boot 启动与 HTTP API。业务包包括 `agent`（智能体定义、模型绑定与子专家 DAG 防环校验）、`plugin`（能力登记、HikariCP/HTTP/MCP 连接、`BuiltinToolCatalog` 与 `ToolAssembler` 工具/委派装配）、`skill`（草稿、`queries/` 在线编辑、发布与引用校验）、`execution`（排队、父子 `Run` 引擎、级联取消、SSE 实时流 `RunStreamHub`、多轮对话 `ConversationService` 与 `RunStore`）、`eval`（确定性回归集与基线对比）、`security`（Origin 校验、登录会话、RBAC 与操作审计）、`credential`（`SecretVault` 与环境凭据）、`storage`（`Catalog`）及 `config`（装配入口与演示数据）。 |
| `agenthub-runtime` | `api`（`RunSpec`、`ConversationTurn`、`ModelConfig`、`RunEvent`、`RunResult`）、`agentscope`（Harness 生命周期、OpenAI 兼容 SSE 流式模型、DashScope 流式模型、Trace 脱敏截断与离线演示模型）、`skill`（技能包解析与 `SqlGuard`）、`source`（只读数据源接口）、`policy`（执行、试跑与多 Agent 委派限额）、`tool`（`ReadOnlyTool`、`DelegateTool`、`builtin` 内置工具、`query` / `http` / `jdbc` / `mcp` 适配器）。 |
| `agenthub-web` | 无构建步骤、无外部依赖的原生前端，随 Server 打包。含 `index.html`、`style.css`、`js/app.js`（路由/权限/模型管理/侧栏收起）、`js/ui.js`（组件与 Markdown）、`js/chart.js`（原生 SVG 图表）及 `js/views/`（`chat.js`、`runs.js`、`evals.js`、`skills.js`、`agents.js`、`capabilities.js`、`apiKeys.js`、`auth.js`）。 |
| `deploy` | 本地配置样例 [application-local.example.yml](deploy/application-local.example.yml) 与 `db/migration/V001`–`V008` Flyway 迁移脚本。 |

依赖方向严格为 `Server → Runtime`，架构边界由 `ArchitectureTest`（基于 `jdeps`）强校验。详情见 [ARCHITECTURE.md](ARCHITECTURE.md) 与 [AGENTS.md](AGENTS.md)。

---

## 构建与验证

```bash
mvn clean verify
```

`mvn clean verify` 会打包前端静态资源并运行全部单测、契约测试与架构边界测试（包括流式 SSE、多轮对话、多 Agent 并发委派与模型分层、Flyway `V001`–`V008`、HikariCP 连接池、凭据加密、出站 SSRF/JDBC 防护、内置工具、问数图表、Eval 回归及 RBAC 隔离）。健康检查接口：`GET /api/health`。

---

## 开源与安全

- **许可证**：[Apache License 2.0](LICENSE)
- **变更日志**：[CHANGELOG.md](CHANGELOG.md)
- **安全说明与生产加固**：[SECURITY.md](SECURITY.md)
- **贡献指南**：[CONTRIBUTING.md](CONTRIBUTING.md)
