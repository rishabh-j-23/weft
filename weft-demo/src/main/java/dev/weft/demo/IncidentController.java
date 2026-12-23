package dev.weft.demo;

import dev.weft.api.ApiException;
import dev.weft.demo.DemoIncidentData.Incident;
import dev.weft.demo.DemoIncidentData.ServiceInfo;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Offline stand-in for observability and incident tooling used by the durable
 * {@code incident-response} agent: incidents, logs, recent deploys, runbooks, health
 * checks and an idempotent remediation endpoint backed by {@code demo_remediations}.
 * Public like the CRM/refund stand-ins (tools call these endpoints over loopback).
 */
@RestController
@RequestMapping("/api/demo")
public class IncidentController {

    public record RemediationRequest(String action, String service, String targetVersion, String reason) {
    }

    private final DemoIncidentData data;
    private final DemoIncidentStore store;

    public IncidentController(DemoIncidentData data, DemoIncidentStore store) {
        this.data = data;
        this.store = store;
    }

    @GetMapping("/incidents")
    public List<Incident> incidents() {
        return data.incidents();
    }

    @GetMapping("/incidents/{incidentId}")
    public Incident incident(@PathVariable String incidentId) {
        return data.incident(incidentId)
                .orElseThrow(() -> ApiException.notFound("INCIDENT_NOT_FOUND", "No demo incident " + incidentId));
    }

    @GetMapping("/incidents/{incidentId}/logs")
    public Map<String, Object> logs(@PathVariable String incidentId) {
        Incident incident = incident(incidentId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("incidentId", incident.incidentId());
        result.put("service", incident.service());
        result.put("errorSignature", incident.errorSignature());
        result.put("lines", incident.logLines());
        return result;
    }

    @GetMapping("/services/{service}/deploys")
    public Map<String, Object> deploys(@PathVariable String service) {
        ServiceInfo info = service(service);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", info.service());
        result.put("suspectVersion", info.suspectVersion());
        result.put("deploys", info.deploys());
        return result;
    }

    @GetMapping("/services/{service}/runbooks")
    public Map<String, Object> runbooks(@PathVariable String service) {
        ServiceInfo info = service(service);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", info.service());
        result.put("runbooks", info.runbooks());
        return result;
    }

    @GetMapping("/services/{service}/health")
    public Map<String, Object> health(@PathVariable String service) {
        service(service);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", service);
        result.put("status", "healthy");
        result.put("p99LatencyMs", 180);
        result.put("errorRate", new BigDecimal("0.2"));
        result.put("checkedAt", Instant.now().toString());
        return result;
    }

    /**
     * Executes (or replays) a mitigation action. The engine supplies the persisted
     * per-tool-call idempotency key as {@code Idempotency-Key}; the ledger primary key makes
     * a crash replay return the original remediation id instead of acting twice.
     */
    @PostMapping("/incidents/{incidentId}/remediations")
    public Map<String, Object> remediate(@PathVariable String incidentId,
                                         @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                         @RequestBody RemediationRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required");
        }
        if (idempotencyKey.length() > 200) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 200 characters");
        }
        Incident incident = incident(incidentId);
        if (request == null || request.action() == null || request.action().isBlank()) {
            throw ApiException.badRequest("INVALID_REMEDIATION", "action is required");
        }
        if (!"rollback_deployment".equals(request.action())) {
            throw ApiException.unprocessable("UNSUPPORTED_ACTION",
                    "Demo remediation only supports action 'rollback_deployment'");
        }
        if (request.service() == null || !request.service().equals(incident.service())) {
            throw ApiException.unprocessable("REMEDIATION_SERVICE_MISMATCH",
                    "Incident " + incidentId + " belongs to service " + incident.service());
        }
        if (request.targetVersion() == null || request.targetVersion().isBlank()
                || request.targetVersion().length() > 40) {
            throw ApiException.unprocessable("INVALID_TARGET_VERSION", "targetVersion is required (max 40 characters)");
        }
        String reason = request.reason() == null ? "" : request.reason().trim();
        if (reason.length() > 300) {
            reason = reason.substring(0, 300);
        }

        String key = idempotencyKey.trim();
        String remediationId = remediationIdFor(key);
        boolean created = store.insertIfAbsent(key, remediationId, incidentId, incident.service(),
                request.action(), request.targetVersion().trim(), reason);
        DemoIncidentStore.RemediationRow row = store.findByKey(key).orElseThrow();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("remediationId", row.remediationId());
        result.put("incidentId", row.incidentId());
        result.put("action", row.action());
        result.put("service", row.service());
        result.put("targetVersion", row.targetVersion());
        result.put("status", "completed");
        result.put("replayed", !created);
        result.put("ledgerTotal", store.count());
        return result;
    }

    private ServiceInfo service(String service) {
        return data.service(service)
                .orElseThrow(() -> ApiException.notFound("SERVICE_NOT_FOUND", "No demo service " + service));
    }

    private static String remediationIdFor(String key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(key.getBytes(StandardCharsets.UTF_8));
            return "REM-" + HexFormat.of().formatHex(hash, 0, 4).toUpperCase();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
