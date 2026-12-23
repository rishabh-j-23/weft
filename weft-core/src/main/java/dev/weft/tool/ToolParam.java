package dev.weft.tool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Optional metadata for fields/record components of a typed {@code @AgentTool}
 * argument object. The scanner turns this into JSON Schema shown to the model.
 */
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ToolParam {

    String description() default "";

    boolean required() default true;

    int minLength() default -1;

    int maxLength() default -1;

    double minimum() default Double.NaN;

    double maximum() default Double.NaN;

    String pattern() default "";
}
