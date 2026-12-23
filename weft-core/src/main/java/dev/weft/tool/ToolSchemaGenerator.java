package dev.weft.tool;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Builds a JSON Schema from a typed Java argument object (record or POJO) using
 * reflection. {@link ToolParam} adds descriptions, optionality and simple bounds.
 */
public final class ToolSchemaGenerator {

    private ToolSchemaGenerator() {
    }

    public static Map<String, Object> generate(Class<?> type) {
        Map<String, Object> schema = objectSchema(type, 0);
        if (schema == null) {
            schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("properties", Map.of());
            schema.put("additionalProperties", false);
        }
        return schema;
    }

    private static Map<String, Object> objectSchema(Class<?> type, int depth) {
        if (depth > 4 || type == null || type == Object.class) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("type", "object");
            fallback.put("additionalProperties", true);
            return fallback;
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();

        if (type.isRecord()) {
            for (RecordComponent component : type.getRecordComponents()) {
                ToolParam param = component.getAnnotation(ToolParam.class);
                Class<?> raw = component.getType();
                Map<String, Object> property = typeSchema(component.getGenericType(), depth + 1);
                decorate(property, param, raw);
                if (param == null || param.required()) {
                    if (raw != Optional.class) {
                        required.add(component.getName());
                    }
                }
                properties.put(component.getName(), property);
            }
        } else {
            for (Field field : type.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                if (Modifier.isStatic(modifiers) || Modifier.isTransient(modifiers) || field.isSynthetic()) {
                    continue;
                }
                ToolParam param = field.getAnnotation(ToolParam.class);
                Map<String, Object> property = typeSchema(field.getGenericType(), depth + 1);
                decorate(property, param, field.getType());
                if (param == null || param.required()) {
                    if (field.getType() != Optional.class) {
                        required.add(field.getName());
                    }
                }
                properties.put(field.getName(), property);
            }
        }
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        schema.put("additionalProperties", false);
        return schema;
    }

    private static void decorate(Map<String, Object> property, ToolParam param, Class<?> raw) {
        if (param == null) {
            return;
        }
        if (!param.description().isBlank()) {
            property.put("description", param.description());
        }
        String type = String.valueOf(property.get("type"));
        if ("string".equals(type)) {
            if (param.minLength() >= 0) {
                property.put("minLength", param.minLength());
            }
            if (param.maxLength() >= 0) {
                property.put("maxLength", param.maxLength());
            }
            if (!param.pattern().isBlank()) {
                property.put("pattern", param.pattern());
            }
        }
        if (("integer".equals(type) || "number".equals(type))) {
            if (!Double.isNaN(param.minimum())) {
                property.put("minimum", param.minimum());
            }
            if (!Double.isNaN(param.maximum())) {
                property.put("maximum", param.maximum());
            }
        }
    }

    private static Map<String, Object> typeSchema(Type type, int depth) {
        if (type instanceof WildcardType wildcard) {
            Type[] upper = wildcard.getUpperBounds();
            return typeSchema(upper.length == 0 ? Object.class : upper[0], depth);
        }
        if (type instanceof GenericArrayType array) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "array");
            schema.put("items", typeSchema(array.getGenericComponentType(), depth + 1));
            return schema;
        }
        if (type instanceof ParameterizedType parameterized) {
            Class<?> raw = rawClass(parameterized.getRawType());
            if (raw == Optional.class) {
                return typeSchema(parameterized.getActualTypeArguments()[0], depth + 1);
            }
            if (raw != null && Collection.class.isAssignableFrom(raw)) {
                Map<String, Object> schema = new LinkedHashMap<>();
                schema.put("type", "array");
                Type element = parameterized.getActualTypeArguments().length == 0
                        ? Object.class : parameterized.getActualTypeArguments()[0];
                schema.put("items", typeSchema(element, depth + 1));
                return schema;
            }
            if (raw != null && Map.class.isAssignableFrom(raw)) {
                Map<String, Object> schema = new LinkedHashMap<>();
                schema.put("type", "object");
                schema.put("additionalProperties", true);
                return schema;
            }
            if (raw != null) {
                return classSchema(raw, depth + 1);
            }
        }
        if (type instanceof Class<?> clazz) {
            return classSchema(clazz, depth + 1);
        }
        return new LinkedHashMap<>(Map.of("type", "object"));
    }

    private static Map<String, Object> classSchema(Class<?> clazz, int depth) {
        Map<String, Object> schema = new LinkedHashMap<>();
        if (clazz == String.class || clazz == char.class || clazz == Character.class
                || clazz == java.util.UUID.class || clazz.isEnum() || Temporal.class.isAssignableFrom(clazz)
                || clazz == java.time.Duration.class) {
            schema.put("type", "string");
            if (clazz.isEnum()) {
                Object[] constants = clazz.getEnumConstants();
                List<String> names = new ArrayList<>();
                if (constants != null) {
                    for (Object constant : constants) {
                        names.add(String.valueOf(constant));
                    }
                }
                schema.put("enum", names);
            }
            return schema;
        }
        if (clazz == int.class || clazz == Integer.class || clazz == long.class || clazz == Long.class
                || clazz == short.class || clazz == Short.class || clazz == byte.class || clazz == Byte.class
                || clazz == BigInteger.class) {
            schema.put("type", "integer");
            return schema;
        }
        if (clazz == double.class || clazz == Double.class || clazz == float.class || clazz == Float.class
                || clazz == BigDecimal.class || clazz == Number.class) {
            schema.put("type", "number");
            return schema;
        }
        if (clazz == boolean.class || clazz == Boolean.class) {
            schema.put("type", "boolean");
            return schema;
        }
        if (Collection.class.isAssignableFrom(clazz) || Set.class.isAssignableFrom(clazz)) {
            schema.put("type", "array");
            schema.put("items", new LinkedHashMap<>(Map.of("type", "object")));
            return schema;
        }
        if (Map.class.isAssignableFrom(clazz)) {
            schema.put("type", "object");
            schema.put("additionalProperties", true);
            return schema;
        }
        if (clazz.isArray()) {
            schema.put("type", "array");
            schema.put("items", classSchema(clazz.getComponentType(), depth + 1));
            return schema;
        }
        if (clazz.getName().startsWith("java.")) {
            schema.put("type", "string");
            return schema;
        }
        return objectSchema(clazz, depth);
    }

    private static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz;
        }
        if (type instanceof ParameterizedType parameterized) {
            return rawClass(parameterized.getRawType());
        }
        return null;
    }
}
