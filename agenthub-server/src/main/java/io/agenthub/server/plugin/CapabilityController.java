package io.agenthub.server.plugin;

import io.agenthub.server.plugin.CapabilityService.Capability;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class CapabilityController {
    private final CapabilityService capabilities;

    CapabilityController(CapabilityService capabilities) {
        this.capabilities = capabilities;
    }

    /** 发现 MCP 工具。{@code endpoint} 与 {@code credentialRef} 来自登记表单，为空时使用部署默认服务。 */
    @GetMapping("/capabilities/mcp-tools")
    List<String> mcpTools(@RequestParam(required = false) String endpoint,
                          @RequestParam(required = false) String credentialRef) {
        return capabilities.discoverMcp(endpoint, credentialRef);
    }

    /** 测试连接：按表单当前内容校验并实际连一次，不保存记录。 */
    @PostMapping("/capabilities/check")
    Map<String, Object> check(@RequestBody Capability capability) {
        var result = capabilities.check(capability);
        return Map.of("message", result.message(), "warning", result.warning());
    }

    @GetMapping("/demo/report")
    Map<String, Object> demoReport(@RequestParam String station) {
        return Map.of("station", station, "columns", List.of("站号", "产量（吨）"), "source", "DMS 演示接口");
    }

    @PostMapping("/capabilities")
    @ResponseStatus(HttpStatus.CREATED)
    Capability capability(@RequestBody Capability capability) { return capabilities.register(capability); }

    /** 修改已登记的能力：标识、类型和来源不变，其余内容重新校验后覆盖。 */
    @PutMapping("/capabilities/{id}")
    Capability update(@PathVariable String id, @RequestBody Capability capability) {
        return capabilities.update(id, capability);
    }

    /** 删除能力。仍被智能体引用时拒绝，先解除绑定再删。 */
    @DeleteMapping("/capabilities/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String id) {
        capabilities.delete(id);
    }
}
