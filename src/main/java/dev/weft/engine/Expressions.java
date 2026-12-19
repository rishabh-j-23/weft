package dev.weft.engine;

import dev.weft.common.JsonCodec;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.context.expression.MapAccessor;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionException;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.stereotype.Component;

/**
 * Safe expression and template evaluation for workflow conditions and payloads.
 *
 * <p>SimpleEvaluationContext (not the full SpEL context) is deliberate: workflows can
 * read values and call operators, but cannot invoke arbitrary Java methods, types, or
 * constructors. That keeps user-supplied workflow definitions from becoming RCE.
 */
@Component
public class Expressions {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{(.*?)}}", Pattern.DOTALL);

    private final ExpressionParser parser = new SpelExpressionParser();
    private final SimpleEvaluationContext context =
            SimpleEvaluationContext.forPropertyAccessors(new MapAccessor()).build();
    private final JsonCodec json;

    public Expressions(JsonCodec json) {
        this.json = json;
    }

    public Object evaluate(String expression, Map<String, Object> root) {
        Expression parsed = parser.parseExpression(expression);
        return parsed.getValue(context, root);
    }

    public boolean condition(String expression, Map<String, Object> root) {
        Object value = evaluate(expression, root);
        if (value instanceof Boolean booleanValue) {
            return booleanValue;
        }
        throw new IllegalArgumentException("Condition did not evaluate to a boolean: " + expression);
    }

    public String render(String template, Map<String, Object> root) {
        if (template == null) {
            return null;
        }
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            Object value = evaluate(matcher.group(1).trim(), root);
            matcher.appendReplacement(out, Matcher.quoteReplacement(asText(value)));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    public void validateExpression(String expression, String location) {
        try {
            parser.parseExpression(expression);
        } catch (ExpressionException e) {
            throw new IllegalArgumentException("Invalid expression in " + location + ": " + e.getMessage());
        }
    }

    public void validateTemplate(String template, String location) {
        if (template == null || template.indexOf("{{") < 0) {
            return;
        }
        Matcher matcher = PLACEHOLDER.matcher(template);
        int lastEnd = 0;
        while (matcher.find()) {
            validateExpression(matcher.group(1).trim(), location);
            lastEnd = matcher.end();
        }
        if (template.indexOf("{{", lastEnd) >= 0) {
            throw new IllegalArgumentException("Unclosed '{{' placeholder in " + location);
        }
    }

    public List<String> placeholders(String template) {
        List<String> found = new ArrayList<>();
        if (template == null) {
            return found;
        }
        Matcher matcher = PLACEHOLDER.matcher(template);
        while (matcher.find()) {
            found.add(matcher.group(1).trim());
        }
        return found;
    }

    private String asText(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Map<?, ?> || value instanceof Collection<?> || value.getClass().isArray()) {
            return json.write(value);
        }
        return String.valueOf(value);
    }
}
