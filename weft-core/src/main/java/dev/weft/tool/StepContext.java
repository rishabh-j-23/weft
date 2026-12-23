package dev.weft.tool;

import dev.weft.common.JsonCodec;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Typed, read-only view of a run handed to a tool step or an agent tool call.
 *
 * <p>Tools read run input ({@link #input(Class)}, {@link #input(String, Class)}) and
 * outputs committed by earlier steps ({@link #output(String, Class)}) as their own
 * Java types (records/POJOs) through Jackson. Everything is a snapshot: a tool can
 * never mutate the persisted run context directly.
 *
 * <p>Classic tool steps use {@link #idempotencyKey()} = {@code <runId>:<stepKey>}.
 * Agent tool calls get one stable key per call:
 * {@code <runId>:<stepKey>:<toolCallId>}, persisted before the tool runs.
 */
public final class StepContext {

    private final JsonCodec json;
    private final UUID runId;
    private final String workflowName;
    private final int workflowVersion;
    private final String stepKey;
    private final int attempt;
    private final Map<String, Object> input;
    private final Map<String, Object> outputs;
    private final String baseUrl;
    private final String toolCallId;
    private final String toolName;
    private final String idempotencyKey;

    public StepContext(JsonCodec json, UUID runId, String workflowName, int workflowVersion,
                       String stepKey, int attempt, Map<String, Object> input,
                       Map<String, Object> outputs, String baseUrl) {
        this(json, runId, workflowName, workflowVersion, stepKey, attempt, input, outputs, baseUrl, null, null);
    }

    public StepContext(JsonCodec json, UUID runId, String workflowName, int workflowVersion,
                       String stepKey, int attempt, Map<String, Object> input,
                       Map<String, Object> outputs, String baseUrl, String toolCallId, String toolName) {
        this.json = json;
        this.runId = runId;
        this.workflowName = workflowName;
        this.workflowVersion = workflowVersion;
        this.stepKey = stepKey;
        this.attempt = attempt;
        this.input = input == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(input));
        this.outputs = outputs == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(outputs));
        this.baseUrl = baseUrl;
        this.toolCallId = toolCallId;
        this.toolName = toolName;
        this.idempotencyKey = runId + ":" + stepKey + (toolCallId == null || toolCallId.isBlank() ? "" : ":" + toolCallId);
    }

    public UUID runId() {
        return runId;
    }

    public String workflowName() {
        return workflowName;
    }

    public int workflowVersion() {
        return workflowVersion;
    }

    public String stepKey() {
        return stepKey;
    }

    public int attempt() {
        return attempt;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String toolCallId() {
        return toolCallId;
    }

    public String toolName() {
        return toolName;
    }

    /**
     * Stable key for this call. Identical on every retry and after crash recovery,
     * which makes it suitable as an Idempotency-Key for downstream side effects.
     */
    public String idempotencyKey() {
        return idempotencyKey;
    }

    public Map<String, Object> input() {
        return input;
    }

    /**
     * Converts the whole run input map into a Java type (for example a record).
     */
    public <T> T input(Class<T> type) {
        return json.convert(input, type);
    }

    /**
     * Converts one top-level input field; returns null when the field is absent.
     */
    public <T> T input(String field, Class<T> type) {
        Object value = input.get(field);
        return value == null ? null : json.convert(value, type);
    }

    public Map<String, Object> outputs() {
        return outputs;
    }

    public boolean hasOutput(String stepKey) {
        return outputs.containsKey(stepKey);
    }

    public Object output(String stepKey) {
        return outputs.get(stepKey);
    }

    /**
     * Converts the committed output of an earlier step into a Java type. Only outputs
     * of steps that already succeeded (or were approved) are visible.
     */
    public <T> T output(String stepKey, Class<T> type) {
        if (!outputs.containsKey(stepKey)) {
            throw new IllegalArgumentException("No committed output for step '" + stepKey + "' in run " + runId);
        }
        return json.convert(outputs.get(stepKey), type);
    }
}
