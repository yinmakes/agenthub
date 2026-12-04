package io.agenthub.server.config;

import io.agenthub.server.config.ModelSettingsService.Settings;
import io.agenthub.server.config.ModelSettingsService.Status;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class ModelSettingsController {
    private final ModelSettingsService settings;

    ModelSettingsController(ModelSettingsService settings) {
        this.settings = settings;
    }

    @GetMapping("/model-settings")
    Status status() {
        return settings.status();
    }

    /** 运行时切换模型配置，立即生效于后续运行；不写入任何存储。 */
    @PutMapping("/model-settings")
    Status apply(@RequestBody Settings next) {
        settings.apply(next);
        return settings.status();
    }

    /** 清除运行时覆盖，恢复部署配置。 */
    @DeleteMapping("/model-settings")
    Status reset() {
        settings.reset();
        return settings.status();
    }
}
