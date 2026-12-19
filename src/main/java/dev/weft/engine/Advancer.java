package dev.weft.engine;

import dev.weft.run.EventStore;
import dev.weft.run.RunRow;
import dev.weft.run.RunStatus;
import dev.weft.run.RunStore;
import dev.weft.run.StepStatus;
import dev.weft.run.StepStore;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.WorkflowDefinition;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Moves a run forward after a step succeeds (or when a run is created). Evaluates
 * each upcoming step's optional {@code when} guard, records skipped steps explicitly,
 * and queues the first step that should run. Must be called with the run row already
 * locked by the surrounding transaction.
 */
@Component
public class Advancer {

    private final RunStore runs;
    private final StepStore steps;
    private final EventStore events;
    private final Expressions expressions;
    private final WeftMetrics metrics;

    public Advancer(RunStore runs, StepStore steps, EventStore events, Expressions expressions, WeftMetrics metrics) {
        this.runs = runs;
        this.steps = steps;
        this.events = events;
        this.expressions = expressions;
        this.metrics = metrics;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void startNextStep(RunRow run, int fromIndex, Map<String, Object> context) {
        WorkflowDefinition definition = run.definition();
        List<StepDefinition> definitions = definition.steps();

        for (int index = fromIndex; index < definitions.size(); index++) {
            StepDefinition step = definitions.get(index);
            if (step.hasCondition()) {
                boolean active;
                try {
                    active = expressions.condition(step.when(), context);
                } catch (RuntimeException e) {
                    String error = "Condition for step '" + step.key() + "' failed: " + rootMessage(e);
                    runs.markFailed(run.id(), error);
                    events.append(run.id(), "run.failed", payload(
                            "step", step.key(),
                            "error", error));
                    metrics.runFinished(run.workflowName(), RunStatus.FAILED);
                    return;
                }
                if (!active) {
                    steps.insert(run.id(), index, step, StepStatus.SKIPPED, UUID.randomUUID());
                    events.append(run.id(), "step.skipped", payload(
                            "step", step.key(),
                            "index", index,
                            "type", step.type().wire(),
                            "reason", "condition evaluated to false"));
                    metrics.stepSkipped(step.type());
                    continue;
                }
            }

            steps.insert(run.id(), index, step, StepStatus.QUEUED, UUID.randomUUID());
            runs.markRunning(run.id(), context, index);
            events.append(run.id(), "step.queued", payload(
                    "step", step.key(),
                    "index", index,
                    "type", step.type().wire()));
            return;
        }

        runs.markSucceeded(run.id(), context);
        events.append(run.id(), "run.succeeded", Map.of());
        metrics.runFinished(run.workflowName(), RunStatus.SUCCEEDED);
    }

    public static Map<String, Object> payload(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }

    public static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        if (message == null || message.isBlank()) {
            message = current.getClass().getSimpleName();
        }
        return message.length() > 400 ? message.substring(0, 400) : message;
    }
}
