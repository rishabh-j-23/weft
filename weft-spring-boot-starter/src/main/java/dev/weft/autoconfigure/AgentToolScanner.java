package dev.weft.autoconfigure;

import dev.weft.tool.AgentTool;
import dev.weft.tool.StepContext;
import dev.weft.tool.StepHandler;
import dev.weft.tool.ToolRegistry;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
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
 * on application beans and registers a {@link StepHandler} for it in the
 * {@link ToolRegistry}.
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

    private final ToolRegistry registry;
    private ConfigurableListableBeanFactory beanFactory;

    public AgentToolScanner(ToolRegistry registry) {
        this.registry = registry;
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
                validate(bean, method, toolName);
                registry.register(toolName, handler(bean, method, toolName));
                toolNames.add(toolName);
                log.info("Registered @AgentTool '{}' -> {}#{}", toolName, targetClass.getSimpleName(), method.getName());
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

    private static void validate(Object bean, Method method, String toolName) {
        int modifiers = method.getModifiers();
        if (!Modifier.isPublic(modifiers) || Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)) {
            throw new IllegalStateException("@AgentTool '" + toolName + "' method " + method
                    + " must be public, non-static and non-final so Spring AOP can proxy it");
        }
        if (method.getParameterCount() != 1 || !StepContext.class.equals(method.getParameterTypes()[0])) {
            throw new IllegalStateException("@AgentTool '" + toolName + "' method " + method
                    + " must accept exactly one parameter of type " + StepContext.class.getName());
        }
    }

    private static StepHandler handler(Object bean, Method targetMethod, String toolName) {
        Method invocable = AopUtils.selectInvocableMethod(targetMethod, bean.getClass());
        ReflectionUtils.makeAccessible(invocable);
        return context -> {
            try {
                return invocable.invoke(bean, context);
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
        };
    }
}
