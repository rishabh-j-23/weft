package dev.weft.tool;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory registry of code-backed tool handlers, keyed by tool name. Tool code is
 * never persisted in a workflow definition, so a workflow only references handlers
 * that exist in the running application (checked at registration time by
 * {@code WorkflowValidator}).
 */
public class ToolRegistry {

    private final Map<String, StepHandler> handlers = new ConcurrentHashMap<>();

    /**
     * Registers a handler. Duplicate names are rejected so a typo or two beans
     * claiming the same tool fails startup instead of silently shadowing each other.
     */
    public void register(String name, StepHandler handler) {
        String key = normalise(name);
        Objects.requireNonNull(handler, "handler");
        StepHandler existing = handlers.putIfAbsent(key, handler);
        if (existing != null) {
            throw new IllegalStateException("Tool '" + key + "' is already registered");
        }
    }

    public Optional<StepHandler> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(handlers.get(name.trim()));
    }

    public boolean contains(String name) {
        return find(name).isPresent();
    }

    public Set<String> names() {
        return Collections.unmodifiableSet(new TreeSet<>(handlers.keySet()));
    }

    public int size() {
        return handlers.size();
    }

    private static String normalise(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Tool name must not be blank");
        }
        return name.trim();
    }
}
