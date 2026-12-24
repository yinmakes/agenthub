# Security Policy

## 安全边界与默认模式

AgentHub 默认面向**本机单人开发与受控内网场景**：

- 默认监听 `127.0.0.1:18180` 且 `AGENTHUB_AUTH_ENABLED=false`（免登录），由 `LocalConsoleFilter` 限制仅允许 `localhost` / `127.0.0.1` 的同源请求访问控制台。
- **切勿在未开启鉴权的情况下将 AgentHub 暴露到公网或不可信网络。**

## 生产部署加固清单

| 配置项 | 推荐值 | 说明 |
| --- | --- | --- |
| `AGENTHUB_AUTH_ENABLED` | `true` | 开启多用户登录、RBAC（`ADMIN`/`BUILDER`/`VIEWER`）、资源归属隔离与审计日志 |
| `AGENTHUB_ADMIN_USER` / `AGENTHUB_ADMIN_PASSWORD` | 强口令（≥8 位） | 首次启动自动创建管理员账号 |
| `AGENTHUB_DEMO_ENABLED` | `false` | 关闭启动期演示数据注入与 `/api/demo/report` 接口 |
| `AGENTHUB_SECRET_KEY` | 随机高熵字符串 | 显式注入 AES-256-GCM 主密钥，避免依赖容器本地 `.secret.key` 文件 |
| `AGENTHUB_BLOCK_PRIVATE_NETWORK` | `true` | 拦截 HTTP/MCP 外部能力访问回环、私网、ULA 与 CGNAT 地址；确需访问指定内网服务时通过 `AGENTHUB_ALLOWED_OUTBOUND_HOSTS` 配置白名单 |
| `AGENTHUB_ALLOW_H2_EXTERNAL` | `false` | 禁止外部 JDBC 数据源使用 `jdbc:h2:mem:`（`jdbc:h2:file:`/`tcp:` 与 `INIT=`/`RUNSCRIPT` 等危险参数始终拦截） |
| `AGENTHUB_FORWARD_HEADERS_STRATEGY` | `native`（仅反代后） | 反向代理部署时正确解析客户端 IP，避免登录限流误伤全站 |

## 已内置的安全防护

- **只读问数四层防护**：数据库只读账号 + 连接层只读事务（PG 强制语句超时）+ `SqlGuard` 词法校验 + 查询超时与行数上限。
- **出站安全守卫（`OutboundGuard`）**：HTTP/MCP 无条件拦截云元数据、链路本地与组播地址且禁用重定向；JDBC 实行协议白名单与危险连接参数拦截。
- **凭据安全**：模型 API Key 与 HTTP/JDBC/MCP 凭据支持 `SecretVault` AES-256-GCM 加密存储或环境变量引用；开放 API Key 仅保存 SHA-256 哈希；Trace 经 `TraceSanitizer` 脱敏截断。
- **Web 安全**：`HttpOnly; SameSite=Lax` 会话 Cookie、PBKDF2-HMAC-SHA256 口令哈希、登录失败限流、严格 CSP 与 XSS 安全 Markdown 渲染。
- **代码沙箱**：Docker 容器沙箱默认关闭；开启后默认断网（`none`）、限内存/CPU/PID、禁提权且单次运行结束即销毁容器。

## 漏洞报告

如果您发现了安全漏洞，请**不要**直接创建公开 Issue。请通过仓库维护者提供的私密渠道（如 GitHub Security Advisories / 私有邮件）提交复现步骤、影响范围与修复建议，我们将在确认后尽快处理并发布修复版本。
