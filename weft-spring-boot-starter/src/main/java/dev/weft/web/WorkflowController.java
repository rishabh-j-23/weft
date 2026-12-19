package dev.weft.web;

import com.fasterxml.jackson.databind.JsonNode;
import dev.weft.common.JsonCodec;
import dev.weft.workflow.WorkflowDefinition;
import dev.weft.workflow.WorkflowService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Workflow inspection plus the secondary JSON registration API. Most applications
 * define workflows as Java {@code Workflow} beans; JSON registration remains for
 * tooling and for tool-less definitions submitted at runtime. Tool steps registered
 * this way must reference a handler that already exists in the running application.
 */
@RestController
@RequestMapping("/api/workflows")
public class WorkflowController {

    private final WorkflowService workflows;
    private final JsonCodec json;

    public WorkflowController(WorkflowService workflows, JsonCodec json) {
        this.workflows = workflows;
        this.json = json;
    }

    @GetMapping
    public List<WorkflowDefinition> list() {
        return workflows.list();
    }

    @GetMapping("/{name}")
    public WorkflowDefinition get(@PathVariable String name) {
        return workflows.get(name).definition();
    }

    @PostMapping
    public ResponseEntity<WorkflowDefinition> register(@RequestBody JsonNode body) {
        WorkflowDefinition saved = workflows.registerFromJson(json.writeTree(body));
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }
}
