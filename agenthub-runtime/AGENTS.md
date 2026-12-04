# Runtime 编码规约

适用于 `agenthub-runtime/`。通用规则见 [根目录 AGENTS.md](../AGENTS.md)。

## 包职责

| 包 | 归属 |
| --- | --- |
| `api` | 执行规格、结果、事件和技能草稿生成接口。公开类型保持独立于 Spring、AgentScope 和工具实现 |
| `agentscope` | 模型选择、Harness 装配、单次运行与资源关闭 |
| `skill`、`skill.query` | 技能包解析、工作目录、查询清单、参数和 SQL 校验 |
| `source` | 数据源的查询实现及只读边界 |
| `tool` | 工具注册和协议适配，按 HTTP、JDBC、MCP、查询工具分别维护 |
| `policy` | 运行时限额和草稿试跑策略，复用 `RunPolicy` |

## 适配器与安全边界

- Runtime 接收本次执行所需的技能和工具，返回结果及事件。排队、持久化、能力登记和资源授权由 Server 的业务层负责。
- 新增同协议能力时复用现有适配器。只读工具优先复用 `ReadOnlyTool` 和 `Parameter`，让参数校验、超时与错误处理保持一致。
- 技能包由 `SkillPack` 解析，运行时由 `SkillWorkspace` 准备工作目录。保留路径、数量、大小等限制。技能查询复用 `QueryManifest`、`QueryDefinition`、`SqlGuard`，并使用命名参数绑定值。
- 按本次运行的已授权工具装配 Toolkit。保留 Harness 的默认工具禁用设置和试跑限制，确保成功、失败、超时时都关闭该次运行的 Agent 与外部连接资源。
- 改动模型或工具适配时，优先使用本机测试服务、临时工作目录和测试数据验证请求、结果与失败行为。
