package dev.weft.demo.tools;

/**
 * Typed view of the {@code triage} LLM step output, read by the refund tool through
 * {@code StepContext.output("triage", TriageResult.class)}.
 */
public record TriageResult(String intent, String decision, String risk, String reason) {
}
