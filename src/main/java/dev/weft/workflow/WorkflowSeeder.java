package dev.weft.workflow;

import dev.weft.common.JsonCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * Installs the demo workflow on first start. Never overwrites a user-edited version.
 */
@Component
public class WorkflowSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(WorkflowSeeder.class);

    private final WorkflowService workflows;
    private final JsonCodec json;

    public WorkflowSeeder(WorkflowService workflows, JsonCodec json) {
        this.workflows = workflows;
        this.json = json;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        ClassPathResource resource = new ClassPathResource("workflows/refund-triage.json");
        if (!resource.exists()) {
            return;
        }
        String raw = resource.getContentAsString(StandardCharsets.UTF_8);
        WorkflowDefinition definition = json.readDefinitionStrict(raw);
        WorkflowRow row = workflows.registerIfAbsent(definition);
        log.info("Demo workflow ready: name={} version={}", row.name(), row.version());
    }
}
