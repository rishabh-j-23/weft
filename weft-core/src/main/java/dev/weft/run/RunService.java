package dev.weft.run;

import static dev.weft.engine.Advancer.payload;

import dev.weft.api.ApiException;
import dev.weft.common.JsonCodec;
import dev.weft.engine.Advancer;
import dev.weft.engine.WeftMetrics;
import dev.weft.run.RunViews.RunDetail;
import dev.weft.workflow.WorkflowRow;
import dev.weft.workflow.WorkflowStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

public class RunService {

    private static final int MAX_INPUT_BYTES = 65_536;
    private static final int MAX_CREATED_BY = 200;

    private final RunStore runs;
    private final StepStore steps;
    private final AttemptStore attempts;
    private final EventStore events;
    private final WorkflowStore workflows;
    private final RunViewFactory views;
    private final ApprovalDecisionStore decisions;
    private final Advancer advancer;
    private final WeftMetrics metrics;
    private final JsonCodec json;
    private final TransactionTemplate tx;

    public RunService(RunStore runs, StepStore steps, AttemptStore attempts, EventStore events,
                      WorkflowStore workflows, RunViewFactory views, ApprovalDecisionStore decisions,
                      Advancer advancer, WeftMetrics metrics, JsonCodec json, TransactionTemplate tx) {
        this.runs = runs;
        this.steps = steps;
        this.attempts = attempts;
        this.events = events;
        this.workflows = workflows;
        this.views = views;
        this.decisions = decisions;
        this.advancer = advancer;
        this.metrics = metrics;
        this.json = json;
        this.tx = tx;
    }

    public record CreateResult(RunDetail run, boolean replayed) {
    }

    /**
     * Submits a run without a recorded creator (used by callers that authenticate outside
     * the request, tests, or unsecured setups). Equivalent to passing a null creator.
     */
    public CreateResult create(CreateRunRequest request, String idempotencyKeyHeader) {
        return create(request, idempotencyKeyHeader, null);
    }

    /**
     * Submits a run and records who requested it ({@code runs.created_by}). The creator is
     * what separation-of-duties approval policies compare against, so the HTTP layer passes
     * the authenticated principal's subject here.
     */
    public CreateResult create(CreateRunRequest request, String idempotencyKeyHeader, String createdBy) {
        String key = normaliseKey(idempotencyKeyHeader);
        String creator = normaliseCreator(createdBy);
        Map<String, Object> input = request.input() == null ? Map.of() : request.input();
        String fingerprint = fingerprint(request.workflow(), input);

        if (key != null) {
            Optional<CreateResult> replay = replay(key, fingerprint);
            if (replay.isPresent()) {
                return replay.get();
            }
        }

        UUID runId;
        try {
            runId = tx.execute(status -> createInTransaction(request.workflow(), input, key, fingerprint, creator));
        } catch (DataIntegrityViolationException e) {
            // Two concurrent submissions with the same Idempotency-Key: one won the
            // unique index, the other lost. Return the winner's run instead of an error.
            if (key != null) {
                Optional<CreateResult> replay = replay(key, fingerprint);
                if (replay.isPresent()) {
                    return replay.get();
                }
            }
            throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different workflow or input");
        }
        return new CreateResult(get(runId), false);
    }

    public RunDetail get(UUID runId) {
        RunRow run = runs.findById(runId)
                .orElseThrow(() -> ApiException.notFound("RUN_NOT_FOUND", "No run with id " + runId));
        return views.detail(run, steps.findByRunId(runId), attempts.findByRunId(runId), events.findByRunId(runId),
                decisions.findByRunId(runId));
    }

    public List<RunSummary> list(RunStatus status, int requestedLimit) {
        int limit = Math.max(1, Math.min(200, requestedLimit));
        return runs.list(status, limit);
    }

    private UUID createInTransaction(String workflowName, Map<String, Object> input, String key, String fingerprint,
                                     String createdBy) {
        WorkflowRow workflow = workflows.findByName(workflowName)
                .orElseThrow(() -> ApiException.notFound("WORKFLOW_NOT_FOUND",
                        "No workflow named '" + workflowName + "'"));
        if (json.write(input).getBytes(StandardCharsets.UTF_8).length > MAX_INPUT_BYTES) {
            throw ApiException.badRequest("INPUT_TOO_LARGE", "Run input must be at most 64 KiB");
        }

        UUID runId = UUID.randomUUID();
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("input", input);
        context.put("steps", Map.of());

        RunRow run = runs.insert(runId, workflow, json.write(workflow.definition()), input, context, key, fingerprint,
                createdBy);
        events.append(runId, "run.created", payload("workflow", workflow.name(), "version", workflow.version()));
        metrics.runCreated(workflow.name());
        advancer.startNextStep(run, 0, context);
        return runId;
    }

    private Optional<CreateResult> replay(String key, String fingerprint) {
        Optional<RunRow> existing = runs.findByIdempotencyKey(key);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> storedFingerprint = runs.findFingerprintByKey(key);
        if (storedFingerprint.isPresent() && !storedFingerprint.get().equals(fingerprint)) {
            throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different workflow or input");
        }
        return Optional.of(new CreateResult(get(existing.get().id()), true));
    }

    private String fingerprint(String workflow, Map<String, Object> input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((workflow + "\n" + json.write(input)).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static String normaliseKey(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String key = header.trim();
        if (key.length() > 200) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 200 characters");
        }
        return key;
    }

    private static String normaliseCreator(String createdBy) {
        if (createdBy == null || createdBy.isBlank()) {
            return null;
        }
        String creator = createdBy.trim();
        if (creator.length() > MAX_CREATED_BY) {
            throw ApiException.badRequest("INVALID_PRINCIPAL", "createdBy must be at most " + MAX_CREATED_BY + " characters");
        }
        return creator;
    }
}
