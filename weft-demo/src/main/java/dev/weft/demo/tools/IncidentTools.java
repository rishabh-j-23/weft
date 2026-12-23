package dev.weft.demo.tools;

import dev.weft.tool.AgentTool;
import dev.weft.tool.StepContext;
import dev.weft.tool.ToolException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Typed tools for the durable {@code incident-response} agent. Read-only diagnostics
 * (incident, logs, deploys, runbooks, health) are safe to call automatically; the
 * mutating {@code rollback_deployment} tool is gated by a per-tool approval policy in the
 * workflow and sends the agent's per-tool-call idempotency key to the remediation ledger.
 */
@Component
public class IncidentTools {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {
    };

    private final RestClient client;

    public IncidentTools(RestClient weftDemoClient) {
        this.client = weftDemoClient;
    }

    @AgentTool(name = ToolNames.GET_INCIDENT,
            description = "Fetches the incident record: affected service, severity, title, symptom and reporter.")
    public Map<String, Object> getIncident(GetIncidentArgs args, StepContext context) {
        if (args == null || args.incidentId() == null || args.incidentId().isBlank()) {
            throw ToolException.permanent("get_incident requires incidentId");
        }
        return get("get_incident", "incident " + args.incidentId(), context,
                "/api/demo/incidents/{incidentId}", args.incidentId());
    }

    @AgentTool(name = ToolNames.QUERY_LOGS,
            description = "Queries recent application logs for the incident's service and returns the error signature.")
    public Map<String, Object> queryLogs(QueryLogsArgs args, StepContext context) {
        if (args == null || args.incidentId() == null || args.incidentId().isBlank()) {
            throw ToolException.permanent("query_logs requires incidentId");
        }
        return get("query_logs", "logs for " + args.incidentId(), context,
                "/api/demo/incidents/{incidentId}/logs", args.incidentId());
    }

    @AgentTool(name = ToolNames.GET_RECENT_DEPLOYS,
            description = "Lists recent deployments for a service and identifies the suspect version.")
    public Map<String, Object> getRecentDeploys(GetDeploysArgs args, StepContext context) {
        if (args == null || args.service() == null || args.service().isBlank()) {
            throw ToolException.permanent("get_recent_deploys requires service");
        }
        return get("get_recent_deploys", "deploys for " + args.service(), context,
                "/api/demo/services/{service}/deploys", args.service());
    }

    @AgentTool(name = ToolNames.SEARCH_RUNBOOKS,
            description = "Searches runbooks for a service and returns the recommended action and step-by-step procedure.")
    public Map<String, Object> searchRunbooks(SearchRunbooksArgs args, StepContext context) {
        if (args == null || args.service() == null || args.service().isBlank()) {
            throw ToolException.permanent("search_runbooks requires service");
        }
        return get("search_runbooks", "runbooks for " + args.service(), context,
                "/api/demo/services/{service}/runbooks", args.service());
    }

    @AgentTool(name = ToolNames.CHECK_SERVICE_HEALTH,
            description = "Checks service health (status, p99 latency, error rate) to verify recovery after remediation.")
    public Map<String, Object> checkServiceHealth(CheckServiceHealthArgs args, StepContext context) {
        if (args == null || args.service() == null || args.service().isBlank()) {
            throw ToolException.permanent("check_service_health requires service");
        }
        return get("check_service_health", "health for " + args.service(), context,
                "/api/demo/services/{service}/health", args.service());
    }

    @AgentTool(name = ToolNames.ROLLBACK_DEPLOYMENT,
            description = "Rolls a service back to a previous healthy version. Requires on-call approval and is idempotent per tool call.")
    public Map<String, Object> rollbackDeployment(RollbackDeploymentArgs args, StepContext context) {
        if (args == null || args.incidentId() == null || args.service() == null || args.targetVersion() == null) {
            throw ToolException.permanent("rollback_deployment requires incidentId, service and targetVersion");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", "rollback_deployment");
        body.put("service", args.service());
        body.put("targetVersion", args.targetVersion());
        body.put("reason", args.reason() == null ? "" : args.reason());
        try {
            Map<String, Object> result = client.post()
                    .uri("/api/demo/incidents/{incidentId}/remediations", args.incidentId())
                    // Persisted per-call key: a crash replay or lease takeover gets the same remediation id.
                    .header("Idempotency-Key", context.idempotencyKey())
                    .header("X-Run-Id", context.runId().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(MAP);
            if (result == null) {
                throw new ToolException("rollback_deployment for " + args.service() + " returned an empty response", true);
            }
            return result;
        } catch (RestClientResponseException e) {
            throw new ToolException(ToolHttp.httpError("rollback_deployment", args.service(), e),
                    ToolHttp.isRetryable(e.getStatusCode().value()));
        } catch (ResourceAccessException e) {
            throw new ToolException("rollback_deployment for " + args.service() + " failed: "
                    + ToolHttp.rootMessage(e), true, e);
        }
    }

    private Map<String, Object> get(String operation, String target, StepContext context, String uri, Object... vars) {
        try {
            Map<String, Object> result = client.get()
                    .uri(uri, vars)
                    .header("X-Run-Id", context.runId().toString())
                    .retrieve()
                    .body(MAP);
            if (result == null) {
                throw new ToolException(operation + " for " + target + " returned an empty response", true);
            }
            return result;
        } catch (RestClientResponseException e) {
            throw new ToolException(ToolHttp.httpError(operation, target, e),
                    ToolHttp.isRetryable(e.getStatusCode().value()));
        } catch (ResourceAccessException e) {
            throw new ToolException(operation + " for " + target + " failed: " + ToolHttp.rootMessage(e), true, e);
        }
    }
}
