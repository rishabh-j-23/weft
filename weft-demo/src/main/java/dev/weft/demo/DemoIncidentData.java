package dev.weft.demo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Offline stand-in for the systems an SRE incident-response agent investigates: the
 * incident record itself, application logs, recent deployments, runbooks and service
 * health. Each incident is a deterministic, self-consistent story so the offline demo and
 * the integration tests do not need real observability infrastructure.
 */
@Component
public class DemoIncidentData {

    public record Incident(String incidentId, String service, String title, String severity, String symptom,
                           String reportedBy, String startedAt, String errorSignature, List<String> logLines) {
    }

    public record Deploy(String version, String deployedAt, String change, String author) {
    }

    public record Runbook(String id, String title, String action, List<String> steps) {
    }

    public record ServiceInfo(String service, String suspectVersion, List<Deploy> deploys, List<Runbook> runbooks) {
    }

    private final Map<String, Incident> incidents = new LinkedHashMap<>();
    private final Map<String, ServiceInfo> services = new LinkedHashMap<>();

    public DemoIncidentData() {
        register("INC-2041", "checkout-api", "Checkout 5xx spike after release 4.8.2", "high",
                "p99 latency 2.4s and 18% HTTP 500s on POST /payments",
                "on-call-bot", "2026-12-23T09:10:00Z",
                "NullPointerException in PaymentIntentProcessor.applyRetryPolicy",
                List.of(
                        "09:10:02 ERROR PaymentController 500 POST /payments java.lang.NullPointerException: "
                                + "Cannot invoke PaymentIntent.getRetryPolicy()",
                        "09:10:03 WARN  PaymentIntentProcessor NullPointerException at "
                                + "PaymentIntentProcessor.applyRetryPolicy(PaymentIntentProcessor.java:142)",
                        "09:10:05 ERROR gateway upstream error rate 18.2% (baseline 0.3%)"),
                "4.8.2",
                List.of(
                        new Deploy("4.8.2", "2026-12-23T08:55:00Z", "Refactor payment retry policy", "priya"),
                        new Deploy("4.8.1", "2026-12-20T14:20:00Z", "Add idempotency key to capture call", "arjun"),
                        new Deploy("4.8.0", "2026-12-18T10:05:00Z", "Enable wallet payments", "priya")),
                List.of(new Runbook("RB-104", "Rollback a faulty checkout deploy", "rollback_deployment",
                        List.of("Confirm the suspect release in recent deploys",
                                "Request on-call approval for the production rollback",
                                "Roll back to the last healthy version",
                                "Verify error rate and p99 latency recovery"))));

        register("INC-2042", "catalog-api", "Catalog memory growth after cache rollout", "medium",
                "Pods OOMKilled every 40 minutes after release 7.1.0",
                "kube-events", "2026-12-23T10:05:00Z",
                "java.lang.OutOfMemoryError: Java heap space",
                List.of(
                        "10:05:11 ERROR CatalogCache  Heap usage 98% after cache warmup",
                        "10:05:12 ERROR Kubelet  Container catalog-api restarted: OOMKilled",
                        "10:05:14 WARN  CatalogCache  Cache entry count 4.2M (previous release 0.6M)"),
                "7.1.0",
                List.of(
                        new Deploy("7.1.0", "2026-12-23T09:40:00Z", "Preload SKU cache at startup", "devon"),
                        new Deploy("7.0.9", "2026-12-19T11:15:00Z", "Fix facet count query", "mei")),
                List.of(new Runbook("RB-110", "Roll back a failing catalog release", "rollback_deployment",
                        List.of("Check OOM events and the suspect deploy",
                                "Request approval for rollback",
                                "Roll back to the previous healthy version",
                                "Confirm pod restarts stop and memory stabilizes"))));

        register("INC-2043", "notifications", "Notification queue backlog", "low",
                "SMS queue lag above 12 minutes and growing",
                "queue-exporter", "2026-12-23T10:20:00Z",
                "ConnectionPoolExhausted: sms-gateway timeout",
                List.of(
                        "10:20:01 WARN  SmsWorker  queue lag 12m 40s (threshold 2m)",
                        "10:20:02 ERROR SmsGateway  ConnectionPoolExhausted after 30000ms waiting for connection",
                        "10:20:03 WARN  SmsWorker  retry burst created by timeout storm"),
                "2.3.4",
                List.of(
                        new Deploy("2.3.4", "2026-12-23T10:00:00Z", "Batch SMS requests per worker", "sana"),
                        new Deploy("2.3.3", "2026-12-21T16:30:00Z", "Tune HTTP client timeouts", "sana")),
                List.of(new Runbook("RB-120", "Recover a backlogged notification worker", "rollback_deployment",
                        List.of("Inspect queue lag and gateway errors",
                                "Request approval to roll back the batching change",
                                "Roll back to the previous worker version",
                                "Confirm queue lag is falling"))));
    }

    private void register(String incidentId, String service, String title, String severity, String symptom,
                          String reportedBy, String startedAt, String errorSignature, List<String> logLines,
                          String suspectVersion, List<Deploy> deploys, List<Runbook> runbooks) {
        incidents.put(incidentId, new Incident(incidentId, service, title, severity, symptom, reportedBy, startedAt,
                errorSignature, logLines));
        services.put(service, new ServiceInfo(service, suspectVersion, deploys, runbooks));
    }

    public List<Incident> incidents() {
        return List.copyOf(incidents.values());
    }

    public Optional<Incident> incident(String incidentId) {
        return Optional.ofNullable(incidents.get(incidentId));
    }

    public Optional<ServiceInfo> service(String service) {
        return Optional.ofNullable(services.get(service));
    }
}
