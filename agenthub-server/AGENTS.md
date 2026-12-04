# Server 后端规约

适用于 `agenthub-server/`。通用规则见 [根目录 AGENTS.md](../AGENTS.md)。

## 按业务组织代码

在 `io.agenthub.server` 下按业务划分包。每个业务包内再按 HTTP 入口、用例与数据访问划分职责。

| 包 | 归属 |
| --- | --- |
| `agent` | Agent 定义、技能版本和能力绑定 |
| `skill` | 技能草稿、导入与发布版本 |
| `plugin` | 能力登记、连接校验和工具装配。各协议的连接逻辑放在 `plugin.connections` |
| `execution` | 入队、运行快照、状态和工具事件 |
| `storage` | `Catalog` 的通用持久化，各业务包维护自己的 `Catalog.Kind<T>` |
| `config`、`credential`、`security` | Spring 组件装配、部署凭据解析、本机访问边界 |

- Controller 解析 HTTP 参数并调用所属 Service。业务校验、跨资源引用检查、状态流转和事务边界由对应的 Service 负责。
- 跨业务包通过资源所属模块的方法读取数据。将 AgentScope SDK 留在 Runtime，`RuntimeConfiguration` 负责装配，`plugin` 负责引用 Runtime 工具并完成装配。
- 改动技能发布或运行快照时，保持已发布版本及已入队任务的语义。执行按入队快照使用技能和授权能力，草稿试跑只开放演示能力。

## Controller 与 DTO

- 使用 `@RestController` 和 `@RequestMapping("/api")`，在方法上按语义使用 `@GetMapping`、`@PostMapping` 或 `@PutMapping` 等，沿用当前业务资源路径。
- 使用构造器注入，将依赖声明为 `private final`。路径参数、查询参数和请求体沿用 `@PathVariable`、`@RequestParam`、`@RequestBody` 等绑定方式，字段名与前端一致。
- 简单请求或响应优先用 Java `record`。仅由一个 Controller 使用的请求类型可放在该 Controller 内，共用类型由其业务包维护。
- 成功响应沿用现有 API 的对象或列表形状，并使用对应的 HTTP 状态。预期请求错误由 `ApiErrors` 映射成 HTTP 状态和 `message`，由前端 `api.js` 统一读取。

## 存储、日志与异常

- 使用 `Catalog` 持久化业务记录。修改持久化 ID、JSON 字段或状态时，检查旧记录读取和后续业务操作。新增缓存时明确容量或清理方式。
- 使用 SLF4J 参数化日志。关键业务结果可记 `info`，可恢复的降级按情况记 `warn`，需要排查的故障在负责处理的边界记 `error` 并传入异常对象保留堆栈。
- 对可恢复的失败给出可追踪的日志或运行状态。异步执行失败时按现有流程写入终态，日志使用安全的资源 ID 或运行 ID 关联问题。
- 能力配置保存凭据引用名，由 `RuntimeCredentials` 在连接校验或工具装配时解析。运行快照和 API 只记录允许公开的配置字段。

## Controller 示例

以下节选自 [ExecutionController](src/main/java/io/agenthub/server/execution/ExecutionController.java)，展示构造器注入、请求 `record` 和异步接收状态。

```java
@RestController
@RequestMapping("/api")
class ExecutionController {
    private final ExecutionService execution;

    ExecutionController(ExecutionService execution) {
        this.execution = execution;
    }

    @PostMapping("/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ExecutionService.Run start(@RequestBody RunRequest request) {
        return execution.enqueue(request.agentId(), request.task(), request.draftName());
    }

    record RunRequest(String agentId, String task, String draftName) {}
}
```
