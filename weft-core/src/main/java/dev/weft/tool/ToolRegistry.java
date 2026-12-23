package dev.weft.tool;

import java.util.Collections;
import java.util.LinkedHashMap;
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
 *
 * <p>Agent steps need a little more metadata than classic tool steps: a description
 * and a JSON Schema for the arguments. Context-only {@link StepHandler}s stay fully
 * supported through {@link #register(String, StepHandler)}; typed {@code @AgentTool}
 * methods are registered as full {@link ToolDefinition}s.
 */
public class ToolRegistry {

    private static final Map<String, Object> EMPTY_SCHEMA = Map.of(
            "type", "object", "properties", Map.of(), "additionalProperties", false);

    private final Map<String, ToolDefinition> definitions = new ConcurrentHashMap<>();

    /**
     * Registers a context-only handler. Duplicate names are rejected so a typo or two
     * beans claiming the same tool fails startup instead of silently shadowing each other.
     */
    public void register(String name, StepHandler handler) {
        String key = normalise(name);
        Objects.requireNonNull(handler, "handler");
        register(new ToolDefinition(key, "", EMPTY_SCHEMA, false, (context, arguments) -> handler.execute(context)));
    }

    public void register(ToolDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        String key = normalise(definition.name());
        ToolDefinition normalised = key.equals(definition.name()) ? definition : new ToolDefinition(
                key, definition.description(), definition.inputSchema(), definition.typedArguments(), definition.invoker());
        ToolDefinition existing = definitions.putIfAbsent(key, normalised);
        if (existing != null) {
            throw new IllegalStateException("Tool '" + key + "' is already registered");
        }
    }

    public Optional<ToolDefinition> findDefinition(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(definitions.get(name.trim()));
    }

    /**
     * Context-only view kept for classic tool steps and existing callers.
     */
    public Optional<StepHandler> find(String name) {
        return findDefinition(name).map(ToolDefinition::asContextHandler);
    }

    public boolean contains(String name) {
        return findDefinition(name).isPresent();
    }

    public Set<String> names() {
        return Collections.unmodifiableSet(new TreeSet<>(definitions.keySet()));
    }

    public Map<String, ToolDefinition> definitions() {
        Map<String, ToolDefinition> copy = new LinkedHashMap<>();
        new TreeSet<>(definitions.keySet()).forEach(name -> copy.put(name, definitions.get(name)));
        return Collections.unmodifiableMap(copy);
    }

    public int size() {
        return definitions.size();
    }

    private static String normalise(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Tool name must not be blank");
        }
        return name.trim();
    }
}
