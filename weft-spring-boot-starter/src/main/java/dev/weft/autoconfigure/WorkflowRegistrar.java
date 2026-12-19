package dev.weft.autoconfigure;

import dev.weft.workflow.WorkflowRow;
import dev.weft.workflow.WorkflowService;
import dev.weft.workflow.dsl.Workflow;
import java.util.HashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;

/**
 * Publishes every {@link Workflow} bean declared by the application to the workflow
 * registry on startup. Identical definitions are left untouched; changed Java
 * definitions bump the workflow version (existing runs keep their snapshotted version).
 *
 * <p>Runs after singleton initialisation, which is after {@code AgentToolScanner} has
 * populated the {@link dev.weft.tool.ToolRegistry}, so workflows that reference
 * missing tools fail fast instead of at the first execution.
 */
public class WorkflowRegistrar implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(WorkflowRegistrar.class);

    private final WorkflowService workflows;
    private final ObjectProvider<Workflow> workflowBeans;

    public WorkflowRegistrar(WorkflowService workflows, ObjectProvider<Workflow> workflowBeans) {
        this.workflows = workflows;
        this.workflowBeans = workflowBeans;
    }

    @Override
    public void run(ApplicationArguments args) {
        Set<String> seen = new HashSet<>();
        workflowBeans.orderedStream().forEach(workflow -> {
            String name = workflow.definition().name();
            if (name != null && !seen.add(name)) {
                throw new IllegalStateException("Multiple Workflow beans declare the name '" + name + "'");
            }
            WorkflowRow row = workflows.registerIfChanged(workflow.definition());
            log.info("Workflow '{}' ready: version={}, steps={}", row.name(), row.version(),
                    row.definition().steps().size());
        });
    }
}
