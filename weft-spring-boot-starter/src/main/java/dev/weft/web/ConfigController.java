package dev.weft.web;

import dev.weft.config.WeftProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only view of the effective weft configuration for operators (ADMIN in the security
 * starter). Secrets are never returned: API keys are reduced to booleans. Values are bound
 * at startup; change them through environment variables / {@code application.yml} and
 * restart (see docs/DEPLOY.md and docs/API.md).
 */
@RestController
@RequestMapping("/api/config")
public class ConfigController {

    private final WeftProperties properties;
    private final Environment environment;

    public ConfigController(WeftProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    @GetMapping
    public Map<String, Object> config() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("baseUrl", properties.baseUrl());
        out.put("apiKeyConfigured", properties.apiKeyConfigured());

        Map<String, Object> engine = new LinkedHashMap<>();
        engine.put("enabled", bool("weft.enabled", true));
        engine.put("httpEnabled", bool("weft.http.enabled", true));
        engine.put("aopEnabled", bool("weft.aop.enabled", true));
        out.put("engine", engine);

        WeftProperties.Worker worker = properties.worker();
        Map<String, Object> workerView = new LinkedHashMap<>();
        workerView.put("enabled", worker.enabled());
        workerView.put("concurrency", worker.concurrency());
        workerView.put("pollIntervalMs", worker.pollIntervalMs());
        workerView.put("leaseDurationMs", worker.leaseDurationMs());
        workerView.put("heartbeatIntervalMs", worker.heartbeatIntervalMs());
        workerView.put("reaperIntervalMs", worker.reaperIntervalMs());
        out.put("worker", workerView);

        WeftProperties.Llm llm = properties.llm();
        Map<String, Object> llmView = new LinkedHashMap<>();
        llmView.put("provider", llm.provider());
        llmView.put("baseUrl", llm.baseUrl());
        llmView.put("defaultModel", llm.defaultModel());
        llmView.put("timeoutSeconds", llm.timeoutSeconds());
        llmView.put("apiKeyConfigured", !llm.apiKey().isBlank());
        llmView.put("inputUsdPerMillionTokens", llm.inputUsdPerMillionTokens());
        llmView.put("outputUsdPerMillionTokens", llm.outputUsdPerMillionTokens());
        out.put("llm", llmView);

        Map<String, Object> security = new LinkedHashMap<>();
        security.put("enabled", bool("weft.security.enabled", true));
        security.put("mode", environment.getProperty("weft.security.mode", "basic"));
        out.put("security", security);

        out.put("notes", java.util.List.of(
                "Read-only effective configuration; values are bound at startup.",
                "Change them via environment variables or application.yml and restart the app."));
        return out;
    }

    private boolean bool(String key, boolean fallback) {
        String value = environment.getProperty(key);
        return value == null || value.isBlank() ? fallback : Boolean.parseBoolean(value.trim());
    }
}
