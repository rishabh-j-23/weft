package dev.weft.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.tool.AgentTool;
import dev.weft.tool.StepContext;
import dev.weft.tool.ToolDefinition;
import dev.weft.tool.ToolException;
import dev.weft.tool.ToolRegistry;
import dev.weft.tool.ToolSchemaGenerator;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ReflectionUtils;

/**
 * Finds every public, non-static, non-final method annotated with {@link AgentTool}
 * on application beans and registers it in the {@link ToolRegistry}.
 *
 * <p>Two method shapes are supported:
 *
 * <ul>
 *   <li><b>Context-only (classic tool steps and run-input tools):</b>
 *       {@code tool(StepContext context)}. The tool reads run input/outputs from the
 *       context and gets an empty argument schema.</li>
 *   <li><b>Typed agent tools:</b> {@code tool(Args args)} or
 *       {@code tool(Args args, StepContext context)}, where {@code Args} is a record or
 *       POJO. The scanner generates a JSON Schema (via {@code @ToolParam}) that is shown
 *       to the model, validates the model's arguments against it in the agent loop, and
 *       converts the JSON object into {@code Args} before invoking the method.</li>
 * </ul>
 *
 * <p>Runs in {@link #afterSingletonsInstantiated()}, i.e. after all singletons and
 * their AOP proxies exist. That has two consequences:
 * <ul>
 *   <li>the handler invokes the bean through its proxy, so {@code AgentToolAspect}
 *       intercepts the call, and</li>
 *   <li>tools are registered before {@code WorkflowRegistrar} (an ApplicationRunner)
 *       validates workflows, so a workflow referencing an unknown tool fails startup.</li>
 * </ul>
 */
public class AgentToolScanner implements SmartInitializingSingleton, BeanFactoryAware {

    private static final Logger log = LoggerFactory.getLogger(AgentToolScanner.class);
    private static final Map<String, Object> EMPTY_SCHEMA = Map.of(
            "type", "object", "properties", Map.of(), "additionalProperties", false);

    private final ToolRegistry registry;
    private final ObjectMapper mapper;
    private ConfigurableListableBeanFactory beanFactory;

    public AgentToolScanner(ToolRegistry registry) {
        this(registry, new ObjectMapper().findAndRegisterModules());
    }

    public AgentToolScanner(ToolRegistry registry, ObjectMapper mapper) {
        this.registry = registry;
        this.mapper = mapper == null ? new ObjectMapper().findAndRegisterModules() : mapper;
    }

    @Override
    public void setBeanFactory(BeanFactory beanFactory) {
        if (beanFactory instanceof ConfigurableListableBeanFactory listable) {
            this.beanFactory = listable;
        }
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (beanFactory == null) {
            return;
        }
        Set<String> toolNames = new HashSet<>();
        for (String beanName : beanFactory.getBeanDefinitionNames()) {
            BeanDefinition definition;
            try {
                definition = beanFactory.getBeanDefinition(beanName);
            } catch (RuntimeException e) {
                continue;
            }
            if (definition.isAbstract() || definition.isLazyInit()) {
                continue;
            }
            Object bean;
            try {
                bean = beanFactory.getBean(beanName);
            } catch (RuntimeException e) {
                // Scoped beans and FactoryBeans that cannot be resolved outside a request
                // are simply not tool candidates.
                continue;
            }
            if (bean == null) {
                continue;
            }
            Class<?> targetClass = AopUtils.getTargetClass(bean);
            for (Method method : toolMethods(targetClass)) {
                AgentTool annotation = AnnotatedElementUtils.findMergedAnnotation(method, AgentTool.class);
                String toolName = annotation.name().isBlank() ? method.getName() : annotation.name().trim();
                Shape shape = validate(method, toolName);
                registry.register(definition(bean, method, toolName, annotation.description(), shape));
                toolNames.add(toolName);
                log.info("Registered @AgentTool '{}' -> {}#{}{}", toolName, targetClass.getSimpleName(),
                        method.getName(), shape.typedArguments() == null ? "" : " (typed args: "
                                + shape.typedArguments().getSimpleName() + ")");
            }
        }
        if (!toolNames.isEmpty()) {
            log.info("Registered {} @AgentTool handler(s): {}", toolNames.size(), registry.names());
        }
    }

    /**
     * Declared methods on the target class and its superclasses, subclass first, without
     * duplicates for overridden methods. Works on the target class rather than the proxy
     * class because CGLIB overrides do not carry the annotation.
     */
    private static List<Method> toolMethods(Class<?> targetClass) {
        List<Method> found = new ArrayList<>();
        for (Class<?> current = targetClass; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                if (AnnotatedElementUtils.findMergedAnnotation(method, AgentTool.class) == null) {
                    continue;
                }
                if (!overridesExisting(found, method)) {
                    found.add(method);
                }
            }
        }
        return found;
    }

    private static boolean overridesExisting(List<Method> found, Method candidate) {
        for (Method existing : found) {
            if (existing.getName().equals(candidate.getName())
                    && Arrays.equals(existing.getParameterTypes(), candidate.getParameterTypes())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Describes a valid {@code @AgentTool} method shape: either context-only, or a typed
     * argument object with an optional trailing {@link StepContext}.
     */
    private record Shape(Class<?> typedArguments, boolean contextParameter) {
    }

    private static Shape validate(Method method, String toolName) {
        int modifiers = method.getModifiers();
        if (!Modifier.isPublic(modifiers) || Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)) {
            throw new IllegalStateException("@AgentTool '" + toolName + "' method " + method
                    + " must be public, non-static and non-final so Spring AOP can proxy it");
        }
        Class<?>[] parameters = method.getParameterTypes();
        if (parameters.length == 1 && parameters[0] == StepContext.class) {
            return new Shape(null, true);
        }
        if (parameters.length == 1 && isTypedArgumentObject(parameters[0])) {
            return new Shape(parameters[0], false);
        }
        if (parameters.length == 2 && isTypedArgumentObject(parameters[0])
                && parameters[1] == StepContext.class) {
            return new Shape(parameters[0], true);
        }
        throw new IllegalStateException("@AgentTool '" + toolName + "' method " + method
                + " must accept exactly one parameter of type " + StepContext.class.getName()
                + ", one typed argument object (record/POJO), or (typed argument object, "
                + StepContext.class.getName() + ")");
    }

    /**
     * A typed argument object is a concrete record or POJO, not a scalar, collection,
     * map, enum, optional or JDK type.
     */
    private static boolean isTypedArgumentObject(Class<?> type) {
        if (type == null || type == StepContext.class || type == Object.class) {
            return false;
        }
        if (type.isPrimitive() || type.isEnum() || type.isArray() || type.isInterface()) {
            return false;
        }
        if (Modifier.isAbstract(type.getModifiers())) {
            return false;
        }
        if (type == String.class || type == Boolean.class || type == Character.class
                || Number.class.isAssignableFrom(type)
                || Collection.class.isAssignableFrom(type)
                || Map.class.isAssignableFrom(type)
                || type == Optional.class) {
            return false;
        }
        return !type.getName().startsWith("java.") && !type.getName().startsWith("javax.");
    }

    private ToolDefinition definition(Object bean, Method targetMethod, String toolName, String description,
                                      Shape shape) {
        Method invocable = AopUtils.selectInvocableMethod(targetMethod, bean.getClass());
        ReflectionUtils.makeAccessible(invocable);
        if (shape.typedArguments() == null) {
            return new ToolDefinition(toolName, description, EMPTY_SCHEMA, false,
                    (context, arguments) -> invoke(bean, invocable, toolName, context));
        }
        Class<?> argsType = shape.typedArguments();
        boolean withContext = shape.contextParameter();
        Map<String, Object> schema = ToolSchemaGenerator.generate(argsType);
        return new ToolDefinition(toolName, description, schema, true, (context, arguments) -> {
            Object typed;
            try {
                typed = mapper.convertValue(arguments == null ? Map.of() : arguments, argsType);
            } catch (IllegalArgumentException e) {
                throw new ToolException("Invalid arguments for tool '" + toolName + "': " + rootMessage(e),
                        false, e);
            }
            return withContext
                    ? invoke(bean, invocable, toolName, typed, context)
                    : invoke(bean, invocable, toolName, typed);
        });
    }

    private static Object invoke(Object bean, Method invocable, String toolName, Object... args) throws Exception {
        try {
            return invocable.invoke(bean, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getTargetException();
            if (cause instanceof Error error) {
                throw error;
            }
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw new IllegalStateException("Tool '" + toolName + "' failed", cause);
        }
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
