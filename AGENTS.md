# AgentHub AI 编码规范

本文件适用于整个仓库。修改子模块时，同时阅读该模块的 `AGENTS.md`。业务规则和依赖边界见 [ARCHITECTURE.md](ARCHITECTURE.md)，启动与配置说明见 [README.md](README.md)。

## 技术栈与模块边界

项目使用 Java 21、Spring Boot 3.x、AgentScope Java 和 Maven 多模块构建。父 `pom.xml` 维护 Java 版本、共用版本和子模块清单。Web 使用原生 HTML、CSS 和 ES Modules，通过 Maven 打包进 Server 应用。

| 模块 | 职责 | 编码规则 |
| --- | --- | --- |
| `agenthub-server` | HTTP API、业务规则、持久化、运行调度与组件装配 | [Server 规约](agenthub-server/AGENTS.md) |
| `agenthub-runtime` | 单次执行、模型适配、技能包、工具协议与运行限制 | [Runtime 规约](agenthub-runtime/AGENTS.md) |
| `agenthub-web` | 页面、交互、路由及同源 API 调用 | [Web 规约](agenthub-web/AGENTS.md) |

Web 通过 HTTP 调用 Server，Server 通过 Runtime 完成单次执行。Runtime 保持独立，依赖方向由 `ArchitectureTest` 验证。

## 修改原则

- 先沿已有入口找到业务规则的归属，再修改实现。一个需求涉及多个模块时，每个模块只承担自己的职责。
- 优先复用现有用例、校验逻辑、适配器和 UI 组件。将只服务某个业务的方法留在该业务包内。有明确共用场景时再提取，并按实际职责命名。
- 保持变更范围与任务一致。修改接口、持久化字段或配置键时，检查现有调用方和旧数据，必要时保留兼容读取或提供迁移。
- 凭据通过部署环境注入。配置样例使用空值或占位符，代码、测试、日志、运行记录和接口响应中均不得写入真实密钥。

## 构建与验证

- 修改代码或构建配置后，在仓库根目录使用 JDK 21 运行 `mvn verify`。Windows 本机 Maven 参数见 [启动说明](README.md#本机启动)。契约测试需要可用的本机回环端口。
- 变更行为时，从实际入口验证受影响的路径。变更依赖边界、数据格式或外部协议时，分别检查架构测试、旧数据读取或协议适配测试。
- 交付时注明改动、实际运行的验证和已知限制。文档变更检查相对链接、示例和现有实现是否一致。
