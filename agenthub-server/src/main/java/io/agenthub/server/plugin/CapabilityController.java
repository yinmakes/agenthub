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
    Map<String, String> check(@RequestBody Capability capability) {
        return Map.of("message", capabilities.check(capability));
    }

    @GetMapping("/demo/report")
    Map<String, Object> demoReport(@RequestParam String station) {
        return Map.of("station", station, "columns", List.of("站号", "产量（吨）"), "source", "DMS 演示接口");
    }

    @PostMapping("/capabilities")
    @ResponseStatus(HttpStatus.CREATED)
    Capability capability(@RequestBody Capability capability) { return capabilities.register(capability); }
}
