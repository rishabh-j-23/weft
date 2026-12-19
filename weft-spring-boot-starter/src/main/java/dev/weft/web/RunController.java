package dev.weft.web;

import dev.weft.api.ApiException;
import dev.weft.auth.Principal;
import dev.weft.run.ApprovalService;
import dev.weft.run.ApprovalService.DecisionRequest;
import dev.weft.run.CreateRunRequest;
import dev.weft.run.RunService;
import dev.weft.run.RunService.CreateResult;
import dev.weft.run.RunStatus;
import dev.weft.run.RunSummary;
import dev.weft.run.RunViews.RunDetail;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Optional HTTP API for submitting, inspecting, and deciding runs. Registered by
 * {@code WeftWebAutoConfiguration} only when {@code weft.http.enabled=true} (default).
 *
 * <p>Identity comes from the {@link PrincipalResolver} bean. Without a security
 * integration the resolver returns null and the legacy {@code decidedBy} field is used
 * as an unverified subject (no roles); with Spring Security the authenticated principal
 * is used and {@code decidedBy} is ignored.
 */
@RestController
@RequestMapping("/api/runs")
public class RunController {

    private final RunService runs;
    private final ApprovalService approvals;
    private final PrincipalResolver principals;

    public RunController(RunService runs, ApprovalService approvals, PrincipalResolver principals) {
        this.runs = runs;
        this.approvals = approvals;
        this.principals = principals;
    }

    @PostMapping
    public ResponseEntity<RunDetail> create(@Valid @RequestBody CreateRunRequest request,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                            HttpServletRequest http) {
        Principal principal = principals == null ? null : principals.resolve(http);
        CreateResult result = runs.create(request, idempotencyKey, principal == null ? null : principal.subject());
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotency-Replayed", Boolean.toString(result.replayed()))
                .body(result.run());
    }

    @GetMapping
    public List<RunSummary> list(@RequestParam(required = false) String status,
                                 @RequestParam(defaultValue = "50") int limit) {
        RunStatus filter = null;
        if (status != null && !status.isBlank()) {
            try {
                filter = RunStatus.from(status);
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("INVALID_STATUS",
                        "status must be one of RUNNING, WAITING_APPROVAL, SUCCEEDED, FAILED");
            }
        }
        return runs.list(filter, limit);
    }

    @GetMapping("/{runId}")
    public RunDetail get(@PathVariable UUID runId) {
        return runs.get(runId);
    }

    @PostMapping("/{runId}/steps/{stepId}/decision")
    public RunDetail decide(@PathVariable UUID runId, @PathVariable UUID stepId,
                            @RequestBody DecisionRequest request, HttpServletRequest http) {
        Principal principal = principals == null ? null : principals.resolve(http);
        if (principal == null) {
            principal = legacyPrincipal(request);
        }
        approvals.decide(runId, stepId, principal, request);
        return runs.get(runId);
    }

    /**
     * Manually retry the failed step of a FAILED run (admin only in secured mode).
     * Returns the updated run detail; the step is QUEUED and any worker may claim it.
     */
    @PostMapping("/{runId}/retry")
    public RunDetail retry(@PathVariable UUID runId, HttpServletRequest http) {
        Principal principal = principals == null ? null : principals.resolve(http);
        return runs.retryFailedStep(runId, principal == null ? null : principal.subject());
    }

    /**
     * Unsecured-mode fallback: use the request's {@code decidedBy} as the subject with no
     * roles. Role-restricted approvals still fail closed (403 ROLE_REQUIRED).
     */
    private static Principal legacyPrincipal(DecisionRequest request) {
        String decidedBy = request == null || request.decidedBy() == null ? "" : request.decidedBy().trim();
        if (decidedBy.isEmpty()) {
            decidedBy = "reviewer";
        }
        if (decidedBy.length() > 80) {
            throw ApiException.badRequest("INVALID_DECISION", "decidedBy must be at most 80 characters");
        }
        return new Principal(decidedBy, Set.of());
    }
}
