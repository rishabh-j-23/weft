package dev.weft.tool;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Small, dependency-free JSON Schema validator for the subset weft emits and documents:
 * type, properties, required, additionalProperties, items, enum/const, numeric and string
 * bounds, min/max items/properties and the anyOf/oneOf/allOf combinators. It is deliberately
 * lenient about unknown keywords so user-supplied schemas remain forward compatible.
 */
public final class JsonSchemaValidator {

    private JsonSchemaValidator() {
    }

    public static void requireValid(Map<String, Object> schema, Object value, String label) {
        List<String> errors = errors(schema, value);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(label + " does not match JSON Schema: " + String.join("; ", errors));
        }
    }

    public static List<String> errors(Map<String, Object> schema, Object value) {
        List<String> errors = new ArrayList<>();
        validate(schema, value, "$", errors);
        return errors;
    }

    @SuppressWarnings("unchecked")
    private static void validate(Map<?, ?> schema, Object value, String path, List<String> errors) {
        if (schema == null || schema.isEmpty()) {
            return;
        }
        Object type = schema.get("type");
        if (type != null && !typeMatches(type, value)) {
            errors.add(path + " expected " + type + " but got " + describe(value));
            return;
        }
        if (schema.get("enum") instanceof List<?> allowed) {
            if (allowed.stream().noneMatch(candidate -> jsonEquals(candidate, value))) {
                errors.add(path + " must be one of " + allowed);
            }
        }
        if (schema.containsKey("const") && !jsonEquals(schema.get("const"), value)) {
            errors.add(path + " must equal " + schema.get("const"));
        }

        if (schema.get("allOf") instanceof List<?> allOf) {
            for (Object part : allOf) {
                if (part instanceof Map<?, ?> sub) {
                    validate(sub, value, path, errors);
                }
            }
        }
        if (schema.get("anyOf") instanceof List<?> anyOf) {
            boolean matched = false;
            for (Object part : anyOf) {
                if (part instanceof Map<?, ?> sub && subErrors(sub, value).isEmpty()) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                errors.add(path + " must match at least one anyOf schema");
            }
        }
        if (schema.get("oneOf") instanceof List<?> oneOf) {
            int matches = 0;
            for (Object part : oneOf) {
                if (part instanceof Map<?, ?> sub && subErrors(sub, value).isEmpty()) {
                    matches++;
                }
            }
            if (matches != 1) {
                errors.add(path + " must match exactly one oneOf schema");
            }
        }
        if (schema.get("not") instanceof Map<?, ?> not && subErrors(not, value).isEmpty()) {
            errors.add(path + " must not match the 'not' schema");
        }

        if (value instanceof Map<?, ?> map) {
            validateObject(schema, map, path, errors);
        } else if (value instanceof List<?> list) {
            validateArray(schema, list, path, errors);
        } else if (value instanceof String text) {
            validateString(schema, text, path, errors);
        } else if (value instanceof Number number) {
            validateNumber(schema, number, path, errors);
        }
    }

    private static List<String> subErrors(Map<?, ?> schema, Object value) {
        List<String> errors = new ArrayList<>();
        validate(schema, value, "$", errors);
        return errors;
    }

    private static void validateObject(Map<?, ?> schema, Map<?, ?> value, String path, List<String> errors) {
        if (schema.get("required") instanceof List<?> required) {
            for (Object key : required) {
                if (key != null && !value.containsKey(key)) {
                    errors.add(path + " missing required property '" + key + "'");
                }
            }
        }
        if (schema.get("minProperties") instanceof Number min && value.size() < min.intValue()) {
            errors.add(path + " must have at least " + min.intValue() + " properties");
        }
        if (schema.get("maxProperties") instanceof Number max && value.size() > max.intValue()) {
            errors.add(path + " must have at most " + max.intValue() + " properties");
        }
        Map<?, ?> properties = schema.get("properties") instanceof Map<?, ?> map ? map : Map.of();
        for (Map.Entry<?, ?> entry : value.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object propertySchema = properties.get(key);
            if (propertySchema instanceof Map<?, ?> sub) {
                validate(sub, entry.getValue(), path + "." + key, errors);
            } else if (schema.get("additionalProperties") instanceof Boolean allowed && !allowed) {
                errors.add(path + " has unknown property '" + key + "'");
            } else if (schema.get("additionalProperties") instanceof Map<?, ?> sub) {
                validate(sub, entry.getValue(), path + "." + key, errors);
            }
        }
    }

    private static void validateArray(Map<?, ?> schema, List<?> value, String path, List<String> errors) {
        if (schema.get("minItems") instanceof Number min && value.size() < min.intValue()) {
            errors.add(path + " must contain at least " + min.intValue() + " items");
        }
        if (schema.get("maxItems") instanceof Number max && value.size() > max.intValue()) {
            errors.add(path + " must contain at most " + max.intValue() + " items");
        }
        if (Boolean.TRUE.equals(schema.get("uniqueItems"))) {
            for (int i = 0; i < value.size(); i++) {
                for (int j = i + 1; j < value.size(); j++) {
                    if (jsonEquals(value.get(i), value.get(j))) {
                        errors.add(path + " must contain unique items");
                        break;
                    }
                }
            }
        }
        if (schema.get("items") instanceof Map<?, ?> items) {
            for (int i = 0; i < value.size(); i++) {
                validate(items, value.get(i), path + "[" + i + "]", errors);
            }
        }
    }

    private static void validateString(Map<?, ?> schema, String value, String path, List<String> errors) {
        if (schema.get("minLength") instanceof Number min && value.length() < min.intValue()) {
            errors.add(path + " must be at least " + min.intValue() + " characters");
        }
        if (schema.get("maxLength") instanceof Number max && value.length() > max.intValue()) {
            errors.add(path + " must be at most " + max.intValue() + " characters");
        }
        if (schema.get("pattern") instanceof String pattern && !pattern.isBlank()) {
            try {
                if (!Pattern.compile(pattern).matcher(value).find()) {
                    errors.add(path + " must match pattern " + pattern);
                }
            } catch (RuntimeException ignored) {
                // Invalid user pattern: do not turn it into a runtime failure.
            }
        }
    }

    private static void validateNumber(Map<?, ?> schema, Number value, String path, List<String> errors) {
        BigDecimal actual = new BigDecimal(value.toString());
        if (schema.get("minimum") instanceof Number min && actual.compareTo(new BigDecimal(min.toString())) < 0) {
            errors.add(path + " must be >= " + min);
        }
        if (schema.get("maximum") instanceof Number max && actual.compareTo(new BigDecimal(max.toString())) > 0) {
            errors.add(path + " must be <= " + max);
        }
        if (schema.get("exclusiveMinimum") instanceof Number min
                && actual.compareTo(new BigDecimal(min.toString())) <= 0) {
            errors.add(path + " must be > " + min);
        }
        if (schema.get("exclusiveMaximum") instanceof Number max
                && actual.compareTo(new BigDecimal(max.toString())) >= 0) {
            errors.add(path + " must be < " + max);
        }
    }

    private static boolean typeMatches(Object type, Object value) {
        if (type instanceof List<?> alternatives) {
            for (Object alternative : alternatives) {
                if (typeMatches(alternative, value)) {
                    return true;
                }
            }
            return false;
        }
        String name = String.valueOf(type);
        return switch (name) {
            case "object" -> value instanceof Map<?, ?>;
            case "array" -> value instanceof List<?>;
            case "string" -> value instanceof String;
            case "boolean" -> value instanceof Boolean;
            case "number" -> value instanceof Number;
            case "integer" -> isInteger(value);
            case "null" -> value == null;
            default -> true;
        };
    }

    private static boolean isInteger(Object value) {
        if (!(value instanceof Number number)) {
            return false;
        }
        if (number instanceof Byte || number instanceof Short || number instanceof Integer
                || number instanceof Long || number instanceof java.math.BigInteger) {
            return true;
        }
        try {
            BigDecimal decimal = new BigDecimal(number.toString());
            return decimal.stripTrailingZeros().scale() <= 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean jsonEquals(Object left, Object right) {
        if (left instanceof Number a && right instanceof Number b) {
            try {
                return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
            } catch (NumberFormatException e) {
                return Objects.equals(a, b);
            }
        }
        return Objects.equals(left, right);
    }

    private static String describe(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Map<?, ?>) {
            return "object";
        }
        if (value instanceof List<?>) {
            return "array";
        }
        return value.getClass().getSimpleName();
    }
}
