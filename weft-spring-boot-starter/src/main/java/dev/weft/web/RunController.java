package dev.weft.web;

import dev.weft.api.ApiException;
import dev.weft.run.ApprovalService;
import dev.weft.run.ApprovalService.DecisionRequest;
import dev.weft.run.CreateRunRequest;
import dev.weft.run.RunService;
import dev.weft.run.RunService.CreateResult;
import dev.weft.run.RunStatus;
import dev.weft.run.RunSummary;
import dev.weft.run.RunViews.RunDetail;
import jakarta.validation.Valid;
import java.util.List;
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
 */
@RestController
@RequestMapping("/api/runs")
public class RunController {

    private final RunService runs;
    private final ApprovalService approvals;

    public RunController(RunService runs, ApprovalService approvals) {
        this.runs = runs;
        this.approvals = approvals;
    }

    @PostMapping
    public ResponseEntity<RunDetail> create(@Valid @RequestBody CreateRunRequest request,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        CreateResult result = runs.create(request, idempotencyKey);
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
                            @RequestBody DecisionRequest request) {
        approvals.decide(runId, stepId, request);
        return runs.get(runId);
    }
}
