package dev.denver.lockscreenrecorder;

import android.app.KeyguardManager;
import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * LSPosed module (libxposed API 102) that lets Samsung SmartCapture
 * (com.samsung.android.app.smartcapture) work on the lock screen: screen recording
 * from the Quick Settings tile without a PIN prompt, and a recording that survives
 * the transition to AOD.
 *
 * Strategy: inside the SmartCapture process only, pretend the keyguard is inactive
 * and that no Knox/MDM policy forbids screen capture. Native behaviour is kept when
 * the device is really unlocked, so the stock popups and flows stay untouched.
 */
public class LockScreenRecorderModule extends XposedModule {

    private static final String TAG = "LockscreenRecorder";
    private static final String SMARTCAPTURE_PKG = "com.samsung.android.app.smartcapture";
    private static final int FLAG_SHOW_WHEN_LOCKED = 0x00000080;
    private static final int TYPE_KEYGUARD_DIALOG = 2009;

    private static final XposedInterface.Hooker RETURN_FALSE = chain -> Boolean.FALSE;
    private static final XposedInterface.Hooker RETURN_TRUE = chain -> Boolean.TRUE;

    /** When set on the calling thread, keyguard hooks return the real framework value. */
    private static final ThreadLocal<Boolean> REAL_QUERY = new ThreadLocal<>();

    /** Last real keyguard state observed, used when no context is available. */
    private static volatile boolean sRealLocked;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        log(Log.INFO, TAG, "Loaded in process=" + param.getProcessName()
                + " | framework=" + getFrameworkName() + " " + getFrameworkVersion()
                + " (api=" + getApiVersion() + ")");
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!SMARTCAPTURE_PKG.equals(param.getPackageName())) {
            return;
        }
        ClassLoader cl = param.getClassLoader();
        log(Log.INFO, TAG, "Hooking SmartCapture (pkg=" + param.getPackageName() + ")");

        hookKeyguardManager(cl);
        hookTileService(cl);

        // SmartCapture utils: Knox/MDM policy queries + keyguard helpers.
        hookClass(cl, "com.samsung.android.app.smartcapture.baseutil.device.DeviceUtils", RETURN_FALSE,
                "isRestrictedByMdm", "isKeyguardEnabled", "isKeyguardLocked");
        hookClass(cl, "com.samsung.android.app.smartcapture.screenrecorder.util.ScreenRecorderUtils", RETURN_TRUE,
                "isSettingsChangesAllowed");

        hookRecordingStopReasons(cl);
        hookDialogShowWhenLocked(cl);

        // The pre-flight screenshot check must not fail on the lock screen (SECURE_LAYER_POLICY).
        hookClass(cl, "com.samsung.android.app.smartcapture.baseutil.image.ImageUtils", RETURN_FALSE,
                "isEmpty");

        log(Log.INFO, TAG, "Hooks installed for " + param.getPackageName());
    }

    /**
     * Framework keyguard: reports "inactive" to SmartCapture, but remembers the real
     * state and lets the module read it back through REAL_QUERY.
     */
    private void hookKeyguardManager(ClassLoader cl) {
        try {
            Class<?> keyguardManager = Class.forName("android.app.KeyguardManager", false, cl);
            int count = 0;
            for (Method m : keyguardManager.getDeclaredMethods()) {
                if (m.getReturnType() != boolean.class) {
                    continue;
                }
                boolean tracksRealState = "isKeyguardLocked".equals(m.getName());
                if (!tracksRealState && !"isDeviceLocked".equals(m.getName())) {
                    continue;
                }
                try {
                    m.setAccessible(true);
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object real = chain.proceed();
                                if (tracksRealState) {
                                    sRealLocked = Boolean.TRUE.equals(real);
                                    if (Boolean.TRUE.equals(REAL_QUERY.get())) {
                                        return real;
                                    }
                                }
                                return Boolean.FALSE;
                            });
                    count++;
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "Cannot hook KeyguardManager#" + m.getName() + ": " + t);
                }
            }
            log(Log.INFO, TAG, "OK: KeyguardManager keyguard/device-locked hooks (" + count + " method(s))");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook KeyguardManager", t);
        }
    }

    /** The QS tile must not ask for the PIN on the lock screen. */
    private void hookTileService(ClassLoader cl) {
        try {
            Class<?> tileService = Class.forName("android.service.quicksettings.TileService", false, cl);
            hookBoolean(tileService, "isLocked", RETURN_FALSE);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook TileService", t);
        }
    }

    /** Reads the genuine keyguard state, bypassing this module's own faking. */
    private boolean isReallyLocked() {
        try {
            Context app = currentApplication();
            if (app != null) {
                KeyguardManager km = (KeyguardManager) app.getSystemService(Context.KEYGUARD_SERVICE);
                if (km != null) {
                    REAL_QUERY.set(Boolean.TRUE);
                    try {
                        return km.isKeyguardLocked();
                    } finally {
                        REAL_QUERY.remove();
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Real keyguard query failed: " + t);
        }
        return sRealLocked;
    }

    private static Context currentApplication() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method current = activityThread.getMethod("currentApplication");
            return (Context) current.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** True while a screen recording is actually running in this controller. */
    private static boolean isRecording(Object controller) {
        try {
            java.lang.reflect.Field field = controller.getClass().getDeclaredField("mIsRecording");
            field.setAccessible(true);
            return Boolean.TRUE.equals(field.get(controller));
        } catch (Throwable ignored) {
        }
        try {
            Method status = controller.getClass().getDeclaredMethod("getRecorderStatus");
            status.setAccessible(true);
            Object value = status.invoke(controller);
            return value instanceof Integer && (Integer) value == 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void hookClass(ClassLoader cl, String className, XposedInterface.Hooker hooker, String... methodNames) {
        try {
            Class<?> clazz = Class.forName(className, false, cl);
            for (String name : methodNames) {
                hookBoolean(clazz, name, hooker);
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook " + className + ": " + t);
        }
    }

    /** Hooks every boolean overload of a method with the given hooker. */
    private void hookBoolean(Class<?> clazz, String methodName, XposedInterface.Hooker hooker) {
        int count = 0;
        for (Method m : clazz.getDeclaredMethods()) {
            if (!m.getName().equals(methodName) || m.getReturnType() != boolean.class) {
                continue;
            }
            try {
                m.setAccessible(true);
                hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(hooker);
                count++;
            } catch (Throwable t) {
                log(Log.WARN, TAG, "Cannot hook " + clazz.getName() + "#" + methodName + ": " + t);
            }
        }
        if (count > 0) {
            log(Log.INFO, TAG, "OK: " + clazz.getName() + "#" + methodName + " hooked (" + count + " overload(s))");
        } else {
            log(Log.WARN, TAG, "No boolean method " + clazz.getName() + "#" + methodName + " found");
        }
    }

    /**
     * Dialog.show(): app-overlay dialogs are drawn below the keyguard shade, so while the
     * device is locked the window is promoted to TYPE_KEYGUARD_DIALOG (the type the system
     * actually shows above the keyguard). Unlocked dialogs keep their native type.
     */
    private void hookDialogShowWhenLocked(ClassLoader cl) {
        try {
            Class<?> dialogClass = Class.forName("android.app.Dialog", false, cl);
            int count = 0;
            for (Method m : dialogClass.getDeclaredMethods()) {
                if (!m.getName().equals("show") || m.getParameterCount() != 0) {
                    continue;
                }
                try {
                    m.setAccessible(true);
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept((XposedInterface.Hooker) chain -> {
                                try {
                                    Object window = chain.getThisObject().getClass()
                                            .getMethod("getWindow").invoke(chain.getThisObject());
                                    if (window != null) {
                                        window.getClass().getMethod("addFlags", int.class)
                                                .invoke(window, FLAG_SHOW_WHEN_LOCKED);
                                        if (isReallyLocked()) {
                                            window.getClass().getMethod("setType", int.class)
                                                    .invoke(window, TYPE_KEYGUARD_DIALOG);
                                            log(Log.INFO, TAG,
                                                    "Locked: dialog promoted to TYPE_KEYGUARD_DIALOG");
                                        }
                                    }
                                } catch (Throwable t) {
                                    log(Log.WARN, TAG, "Cannot lift dialog over the keyguard: " + t);
                                }
                                return chain.proceed();
                            });
                    count++;
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "Cannot hook Dialog.show: " + t);
                }
            }
            log(Log.INFO, TAG, "OK: android.app.Dialog#show -> +FLAG_SHOW_WHEN_LOCKED (" + count + " overload(s))");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook Dialog", t);
        }
    }

    /**
     * stopRecordingAccordingToAction(...): on the lock screen the recording must survive
     * the transition to AOD (SCREEN_OFF) and the keyguard showing (DEVICE_LOCKED).
     */
    private void hookRecordingStopReasons(ClassLoader cl) {
        try {
            Class<?> ctrl = Class.forName(
                    "com.samsung.android.app.smartcapture.screenrecorder.ScreenRecorderController", false, cl);
            int count = 0;
            for (Method m : ctrl.getDeclaredMethods()) {
                if (!m.getName().equals("stopRecordingAccordingToAction") || m.getParameterCount() != 1) {
                    continue;
                }
                try {
                    m.setAccessible(true);
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept((XposedInterface.Hooker) chain -> {
                                Object reason = chain.getArg(0);
                                if (!(reason instanceof Enum)) {
                                    return chain.proceed();
                                }
                                String name = ((Enum<?>) reason).name();
                                boolean ignore = "DEVICE_LOCKED".equals(name)
                                        || ("SCREEN_OFF".equals(name) && isReallyLocked()
                                                && isRecording(chain.getThisObject()));
                                if (!ignore) {
                                    return chain.proceed();
                                }
                                log(Log.INFO, TAG, "Ignoring stop(" + name + ") on the lock screen");
                                return null;
                            });
                    count++;
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "Cannot hook stopRecordingAccordingToAction: " + t);
                }
            }
            if (count > 0) {
                log(Log.INFO, TAG, "OK: stopRecordingAccordingToAction -> lock screen stops ignored");
            } else {
                log(Log.WARN, TAG, "stopRecordingAccordingToAction not found");
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook stopRecordingAccordingToAction", t);
        }
    }
}
