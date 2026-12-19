package com.keremgok.hermessim.guard;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Stands between Telecom and its power service: while box mode is on it drops the wake call, so the screen stays off
 * at the end of a call. Every other call, and every wake call it cannot judge, reaches the service unchanged.
 *
 * <p>It runs on Telecom's threads inside system_server, where an error of its own would end the whole system, so
 * nothing of its own ever escapes: a failed box mode read lets the wake call through.
 */
public final class WakeFilter implements InvocationHandler {
    /** The box mode property's value while box mode is applied; anything else lets wake calls through. */
    static final String BOX_ON = "1";

    private final Object service;
    private final Supplier<String> boxMode;
    private final Consumer<String> log;

    private WakeFilter(Object service, Supplier<String> boxMode, Consumer<String> log) {
        this.service = service;
        this.boxMode = boxMode;
        this.log = log;
    }

    /**
     * Wraps {@code service} in a proxy of {@code iface}; a service that is wrapped already comes back as it is.
     *
     * @param boxMode reads the box mode property
     * @param log takes one line per wake call
     */
    static Object wrap(Class<?> iface, Object service, Supplier<String> boxMode, Consumer<String> log) {
        if (isWrapped(service)) {
            return service;
        }
        return Proxy.newProxyInstance(
                WakeFilter.class.getClassLoader(), new Class<?>[] {iface}, new WakeFilter(service, boxMode, log));
    }

    /** Whether {@code o} is a proxy this filter answers for. */
    static boolean isWrapped(Object o) {
        return o != null && Proxy.isProxyClass(o.getClass()) && Proxy.getInvocationHandler(o) instanceof WakeFilter;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if ("wakeUp".equals(method.getName()) && boxModeOn()) {
            log.accept("box mode: Telecom wakeUp dropped");
            return null;
        }
        try {
            return method.invoke(service, args);
        } catch (InvocationTargetException e) {
            // The service's own error, as the caller would have seen it without the filter
            Throwable cause = e.getCause();
            throw cause != null ? cause : e;
        }
    }

    /** Box mode is on; false when the property cannot be read, so the call goes through as it would without us. */
    private boolean boxModeOn() {
        String value;
        try {
            value = boxMode.get();
        } catch (Throwable e) {
            log.accept("box mode: Telecom wakeUp passed (box mode unreadable: " + e + ")");
            return false;
        }
        boolean on = BOX_ON.equals(value);
        if (!on) {
            log.accept("box mode: Telecom wakeUp passed (box mode off)");
        }
        return on;
    }
}
