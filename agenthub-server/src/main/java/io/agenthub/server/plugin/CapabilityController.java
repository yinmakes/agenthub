package io.agenthub.server.plugin;

import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.CapabilityService.CapabilityRequest;
import io.agenthub.server.security.AccessControl;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class CapabilityController {
    private final CapabilityService capabilities;
    private final boolean demoEnabled;

    CapabilityController(CapabilityService capabilities,
                         @Value("${agenthub.demo.enabled:true}") boolean demoEnabled) {
        this.capabilities = capabilities;
        this.demoEnabled = demoEnabled;
    }

    record McpDiscoverRequest(String id, String endpoint, String credentialRef, String secret) {}

    /** 发现 MCP 工具（兼容旧 GET 调用）。 */
    @GetMapping("/capabilities/mcp-tools")
    List<String> mcpTools(@RequestParam(required = false) String endpoint,
                          @RequestParam(required = false) String credentialRef) {
        return capabilities.discoverMcp(endpoint, credentialRef);
    }

    /** 发现 MCP 工具（POST，避免明文令牌出现在 URL 查询串中）。 */
    @PostMapping("/capabilities/mcp-tools")
    List<String> discoverMcp(@RequestBody McpDiscoverRequest request, HttpServletRequest httpRequest) {
        return capabilities.discoverMcp(request.id(), request.endpoint(), request.credentialRef(), request.secret(),
                AccessControl.actor(httpRequest));
    }

    /** 测试连接：按表单当前内容校验并实际连一次，不保存记录。 */
    @PostMapping("/capabilities/check")
    Map<String, Object> check(@RequestBody CapabilityRequest request, HttpServletRequest httpRequest) {
        var result = capabilities.check(request, AccessControl.actor(httpRequest));
        return Map.of("message", result.message(), "warning", result.warning());
    }

    @GetMapping("/demo/report")
    Map<String, Object> demoReport(@RequestParam String station) {
        if (!demoEnabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "演示接口已关闭");
        }
        return Map.of("station", station, "columns", List.of("站号", "产量（吨）"), "source", "DMS 演示接口");
    }

    @PostMapping("/capabilities")
    @ResponseStatus(HttpStatus.CREATED)
    Capability capability(@RequestBody CapabilityRequest request, HttpServletRequest httpRequest) {
        return capabilities.register(request, AccessControl.actor(httpRequest));
    }

    /** 修改已登记的能力：标识、类型和来源不变，其余内容重新校验后覆盖。 */
    @PutMapping("/capabilities/{id}")
    Capability update(@PathVariable String id, @RequestBody CapabilityRequest request, HttpServletRequest httpRequest) {
        return capabilities.update(id, request, AccessControl.actor(httpRequest));
    }

    /** 删除能力。仍被智能体引用时拒绝，先解除绑定再删。 */
    @DeleteMapping("/capabilities/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String id, HttpServletRequest httpRequest) {
        capabilities.delete(id, AccessControl.actor(httpRequest));
    }
}
