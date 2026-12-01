package ax.nd.universalauth.xposed;

import static ax.nd.universalauth.xposed.common.XposedConstants.EXTRA_BYPASS_KEYGUARD;
import static ax.nd.universalauth.xposed.common.XposedConstants.EXTRA_UNLOCK_MODE;
import static ax.nd.universalauth.xposed.common.XposedConstants.MODE_UNLOCK_FADING;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.SystemClock;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Objects;

import ax.nd.universalauth.xposed.common.XposedConstants;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import kotlin.Unit;

@SuppressLint("PrivateApi")
public class Module implements IXposedHookLoadPackage {
    private static final String STATUS_BAR_CLASS = "com.android.systemui.statusbar.phone.StatusBar";
    private static final String SYSTEM_UI_CLASS = "com.android.systemui.SystemUI";
    private static final String CORE_STARTABLE_CLASS = "com.android.systemui.CoreStartable";
    private static final String CENTRAL_SURFACES_CLASS = "com.android.systemui.statusbar.phone.CentralSurfaces";
    private static final String CENTRAL_SURFACES_IMPL_CLASS = "com.android.systemui.statusbar.phone.CentralSurfacesImpl";
    private static final String BIOMETRIC_UNLOCK_SOURCE_CLASS = "com.android.systemui.keyguard.shared.model.BiometricUnlockSource";
    private static final String KEYGUARD_UPDATE_MONITOR_CLASS = "com.android.keyguard.KeyguardUpdateMonitor";
    private static final String STATUS_BAR_STATE_CONTROLLER_CLASS = "com.android.systemui.plugins.statusbar.StatusBarStateController";
    private static final String STATUS_BAR_STATE_CONTROLLER_IMPL_CLASS = "com.android.systemui.statusbar.StatusBarStateControllerImpl";
    private static final String KEYGUARD_UPDATE_MONITOR_LAST_MODE = "ax.nd.universalauth.last-mode";

    private static final int SHADE_LOCKED = 2;
    private static final long INACTIVITY_PIN_TIMEOUT_MS = 4L * 60L * 60L * 1000L; // 4 hours (aligned with FaceAuthService)

    private Method isUserInLockdownMethod;
    private Object cachedKum;
    private Object cachedStatusBar;
    private Class<?> cachedStatusBarClass;

    private volatile long lastSuccessfulUnlockElapsedMs = 0L;
    private volatile boolean pinRequiredByInactivity = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (Objects.equals(lpparam.packageName, "com.android.systemui")) {
            Class<?> kumClazz = lpparam.classLoader.loadClass(KEYGUARD_UPDATE_MONITOR_CLASS);
            isUserInLockdownMethod = getIsUserInLockdownMethod(kumClazz);

            try {
                Class<?> statusBarClass = resolveStatusBarClass(lpparam.classLoader);
                hookStatusBar(lpparam, statusBarClass);
            } catch (Throwable th) {
                XposedBridge.log("UniversalAuth: failed to load status bar class");
                XposedBridge.log(th);
            }

            try {
                addHookEarlyUnlock(kumClazz, lpparam);
            } catch (Throwable th) {
                XposedBridge.log("UniversalAuth: Failed to hook early unlock:");
                XposedBridge.log(th);
            }

            try {
                TrustHook.INSTANCE.hookKum(kumClazz);
            } catch (Throwable th) {
                XposedBridge.log("UniversalAuth: Failed to hook trust hook:");
                XposedBridge.log(th);
            }
        }
    }

    private Class<?> resolveStatusBarClass(ClassLoader classLoader) throws ClassNotFoundException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                return classLoader.loadClass(CENTRAL_SURFACES_IMPL_CLASS);
            } catch (ClassNotFoundException ignored) {
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
            try {
                return classLoader.loadClass(CENTRAL_SURFACES_IMPL_CLASS);
            } catch (ClassNotFoundException ignored) {
                try {
                    return classLoader.loadClass(CENTRAL_SURFACES_CLASS);
                } catch (ClassNotFoundException ignored2) {
                }
            }
        }
        return classLoader.loadClass(STATUS_BAR_CLASS);
    }

    private Field findFieldInHierarchy(Class<?> clazz, String fieldName) throws NoSuchFieldException {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return asAccessible(current.getDeclaredField(fieldName));
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException("Field " + fieldName + " not found in " + clazz.getName());
    }

    private void hookStatusBar(XC_LoadPackage.LoadPackageParam lpparam, Class<?> statusBarClass) {
        XposedHelpers.findAndHookMethod(statusBarClass, "start", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                hookStatusBar(statusBarClass, lpparam.classLoader, param);
            }
        });
    }

    private Method getIsUserInLockdownMethod(Class<?> kumClazz) {
        try {
            return asAccessible(kumClazz.getDeclaredMethod("isUserInLockdown", int.class));
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private boolean isUserInLockdown(Object kum) throws InvocationTargetException, IllegalAccessException {
        return isUserInLockdownMethod != null && (boolean) isUserInLockdownMethod.invoke(kum, Util.INSTANCE.getCurrentUser());
    }

    private boolean isTimedOutRequirePin() {
        if (pinRequiredByInactivity) {
            return true;
        }
        if (lastSuccessfulUnlockElapsedMs > 0L) {
            long elapsedSinceUnlock = SystemClock.elapsedRealtime() - lastSuccessfulUnlockElapsedMs;
            if (elapsedSinceUnlock >= INACTIVITY_PIN_TIMEOUT_MS) {
                pinRequiredByInactivity = true;
                return true;
            }
        }
        return false;
    }

    private void recordSuccessfulUnlock() {
        lastSuccessfulUnlockElapsedMs = SystemClock.elapsedRealtime();
        pinRequiredByInactivity = false;
    }

    private void setLockscreenUnlocked(boolean unlocked) {
        if (cachedKum == null) return;
        try {
            int userId = Util.INSTANCE.getCurrentUser();

            try {
                Field trustField = findFieldInHierarchy(cachedKum.getClass(), "mUserHasTrust");
                android.util.SparseBooleanArray trustArray = (android.util.SparseBooleanArray) trustField.get(cachedKum);
                if (trustArray != null) {
                    trustArray.put(userId, unlocked);
                }
            } catch (Throwable ignored) {
            }

            boolean notified = false;
            try {
                Method onTrustChanged = asAccessible(cachedKum.getClass().getDeclaredMethod(
                        "onTrustChanged", boolean.class, boolean.class, int.class, int.class, java.util.List.class));
                onTrustChanged.invoke(cachedKum, unlocked, unlocked, userId, 0, null);
                notified = true;
            } catch (Throwable ignored) {
            }
            if (!notified) {
                try {
                    Method onTrustChangedLegacy = asAccessible(cachedKum.getClass().getDeclaredMethod(
                            "onTrustChanged", boolean.class, int.class, int.class, java.util.List.class));
                    onTrustChangedLegacy.invoke(cachedKum, unlocked, userId, 0, null);
                    notified = true;
                } catch (Throwable ignored) {
                }
            }
            if (!notified) {
                try {
                    Method sendUpdates = asAccessible(cachedKum.getClass().getDeclaredMethod("sendUpdates", int.class));
                    sendUpdates.invoke(cachedKum, userId);
                } catch (Throwable ignored) {
                }
            }

            if (cachedStatusBar != null && cachedStatusBarClass != null) {
                try {
                    Field kscField = findFieldInHierarchy(cachedStatusBarClass, "mKeyguardStateController");
                    Object ksc = kscField.get(cachedStatusBar);
                    if (ksc != null) {
                        try {
                            Method updateMethod = asAccessible(ksc.getClass().getDeclaredMethod("update", boolean.class));
                            updateMethod.invoke(ksc, true);
                        } catch (Throwable t2) {
                            Method notifyMethod = asAccessible(ksc.getClass().getDeclaredMethod(
                                    "notifyKeyguardState", boolean.class, boolean.class));
                            notifyMethod.invoke(ksc, true, false);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable th) {
            XposedBridge.log(th);
        }
    }

    private void addHookEarlyUnlock(Class<?> kumClazz, XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        Field mStatusBarStateControllerField = findFieldInHierarchy(kumClazz, "mStatusBarStateController");
        Field tempKeyguardIsVisibleField;
        try {
            tempKeyguardIsVisibleField = findFieldInHierarchy(kumClazz, "mKeyguardShowing");
        } catch (NoSuchFieldException ignored) {
            tempKeyguardIsVisibleField = findFieldInHierarchy(kumClazz, "mKeyguardIsVisible");
        }
        final Field mKeyguardIsVisibleField = tempKeyguardIsVisibleField;
        Field mDeviceInteractiveField = findFieldInHierarchy(kumClazz, "mDeviceInteractive");
        Field mGoingToSleepField = findFieldInHierarchy(kumClazz, "mGoingToSleep");
        Field mContextField = findFieldInHierarchy(kumClazz, "mContext");

        Class<?> sbscClazz;
        try {
            sbscClazz = lpparam.classLoader.loadClass(STATUS_BAR_STATE_CONTROLLER_IMPL_CLASS);
        } catch (ClassNotFoundException ignored) {
            sbscClazz = lpparam.classLoader.loadClass(STATUS_BAR_STATE_CONTROLLER_CLASS);
        }
        Method getStateMethod = asAccessible(sbscClazz.getDeclaredMethod("getState"));

        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                Object kum = param.thisObject;
                cachedKum = kum;
                if (isUserInLockdown(kum)) {
                    return;
                }

                Object sbsc = mStatusBarStateControllerField.get(kum);
                if (sbsc == null) return;
                boolean mKeyguardIsVisible = mKeyguardIsVisibleField.getBoolean(kum);
                boolean mDeviceInteractive = mDeviceInteractiveField.getBoolean(kum);
                boolean mGoingToSleep = mGoingToSleepField.getBoolean(kum);
                int sbscState = (int) getStateMethod.invoke(sbsc);

                final boolean statusBarShadeLocked = sbscState == SHADE_LOCKED;
                final boolean awakeKeyguard = mKeyguardIsVisible && mDeviceInteractive && !mGoingToSleep && !statusBarShadeLocked;

                Object prevAwakeKeyguard = XposedHelpers.setAdditionalInstanceField(kum, KEYGUARD_UPDATE_MONITOR_LAST_MODE, awakeKeyguard);

                if (!Objects.equals(prevAwakeKeyguard, awakeKeyguard)) {
                    Context mContext = (Context) mContextField.get(kum);
                    hookEarlyUnlock(mContext, awakeKeyguard);
                }
            }
        };

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
            try {
                XposedHelpers.findAndHookMethod(kumClazz, "updateFaceListeningState", int.class, hook);
            } catch (Throwable th) {
                XposedHelpers.findAndHookMethod(kumClazz, "updateFingerprintListeningState", int.class, hook);
            }
        } else {
            XposedHelpers.findAndHookMethod(kumClazz, "updateFaceListeningState", hook);
        }
    }

    private void hookEarlyUnlock(Context context, boolean newAwakeKeyguard) {
        if (context == null) return;
        if (newAwakeKeyguard) {
            if (isTimedOutRequirePin()) {
                setLockscreenUnlocked(false);
                return;
            }
            context.sendBroadcast(new Intent(XposedConstants.ACTION_EARLY_UNLOCK)
                    .putExtra(XposedConstants.EXTRA_EARLY_UNLOCK_MODE, true));
        } else {
            setLockscreenUnlocked(false);
            context.sendBroadcast(new Intent(XposedConstants.ACTION_EARLY_UNLOCK)
                    .putExtra(XposedConstants.EXTRA_EARLY_UNLOCK_MODE, false));
        }
    }

    private <T extends AccessibleObject> T asAccessible(T a) {
        a.setAccessible(true);
        return a;
    }

    @SuppressLint("PrivateApi")
    private void hookStatusBar(Class<?> statusBarClass, ClassLoader classLoader, XC_MethodHook.MethodHookParam param) throws Throwable {
        Object statusBar = param.thisObject;
        cachedStatusBar = statusBar;
        cachedStatusBarClass = statusBarClass;

        if (lastSuccessfulUnlockElapsedMs == 0L) {
            lastSuccessfulUnlockElapsedMs = SystemClock.elapsedRealtime();
        }

        Context context = (Context) findFieldInHierarchy(statusBarClass, "mContext").get(statusBar);
        Object kum = findFieldInHierarchy(statusBarClass, "mKeyguardUpdateMonitor").get(statusBar);
        cachedKum = kum;

        UnlockMethod method = hookStatusBarBiometricUnlock(classLoader, statusBar, statusBarClass);

        BroadcastReceiver userPresentReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                String act = intent.getAction();
                if (Intent.ACTION_USER_PRESENT.equals(act)) {
                    recordSuccessfulUnlock();
                    if (cachedKum != null) {
                        XposedHelpers.setAdditionalInstanceField(cachedKum, KEYGUARD_UPDATE_MONITOR_LAST_MODE, false);
                    }
                } else if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                    if (cachedKum != null) {
                        XposedHelpers.setAdditionalInstanceField(cachedKum, KEYGUARD_UPDATE_MONITOR_LAST_MODE, false);
                    }
                }
            }
        };
        IntentFilter userFilter = new IntentFilter();
        userFilter.addAction(Intent.ACTION_USER_PRESENT);
        userFilter.addAction(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(userPresentReceiver, userFilter, Context.RECEIVER_EXPORTED);
        } else {
            context.registerReceiver(userPresentReceiver, userFilter);
        }

        UnlockReceiver.INSTANCE.setup(context, statusBar, intent -> {
            try {
                if (isUserInLockdown(kum) || isTimedOutRequirePin()) {
                    setLockscreenUnlocked(false);
                    return Unit.INSTANCE;
                }
                recordSuccessfulUnlock();
                setLockscreenUnlocked(true);
                method.unlock(intent);
            } catch (Throwable throwable) {
                throw new RuntimeException(throwable);
            }
            return Unit.INSTANCE;
        });
    }

    public interface UnlockMethod {
        void unlock(Intent t) throws Throwable;
    }

    private Object getBiometricUnlockControllerFromStatusBar(Object statusBar, Class<?> statusBarClass) throws NoSuchFieldException, IllegalAccessException {
        return findFieldInHierarchy(statusBarClass, "mBiometricUnlockController").get(statusBar);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object resolveFaceUnlockSource(Class<?> biometricUnlockSourceClass) {
        try {
            if (biometricUnlockSourceClass.isEnum()) {
                return Enum.valueOf((Class<Enum>) biometricUnlockSourceClass, "FACE_SENSOR");
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private UnlockMethod hookStatusBarBiometricUnlock(ClassLoader classLoader, Object statusBar, Class<?> statusBarClass) throws Throwable {
        Object biometricUnlockController = getBiometricUnlockControllerFromStatusBar(statusBar, statusBarClass);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            try {
                Class<?> biometricUnlockSourceClass = classLoader.loadClass(BIOMETRIC_UNLOCK_SOURCE_CLASS);
                Method startWakeAndUnlock = asAccessible(
                        biometricUnlockController.getClass().getDeclaredMethod("startWakeAndUnlock", int.class, biometricUnlockSourceClass)
                );
                Object faceSource = resolveFaceUnlockSource(biometricUnlockSourceClass);

                return intent -> {
                    if (intent.getBooleanExtra(EXTRA_BYPASS_KEYGUARD, true)) {
                        int unlockMode = intent.getIntExtra(EXTRA_UNLOCK_MODE, MODE_UNLOCK_FADING);
                        startWakeAndUnlock.invoke(biometricUnlockController, unlockMode, faceSource);
                    }
                };
            } catch (Throwable ignored) {
                // Fall through to legacy 1-arg startWakeAndUnlock(int) if ROM differs
            }
        }
        Method startWakeAndUnlock = asAccessible(biometricUnlockController.getClass().getDeclaredMethod("startWakeAndUnlock", int.class));

        return intent -> {
            if (intent.getBooleanExtra(EXTRA_BYPASS_KEYGUARD, true)) {
                int unlockMode = intent.getIntExtra(EXTRA_UNLOCK_MODE, MODE_UNLOCK_FADING);
                startWakeAndUnlock.invoke(biometricUnlockController, unlockMode);
            }
        };
    }
}
