package com.keremgok.hermessim.guard;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * Entry point that the Zygisk library calls in system_server. It finds Telecom's application and puts a
 * {@link WakeFilter} between that application's power manager and the power service. Telecom turns the screen on at
 * the end of a call through this power manager (TelecomWakeLock.wakeUpScreen on MediaTek phones), so the filter sees
 * those calls and drops them while box mode is on.
 *
 * <p>Android classes are reached by reflection only: this code builds without the Android SDK. Nothing may escape
 * from it, because an uncaught error ends system_server and so restarts the whole phone.
 */
public final class WakeGuard {
    private static final String TAG = "HermesSimHost";
    private static final String TELECOM = "com.android.server.telecom";
    /** Box mode: hermessimd writes 1 when the app applies box mode and 0 when the app restores the phone. */
    private static final String BOX_PROP = "sys.hermessim.box";
    /** 1 once Telecom's power manager is wrapped; hermessimd logs it when box mode is applied. */
    private static final String GUARD_PROP = "sys.hermessim.guard";
    private static final long TICK_MS = 2000;
    /** Telecom starts within the first minute after boot; 300 looks 2 s apart stop after 10 minutes. */
    private static final int TICKS = 300;

    private WakeGuard() {}

    /** Starts the guard on a thread of its own and returns at once. Called once, on system_server's main thread. */
    public static void start() {
        Thread t = new Thread(WakeGuard::run, "hermessim-wake-guard");
        t.setDaemon(true);
        t.start();
    }

    private static void run() {
        try {
            log("box mode: call-end wake guard loaded, waiting for Telecom");
            for (int i = 0; i < TICKS; i++) {
                Object app = telecomApp();
                if (app != null) {
                    guard(app);
                    return;
                }
                Thread.sleep(TICK_MS);
            }
            log("box mode: call-end wake guard off: Telecom did not start in 10 minutes");
        } catch (Throwable e) {
            log("box mode: call-end wake guard off: " + e);
        }
    }

    /** Telecom's application in this process, or null while Telecom has not started yet. */
    private static Object telecomApp() throws ReflectiveOperationException {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
        if (thread == null) {
            return null;
        }
        Field all = activityThread.getDeclaredField("mAllApplications");
        all.setAccessible(true);
        // A copy, because the main thread adds to the list while this thread reads it.
        List<Object> apps = new ArrayList<>((List<?>) all.get(thread));
        for (Object app : apps) {
            if (app != null && TELECOM.equals(app.getClass().getMethod("getPackageName").invoke(app))) {
                return app;
            }
        }
        return null;
    }

    /** Wraps the power service of Telecom's power manager, then reads the field back to confirm the change. */
    private static void guard(Object app) throws ReflectiveOperationException {
        Object pm = app.getClass().getMethod("getSystemService", String.class).invoke(app, "power");
        Field field = pm == null ? null : serviceField(pm.getClass());
        if (field == null) {
            log("box mode: call-end wake guard off: Telecom's power manager has no power service field");
            return;
        }
        field.setAccessible(true);
        Object service = field.get(pm);
        if (service == null) {
            log("box mode: call-end wake guard off: Telecom's power manager has no power service");
            return;
        }
        Object wrapped = WakeFilter.wrap(field.getType(), service, WakeGuard::boxMode, WakeGuard::log);
        field.set(pm, wrapped);
        if (field.get(pm) != wrapped) {
            log("box mode: call-end wake guard off: Telecom's power manager kept its power service");
            return;
        }
        log("box mode: call-end wake guard on (Telecom's power manager wrapped)");
        markOn();
    }

    /** The power manager's field for the power service, found by its type, because the name can differ. */
    private static Field serviceField(Class<?> c) throws ClassNotFoundException {
        Class<?> powerService = Class.forName("android.os.IPowerManager");
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (f.getType() == powerService) {
                    return f;
                }
            }
        }
        return null;
    }

    /** Tells hermessimd that the guard is on. A failure leaves the guard working and only the daemon's line wrong. */
    private static void markOn() {
        try {
            properties().getMethod("set", String.class, String.class).invoke(null, GUARD_PROP, "1");
        } catch (ReflectiveOperationException | RuntimeException e) {
            log("box mode: call-end wake guard on, but " + GUARD_PROP + " was not set: " + e);
        }
    }

    /** The box mode property; WakeFilter lets the wake call through when this throws. */
    private static String boxMode() {
        try {
            return (String) properties().getMethod("get", String.class).invoke(null, BOX_PROP);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Class<?> properties() throws ClassNotFoundException {
        return Class.forName("android.os.SystemProperties");
    }

    /** One line in the host log (the daemon's logcat capture keeps this tag). Never throws. */
    private static void log(String line) {
        try {
            Class.forName("android.util.Log").getMethod("i", String.class, String.class).invoke(null, TAG, line);
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println(TAG + ": " + line + " (" + e + ")");
        }
    }
}
