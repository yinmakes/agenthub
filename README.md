# AgentHub

AgentHub 是一个独立的 Java 智能体工作台。首版使用 Spring Boot 3.5、Java 21 和 AgentScope Java 2.0.5，默认通过本机浏览器操作。

## 本机启动

```powershell
cd D:\ai\agenthub
pwsh -File .\start.ps1
```

访问 <http://127.0.0.1:18180>。启动脚本使用 `D:\dev\apache-maven-3.9.16` 的 Maven、其中的 `conf\settings.xml` 和 `D:\dev\maven-repository`。静态页面打包进后端 JAR，本机启动只需要 JDK 和 Maven。

默认使用 `data/catalog.mv.db` 保存草稿、发布版本、能力、Agent 配置和运行记录，执行工作目录在 `data/workspaces/`。使用 PostgreSQL 时，先准备专用数据库与账号，再通过 `AGENTHUB_DB_URL`、`AGENTHUB_DB_USER`、`AGENTHUB_DB_PASSWORD` 配置。表在启动时初始化。

## 体验顺序

1. 在**运行与调试**直接运行预置的「生产报表助手」。离线模型采用固定的报表调用顺序，Harness 加载已发布技能，实际调用 JDBC 查询和 HTTP 预览工具。示例站号 `ST-001` 的演示产量为 128.50 吨。
2. 在**技能工作室**编辑标准 `SKILL.md`，也可导入包含 `SKILL.md` 和附带文件的 ZIP。手动创建、ZIP 导入、模板或 AI 生成都先保存为草稿。
3. 在**运行与调试**选择草稿，使用所选 Agent 的演示能力进行测试。确认结果后发布技能版本。
4. 在**智能体**创建 Agent，绑定已发布技能版本和允许调用的能力。执行时保存一份配置快照，后续修改草稿不会替换已发布的版本。已登记的能力和已创建的智能体都可以在列表里修改或删除；仍被智能体引用的能力不能删除。

## 模型和能力配置

连接详情和凭据由启动环境提供，页面登记实际向 Agent 开放的能力。配置完成后重启。

| 目的 | 启动环境变量 | 能力参数 |
| --- | --- | --- |
| OpenAI 兼容模型 | `AGENTHUB_MODEL_BASE_URL`（默认 `http://dev.aircloudlink.cn:9004`）、`AGENTHUB_MODEL`（默认 `qwen-27b`）、`AGENTHUB_MODEL_COMPLETIONS_PATH`（默认 `/v1/chat/completions`）、`AGENTHUB_MODEL_API_KEY` | 配置后优先于 DashScope，启用模型推理与 AI 技能草稿 |
| DashScope 模型 | `DASHSCOPE_API_KEY`、`AGENTHUB_MODEL` | 配置后启用模型推理与 AI 技能草稿 |
| HTTP | `AGENTHUB_HTTP_ORIGIN`、可选 `AGENTHUB_HTTP_TOKEN`（部署默认来源） | 选外部连接后可直接填写服务地址、请求方法、鉴权方式、请求头、请求体模板和响应取值路径；连接信息留空则使用部署默认来源。路径、请求头和请求体里的 `{{参数名}}` 成为工具参数。鉴权凭据只填部署配置中的环境变量名（如 `ORDER_API_TOKEN`），实际值在启动环境中设置 |
| 数据源（JDBC） | `AGENTHUB_QUERY_JDBC_URL`、`AGENTHUB_QUERY_JDBC_USER`、`AGENTHUB_QUERY_JDBC_PASSWORD`、可选 `AGENTHUB_QUERY_ADHOC`（默认 false）（部署默认数据源） | 操作固定为 `datasource`。可按能力填写 JDBC URL、用户名和密码引用名，留空则用部署默认数据源；演示来源使用内置库。可选填写自定义 SQL（单条 SELECT，`:param` 命名参数，每个参数声明 text / integer / number / date 类型），Agent 绑定后该 SQL 成为一个以能力标识命名的工具，另有 `db_list_tables`、`db_describe_table`，`db_query` 仅在开启 adhoc 时提供。请使用只读账号，PG 连接会强制只读事务 |
| MCP | `AGENTHUB_MCP_ENDPOINT`、可选 `AGENTHUB_MCP_TOKEN`（部署默认服务） | 按官方规范使用 Streamable HTTP（协议细节由官方 SDK 实现）。可按能力填写服务地址和令牌引用名，留空则用部署默认服务。发现工具后选择一个工具登记，再绑定到指定 Agent |

离线模式适合验证内置报表调用链，任意任务推理和外部能力联调需要配置模型及对应连接。测试草稿时仅注册已勾选的演示能力。生产部署前需要接入账号、授权与审计；本机版只监听回环地址，适用于单人开发。技能包可附带脚本文件，首版保留其内容并关闭 Shell 执行。登记后的 MCP 工具在运行时按工具名放行，不逐次审批，因为它们都来自显式授权给智能体的能力。

## 技能包里的查询定义

数据库本身是一种能力单元（一个连接），查什么由技能决定。技能包用 ZIP 导入时可以带 `queries/` 目录：`queries.yaml` 声明查询与参数，每个查询一个 `.sql`（单条 SELECT，`:param` 命名参数）。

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
SELECT id, report_name, report_type FROM dms_report_config WHERE report_name LIKE '%' || :keyword || '%' ORDER BY id LIMIT 20
```

保存草稿和发布时都会校验：清单与 SQL 的参数一致、SQL 只读且无分号、查询名不与运行时工具冲突。Agent 绑定一个数据源能力后，每个查询就是一个工具，参数按清单校验并转成 JDBC 类型。预置的「产量查询助手（数据源版）」演示了完整链路；本地连接示例见 `deploy/application-local.example.yml`，复制为 `deploy/application-local.yml` 后 `start.ps1` 会自动加载。

## 代码组织

| 目录 | 职责 |
| --- | --- |
| `agenthub-server` | Spring Boot 启动。业务包包含 `agent`（定义和绑定）、`plugin`（登记、连接与工具装配：`connections` 下每种能力单元一个连接类，`ToolAssembler` 把授权能力与技能版本组装成工具）、`skill`（草稿和发布）和 `execution`（排队、快照、结果及工具事件）。`credential` 从启动配置读取凭据，`security` 管理本机访问边界，`storage` 提供按记录类型读写的存储，`config` 完成组件装配。 |
| `agenthub-runtime` | `api` 定义 `RunSpec`、`RunEvent`、`RunResult` 和草稿生成接口。`agentscope` 组装并执行 Harness，`skill` 处理技能包与运行工作目录（`skill.query` 解析并校验查询定义），`source` 定义数据源的安全查询方式，`policy` 定义试跑和执行限额。`tool` 下的 `ReadOnlyTool` 是多参数只读基座，`query`、`http`、`jdbc`、`mcp` 分别装配相应工具。 |
| `agenthub-web` | 控制台页面，无构建步骤、无外部依赖，随 Server 打包，浏览器通过同源 API 访问后端。`index.html` 是壳，`style.css` 是设计令牌与组件样式，`js/app.js` 负责哈希路由和全局状态，`js/ui.js` 提供元素构建、抽屉、对话框、提示和 Markdown 渲染，`js/views` 下每个业务视图一个模块。 |
| `deploy` | 启动脚本、`application-local.example.yml` 配置样例和 `db/migration/V001__catalog.sql` 数据库初始化脚本。 |

依赖方向为 Server → Runtime，Server 也将 Web 静态资源打入应用 JAR。运行状态和工具事件持久化到数据库。服务重启时，尚未完成的任务标记为中断，可手动重新发起。

目录为会话、审批、产物和企业租户权限保留了归属。当前实现覆盖单人工作台的技能试跑、发布和 Agent 调用。

架构与扩展约定见 [ARCHITECTURE.md](ARCHITECTURE.md)。`mvn verify` 会验证模块依赖、技能包、HTTP 与 MCP 适配器、发布版本和草稿试跑的端到端流程。状态接口为 `GET /api/health`。
