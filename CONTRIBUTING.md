# Contributing to AgentHub

感谢你关注并参与 AgentHub！

## 开发环境

- **JDK 21**
- **Maven 3.9+**
- （可选）Docker / Docker Compose，用于验证容器镜像或 Docker 代码执行沙箱

## 模块与架构边界

仓库包含三个 Maven 模块：

- `agenthub-runtime`：单次执行、模型适配、技能包解析、只读数据源、内置工具与外部协议适配器。`runtime.api` 保持零 Spring / AgentScope SDK 依赖。
- `agenthub-server`：Spring Boot HTTP API、业务规则、持久化、调度、鉴权与开放 API。只有 `plugin` 包可直接引用 `runtime.tool.*`。
- `agenthub-web`：零构建步骤的原生 HTML/CSS/ES Modules 前端，随 Server 打包。

依赖方向由 `ArchitectureTest`（基于 JDK `jdeps`）在 `mvn verify` 阶段强校验。更多细节见 [ARCHITECTURE.md](ARCHITECTURE.md) 与 [AGENTS.md](AGENTS.md)。

## 本地构建与测试

```bash
# 运行全部单测、契约测试与架构边界测试
mvn -B -ntp verify

# 快速启动本地服务
./start.sh        # Linux / macOS
./start.ps1       # Windows PowerShell
```

## 提交 PR 前检查

1. 确认代码遵循目标模块的 `AGENTS.md` 规约。
2. 若修改了接口、持久化字段或配置键，确保兼容旧数据并同步更新文档与测试。
3. **不要**提交任何真实密钥、本地数据库（`data/`）、日志文件（`logs/`）或本机私有配置（`deploy/application-local.yml`）。
4. 确保 `mvn -B -ntp verify` 全部通过。
