package dev.weft.workflow.dsl;

import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.WorkflowDefinition;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Typed Java builder for a workflow definition. A Spring application declares one
 * {@code @Bean} of this type per workflow; the starter registers it on startup.
 *
 * <pre>{@code
 * @Bean
 * Workflow refundTriage() {
 *     return Workflow.named("refund-triage")
 *         .description("Triage, look up, approve if needed, refund, reply")
 *         .step("triage", s -> s.name("Classify request").retry(2, 200, 2.0, 1000)
 *                 .llmJson("You are a refund triage classifier...", "Customer: {{ input.message }}"))
 *         .step("lookup_order", s -> s.retry(4, 300, 2.0, 2000).tool("lookup_order"))
 *         .step("approval", s -> s.when("input.amount > 250 or steps.triage.output.risk == 'high'")
 *                 .approval("Approve refund of INR {{ input.amount }}?", 3600))
 *         .step("issue_refund", s -> s.when("steps.triage.output.decision == 'approve'")
 *                 .retry(4, 300, 2.0, 2000).tool("issue_refund"))
 *         .step("reply", s -> s.when("steps.triage.output.decision == 'approve'")
 *                 .llm("You are a warm, concise customer support agent.", "Write the reply to {{ input.customerName }}..."))
 *         .build();
 * }
 * }</pre>
 *
 * <p>The builder produces the same serialisable {@link WorkflowDefinition} used by
 * the JSON API; the definition is snapshotted per run, while tool/LLM/HTTP bodies
 * stay in the application. Expressions ({@code when}, prompt templates, URL/body
 * templates) remain strings evaluated in the sandboxed SpEL context.
 */
public final class Workflow {

    private final WorkflowDefinition definition;

    private Workflow(WorkflowDefinition definition) {
        this.definition = definition;
    }

    public static Builder named(String name) {
        return new Builder(name);
    }

    public String name() {
        return definition.name();
    }

    public String description() {
        return definition.description();
    }

    public List<StepDefinition> steps() {
        return definition.steps();
    }

    public WorkflowDefinition definition() {
        return definition;
    }

    @Override
    public String toString() {
        return "Workflow[" + definition.name() + ", " + definition.steps().size() + " steps]";
    }

    public static final class Builder {

        private final String name;
        private String description = "";
        private final List<StepDefinition> steps = new ArrayList<>();

        private Builder(String name) {
            this.name = name;
        }

        public Builder description(String description) {
            this.description = description == null ? "" : description;
            return this;
        }

        /**
         * Adds a step configured through the fluent {@link StepBuilder}.
         */
        public Builder step(String key, Consumer<StepBuilder> customizer) {
            Objects.requireNonNull(customizer, "step customizer");
            StepBuilder step = new StepBuilder(key);
            customizer.accept(step);
            steps.add(step.build());
            return this;
        }

        /**
         * Adds an already-built step (useful when steps are composed in separate methods).
         */
        public Builder step(StepBuilder step) {
            steps.add(Objects.requireNonNull(step, "step").build());
            return this;
        }

        public Workflow build() {
            return new Workflow(new WorkflowDefinition(name, description, steps));
        }
    }
}
