package dev.weft.workflow;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Approval-step policy. All fields beyond {@code description} and {@code timeoutSeconds}
 * are optional, so definitions written before authorization existed keep working:
 *
 * <ul>
 *   <li>{@code approverRoles} - if non-empty, a principal must hold at least one of these
 *       roles to approve or reject the step; empty means any authenticated approver.</li>
 *   <li>{@code requiredApprovals} - number of distinct principals that must approve before
 *       the step succeeds (default 1). A rejection by any eligible principal vetoes the
 *       step immediately.</li>
 *   <li>{@code separationOfDuties} - when true, the run's creator (the principal that
 *       submitted the run) cannot decide this step, and a run without a recorded creator
 *       cannot be decided.</li>
 * </ul>
 *
 * <p>Role names are compared case-insensitively and ignore a leading {@code ROLE_}.
 */
public record ApprovalConfig(
        String description,
        Integer timeoutSeconds,
        List<String> approverRoles,
        Integer requiredApprovals,
        Boolean separationOfDuties) {

    /**
     * Backwards-compatible constructor for a single-approver step with no role restriction.
     */
    public ApprovalConfig(String description, Integer timeoutSeconds) {
        this(description, timeoutSeconds, null, null, null);
    }

    public ApprovalConfig {
        if (approverRoles != null) {
            approverRoles = Collections.unmodifiableList(new ArrayList<>(approverRoles));
        }
    }

    public int timeoutOrDefault() {
        return timeoutSeconds == null ? 3600 : timeoutSeconds;
    }

    public List<String> approverRolesOrEmpty() {
        return approverRoles == null ? List.of() : approverRoles;
    }

    public int effectiveRequiredApprovals() {
        return requiredApprovals == null ? 1 : requiredApprovals;
    }

    public boolean separationOfDutiesEnabled() {
        return Boolean.TRUE.equals(separationOfDuties);
    }

    /**
     * Returns a copy with the given values applied for non-null arguments.
     */
    public ApprovalConfig with(List<String> roles, Integer approvals, Boolean separation) {
        return new ApprovalConfig(description, timeoutSeconds,
                roles != null ? roles : approverRoles,
                approvals != null ? approvals : requiredApprovals,
                separation != null ? separation : separationOfDuties);
    }
}
