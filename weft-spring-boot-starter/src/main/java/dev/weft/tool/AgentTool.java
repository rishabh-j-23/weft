package dev.weft.tool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a public Spring bean method as a weft tool step handler.
 *
 * <p>The method must accept exactly one parameter of type {@link StepContext} and may
 * return any JSON-serialisable value (records, maps, lists, scalars; {@code void} is
 * stored as {@code {}}). When {@link #name()} is blank the method name is used.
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
