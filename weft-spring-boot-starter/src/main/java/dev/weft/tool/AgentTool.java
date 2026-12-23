package dev.weft.tool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a public Spring bean method as a weft tool handler, usable by a classic
 * {@code tool} step or by a durable {@code agent} step.
 *
 * <p>Supported signatures:
 * <ul>
 *   <li>{@code tool(StepContext context)} - context-only tool. Reads run input and
 *       upstream outputs through {@link StepContext} and takes no model-supplied
 *       arguments; this is the original signature and keeps working in tool steps.</li>
 *   <li>{@code tool(Args args)} or {@code tool(Args args, StepContext context)} - typed
 *       agent tool. {@code Args} is a record or POJO annotated with {@link ToolParam}
 *       where needed; the scanner exposes its generated JSON Schema to the model and
 *       validates/converts model arguments into {@code Args} before invocation.</li>
 * </ul>
 *
 * <p>The method may return any JSON-serialisable value (records, maps, lists, scalars;
 * {@code void} is stored as {@code {}}). When {@link #name()} is blank the method name
 * is used.
 *
 * <p>The starter discovers these methods at startup, registers each one in the
 * {@link ToolRegistry} (so workflow validation can reject unknown tool references),
 * and invokes them through the Spring proxy so {@code AgentToolAspect} can record
 * Micrometer metrics and logs around every call.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface AgentTool {

    /**
     * Tool name referenced by workflow definitions. Defaults to the Java method name.
     */
    String name() default "";

    /**
     * Human-readable description for documentation and logs.
     */
    String description() default "";
}
