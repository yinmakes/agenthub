package io.agenthub.server.config;

import io.agenthub.server.config.ModelSettingsService.ModelProfile;
import io.agenthub.server.config.ModelSettingsService.ProfileInput;
import io.agenthub.server.config.ModelSettingsService.Settings;
import io.agenthub.server.config.ModelSettingsService.Status;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class ModelSettingsController {
    private final ModelSettingsService settings;

    ModelSettingsController(ModelSettingsService settings) {
        this.settings = settings;
    }

    record ProfileRequest(String name, String mode, String modelName, String baseUrl,
                          String completionsPath, String credentialRef, String apiKey,
                          Boolean clearSecret, Boolean activate) {
        ProfileInput toInput() {
            return new ProfileInput(name, mode, modelName, baseUrl, completionsPath, credentialRef, apiKey, clearSecret);
        }
    }

    @GetMapping("/model-settings")
    Status status() {
        return settings.status();
    }

    /** 运行时临时切换模型配置，立即生效于后续运行。 */
    @PutMapping("/model-settings")
    Status apply(@RequestBody Settings next) {
        settings.apply(next);
        return settings.status();
    }

    /** 清除运行时覆盖与持久化选中项，恢复部署默认配置。 */
    @DeleteMapping("/model-settings")
    Status reset() {
        settings.reset();
        return settings.status();
    }

    @PostMapping("/model-settings/profiles")
    @ResponseStatus(HttpStatus.CREATED)
    ModelProfile createProfile(@RequestBody ProfileRequest request) {
        return settings.createProfile(request.toInput(), Boolean.TRUE.equals(request.activate()));
    }

    @PutMapping("/model-settings/profiles/{id}")
    ModelProfile updateProfile(@PathVariable String id, @RequestBody ProfileRequest request) {
        return settings.updateProfile(id, request.toInput());
    }

    @DeleteMapping("/model-settings/profiles/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteProfile(@PathVariable String id) {
        settings.deleteProfile(id);
    }

    @PostMapping("/model-settings/profiles/{id}/activate")
    Status activateProfile(@PathVariable String id) {
        return settings.activateProfile(id);
    }
}
