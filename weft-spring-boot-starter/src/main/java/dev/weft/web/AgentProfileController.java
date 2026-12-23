package dev.weft.web;

import dev.weft.workflow.AgentConfig;
import dev.weft.workflow.AgentProfile;
import dev.weft.workflow.AgentProfileService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * CRUD for reusable agent configuration profiles ({@code agent_profiles}). Writes are
 * ADMIN-only in the optional security starter. Workflows reference a profile with
 * {@code agent.profile}; {@code WorkflowService} merges it with inline fields and
 * snapshots the concrete config at registration, so editing a profile only affects
 * workflows registered after the edit.
 */
@RestController
@RequestMapping("/api/agent-profiles")
public class AgentProfileController {

    public record ProfileRequest(String name, String description, AgentConfig config) {
    }

    private final AgentProfileService profiles;

    public AgentProfileController(AgentProfileService profiles) {
        this.profiles = profiles;
    }

    @GetMapping
    public List<AgentProfile> list() {
        return profiles.list();
    }

    @GetMapping("/{name}")
    public AgentProfile get(@PathVariable String name) {
        return profiles.get(name);
    }

    /**
     * Creates or updates (bumps version) an agent profile. The body carries the full
     * profile: {@code {name, description, config}}, where {@code config} uses the same
     * fields as an agent step's {@code agent} block; {@code prompt} may be omitted when
     * the referencing workflow supplies it.
     */
    @PostMapping
    public ResponseEntity<AgentProfile> save(@RequestBody ProfileRequest request) {
        AgentProfile saved = profiles.save(request == null ? null : request.name(),
                request == null ? null : request.description(),
                request == null ? null : request.config());
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    @DeleteMapping("/{name}")
    public ResponseEntity<Void> delete(@PathVariable String name) {
        profiles.delete(name);
        return ResponseEntity.noContent().build();
    }
}
