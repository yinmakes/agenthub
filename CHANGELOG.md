# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.1.0] - 2026-12-24

### Added

- **多轮对话与真 SSE 流式输出（`#/chat`）**：双栏会话工作台（新建、切换、删除、侧栏收起/展开），支持 OpenAI 兼容模型（`stream: true` + `stream_options.include_usage`）与 DashScope 模型真流式推送、分片 `tool_calls` 聚合、尾部 Token 用量采集、停止生成、最近 6 轮 / ≤8000 字符历史上下文携带，以及零依赖 CSP 安全的原生 SVG 图表渲染（柱状图、折线图、饼图）。
- **多 Agent 动态委派（`Agent-as-a-Tool`）**：支持为总控智能体配置 `subAgentIds`，通过 `DelegateTool`（`delegate_<id>`）按需单专家、串行或并行委派；支持按智能体独立绑定模型、配置期 DAG 防环与删除引用保护、运行期深度/次数/共享超时限制、父子 `Run` 树及级联取消。
- **模型管理与统一外部能力接入**：支持保存多个 OpenAI 兼容与 DashScope 模型配置并持久化切换全局默认模型；统一接入 HTTP 接口、只读 JDBC 数据源（HikariCP 连接池缓存复用与回收）及 Streamable HTTP MCP 能力，支持在线连通性测试与 MCP 工具发现（`POST /api/capabilities/mcp-tools`）。
- **技能包与平台内置基础工具**：支持 `SKILL.md` 与 `queries/` 声明式只读 SQL 在线编辑、ZIP 导入、草稿试跑及不可变版本发布；内置纯 JVM 执行的 `util_*` 基础工具（时间与日期区间、`BigDecimal` 精确计算与分组统计、Markdown/CSV 与 `chart` 图表块导出）。
- **Docker 代码执行沙箱（默认关闭）**：通过 `AGENTHUB_DOCKER_SANDBOX_ENABLED=true` 开启 AgentScope 原生 Docker 沙箱执行技能包脚本；默认断网（`none`）、限内存/CPU/PID、禁提权（`no-new-privileges`）且单次运行结束后销毁临时容器。
- **完整 Trace 与确定性 Eval 回归评测**：`runs` / `run_snapshots` / `run_events` 持久化模型决策、工具入参/出参、耗时和 Token，并经 `TraceSanitizer` 脱敏截断；支持评测集管理、任意运行一键转为评测用例、草稿回归测试与基线对比。
- **多角色鉴权、可见性授权与凭据加密**：支持 `ADMIN` / `BUILDER` / `VIEWER` 三级 RBAC、`HttpOnly; SameSite=Lax` 会话、自助改密（保留当前会话并下线其他设备）、登录失败限流、操作审计日志、全角色个人对话隔离，以及资源归属与可见性授权（`PRIVATE` / `SHARED` / `RESTRICTED`）；模型与能力凭据通过 `SecretVault`（AES-256-GCM）加密存储或引用环境变量。
- **开放 API Key 接入（`/api/v1/**`）**：控制台「API 接入」（`#/api-keys`）支持创建、按智能体限定范围、启停、过期与删除 API Key（仅存 SHA-256 哈希）；支持 `Authorization: Bearer ahk_...` 或 `X-API-Key` 调用智能体与 OpenAI 兼容 `/api/v1/chat/completions`（同步及 SSE 流式），权限取 Key 授权与归属账号实时权限的交集。
- **数据库与迁移**：默认使用嵌入式 H2（`data/catalog.mv.db`），支持环境变量切换 PostgreSQL 生产库，启动时由 Flyway 自动执行 `V001`–`V008` 迁移脚本。
- **开源工程化**：补齐 Apache License 2.0（`LICENSE`）、贡献指南（`CONTRIBUTING.md`）、安全策略（`SECURITY.md`）、跨平台启动脚本（`start.sh` / `start.ps1`）、多阶段 `Dockerfile` 与 `docker-compose.yml`、GitHub Actions CI（`.github/workflows/ci.yml`）以及标签驱动的 Release & GHCR 多架构镜像发布工作流（`.github/workflows/release.yml`）。

### Security

- **只读问数四层防护**：数据库只读账号 + 连接层只读事务（PostgreSQL 强制语句超时）+ `SqlGuard` 词法校验 + 查询超时与行数上限。
- **出站与 JDBC 安全守卫（`OutboundGuard`）**：HTTP/MCP 无条件拦截云元数据、链路本地与组播地址并禁用重定向；支持 `AGENTHUB_BLOCK_PRIVATE_NETWORK=true` 拦截回环/私网地址及 `AGENTHUB_ALLOWED_OUTBOUND_HOSTS` 白名单；JDBC 强制协议白名单并拦截 `INIT=`、`RUNSCRIPT`、`socketFactory`、`autoDeserialize` 等危险连接参数。
- **生产部署开关**：新增 `AGENTHUB_DEMO_ENABLED=false` 关闭演示数据注入与 `/api/demo/report` 接口；新增 `AGENTHUB_FORWARD_HEADERS_STRATEGY` 支持反向代理部署场景下正确解析客户端 IP。

[0.1.0]: https://github.com/yinmakes/agenthub/releases/tag/v0.1.0
