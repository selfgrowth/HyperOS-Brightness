package com.dafen.hyperosbrightness;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.SparseArray;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Locale;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Restores Android's native per-window brightness scoping on HyperOS 4.
 *
 * A brightness override is allowed only while its tag belongs to the current
 * foreground activity. When an app without an override becomes foreground, the
 * stale override from the previous video window is cleared.
 */
public final class BrightnessHook implements IXposedHookLoadPackage {
    private static final String LOG_PREFIX = "HyperOSBrightnessHook: ";
    private static final String DISPLAY_SERVICE =
            "com.android.server.display.DisplayManagerService$LocalService";
    private static final String DISPLAY_CONTROLLER =
            "com.android.server.display.DisplayPowerController";
    private static final String BRIGHTNESS_CONTROLLER =
            "com.android.server.display.brightness.DisplayBrightnessController";
    private static final String ACTIVITY_SUPERVISOR =
            "com.android.server.wm.ActivityTaskSupervisor";
    private static final String OVERRIDE_METHOD =
            "setScreenBrightnessOverrideFromWindowManager";
    private static final String UPDATE_TOP_METHOD =
            "updateTopResumedActivityIfNeeded";
    private static final Object STATE_LOCK = new Object();
    private static final ThreadLocal<Boolean> INTERNAL_CALL =
            ThreadLocal.withInitial(() -> false);
    private static volatile Handler mainHandler;
    private static volatile String topPackage;
    private static volatile boolean brightnessRequestSeenForTop;
    private static volatile BrightnessState lastStableBrightness;
    private static BrightnessState appSessionBaseline;
    private static volatile boolean suppressStaleOverrides;
    private static volatile long restorePendingSince;
    private static volatile boolean appOverrideSuspended;
    private static volatile float lastAppOverrideBrightness = Float.NaN;
    private static volatile String activeOverrideOwner;
    private static volatile long recentOverrideOwnerUntil;
    private static volatile Object brightnessSynchronizerInstance;
    private static long focusGeneration;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam loadPackageParam) {
        String packageName = loadPackageParam.packageName;
        String processName = loadPackageParam.processName;
        boolean isSystemServer = "system_server".equals(processName)
                || "android".equals(processName)
                || "system".equals(processName)
                || "system".equals(packageName)
                || ("android".equals(packageName) && processName == null);
        if (!isSystemServer) {
            return;
        }

        log("loaded in system_server; package=" + packageName
                + ", process=" + processName
                + ", sdk=" + android.os.Build.VERSION.SDK_INT);
        hookOverrideMethod(DISPLAY_SERVICE, loadPackageParam.classLoader);
        hookOverrideMethod(DISPLAY_CONTROLLER, loadPackageParam.classLoader);
        hookOverrideMethod(BRIGHTNESS_CONTROLLER, loadPackageParam.classLoader);
        hookTopActivityUpdates(loadPackageParam.classLoader);
        hookBrightnessSettingWrites(loadPackageParam.classLoader);
        hookBrightnessSynchronizer(loadPackageParam.classLoader);
        hookBrightnessInfoPresentation(loadPackageParam.classLoader);
    }

    private static void hookOverrideMethod(String className, ClassLoader classLoader) {
        try {
            Class<?> target = Class.forName(className, false, classLoader);
            int count = 0;
            for (java.lang.reflect.Method method : target.getDeclaredMethods()) {
                if (!OVERRIDE_METHOD.equals(method.getName())) {
                    continue;
                }
                count++;
                String signature = method.toGenericString();
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (!INTERNAL_CALL.get()) {
                                enforceNativeWindowScope(param.args);
                            }
                        } catch (Throwable failure) {
                            log("probe failure: " + failure);
                        }
                    }
                });
                log("hooked " + signature);
            }
            if (count == 0) {
                log("method not found in " + className);
            }
        } catch (Throwable failure) {
            log("cannot hook " + className + ": " + failure);
        }
    }

    private static void hookTopActivityUpdates(ClassLoader classLoader) {
        try {
            Class<?> target = Class.forName(ACTIVITY_SUPERVISOR, false, classLoader);
            int count = 0;
            for (Method method : target.getDeclaredMethods()) {
                if (!UPDATE_TOP_METHOD.equals(method.getName())) {
                    continue;
                }
                count++;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            String packageName = findPackageName(param.getResult());
                            if (packageName == null) {
                                packageName = findPackageName(readStaticField(
                                        "com.android.server.wm.ActivityTaskManagerService",
                                        classLoader,
                                        "mLastResumedActivity"));
                            }
                            onForegroundChanged(packageName);
                        } catch (Throwable failure) {
                            log("top-activity hook failure: " + failure);
                        }
                    }
                });
                log("hooked top activity: " + method.toGenericString());
            }
            if (count == 0) {
                log("method not found in " + ACTIVITY_SUPERVISOR);
            }
        } catch (Throwable failure) {
            log("cannot hook top activity: " + failure);
        }
    }

    private static void hookBrightnessSettingWrites(ClassLoader classLoader) {
        try {
            Class<?> target = Class.forName(
                    "android.provider.Settings$System",
                    false,
                    classLoader);
            int count = 0;
            for (Method method : target.getDeclaredMethods()) {
                String methodName = method.getName();
                if (!"putInt".equals(methodName) && !"putIntForUser".equals(methodName)) {
                    continue;
                }
                count++;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args.length < 2
                                    || !Settings.System.SCREEN_BRIGHTNESS.equals(param.args[1])) {
                                return;
                            }
                            StringBuilder stack = new StringBuilder();
                            StackTraceElement[] frames = new Throwable().getStackTrace();
                            int limit = Math.min(frames.length, 18);
                            for (int index = 0; index < limit; index++) {
                                stack.append("\n  at ").append(frames[index]);
                            }
                            log("screen_brightness write: method="
                                    + method.toGenericString()
                                    + ", value=" + param.args[2]
                                    + ", foreground=" + topPackage
                                    + ", stack=" + stack);
                        } catch (Throwable failure) {
                            log("setting-write probe failure: " + failure);
                        }
                    }
                });
            }
            log("hooked Settings.System brightness writers: " + count);
        } catch (Throwable failure) {
            log("cannot hook Settings.System writes: " + failure);
        }
    }

    private static void hookBrightnessSynchronizer(ClassLoader classLoader) {
        try {
            Class<?> updateClass = Class.forName(
                    "com.android.internal.display.BrightnessSynchronizer$BrightnessUpdate",
                    false,
                    classLoader);
            Method updateMethod = updateClass.getDeclaredMethod("update");
            XposedBridge.hookMethod(updateMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object brightnessUpdate = param.thisObject;
                        int sourceType = XposedHelpers.getIntField(
                                brightnessUpdate,
                                "mSourceType");
                        float brightness = XposedHelpers.getFloatField(
                                brightnessUpdate,
                                "mBrightness");
                        Object synchronizer = readField(brightnessUpdate, "this$0");
                        if (synchronizer != null) {
                            brightnessSynchronizerInstance = synchronizer;
                        }
                        if (sourceType == 2) {
                            blockWindowToSystemBrightnessSync(brightnessUpdate, brightness);
                        } else if (sourceType == 1) {
                            handleControlCenterBrightnessChange((int) brightness);
                        }
                    } catch (Throwable failure) {
                        log("brightness-synchronizer hook failure: " + failure);
                    }
                }
            });
            log("hooked BrightnessSynchronizer.BrightnessUpdate.update");
        } catch (Throwable failure) {
            log("cannot hook BrightnessSynchronizer: " + failure);
        }
    }

    private static void hookBrightnessInfoPresentation(ClassLoader classLoader) {
        try {
            Class<?> target = Class.forName(
                    "com.android.server.display.DisplayManagerService$BinderService",
                    false,
                    classLoader);
            int count = 0;
            for (Method method : target.getDeclaredMethods()) {
                if (!"getBrightnessInfo".equals(method.getName())
                        || method.getParameterTypes().length != 1
                        || method.getParameterTypes()[0] != int.class) {
                    continue;
                }
                count++;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            replacePresentedBrightnessInfo(param);
                        } catch (Throwable failure) {
                            log("brightness-info presentation failure: " + failure);
                        }
                    }
                });
            }
            log("hooked brightness-info presentation: " + count);
        } catch (Throwable failure) {
            log("cannot hook brightness-info presentation: " + failure);
        }
    }

    private static void replacePresentedBrightnessInfo(
            XC_MethodHook.MethodHookParam param) throws Exception {
        Object info = param.getResult();
        if (info == null) {
            return;
        }
        BrightnessState baseline;
        synchronized (STATE_LOCK) {
            if (activeOverrideOwner == null && appSessionBaseline == null) {
                return;
            }
            baseline = appSessionBaseline;
        }
        if (baseline == null) {
            return;
        }

        Context context = getSystemContext();
        if (context == null) {
            return;
        }
        Class<?> infoClass = info.getClass();
        Field brightnessField = infoClass.getField("brightness");
        Field adjustedField = infoClass.getField("adjustedBrightness");
        Field minimumField = infoClass.getField("brightnessMinimum");
        Field maximumField = infoClass.getField("brightnessMaximum");
        Field highModeField = infoClass.getField("highBrightnessMode");
        Field transitionField = infoClass.getField("highBrightnessTransitionPoint");
        Field maxReasonField = infoClass.getField("brightnessMaxReason");

        float displayBrightness = baseline.displayBrightness;
        if (!isValidDisplayBrightness(displayBrightness)) {
            Class<?> synchronizerClass = Class.forName(
                    "com.android.internal.display.BrightnessSynchronizer");
            try {
                displayBrightness = (Float) synchronizerClass
                        .getMethod("brightnessIntSettingToFloat", Context.class, int.class)
                        .invoke(null, context, baseline.brightness);
            } catch (Throwable ignored) {
                displayBrightness = (Float) synchronizerClass
                        .getMethod("brightnessIntToFloat", int.class)
                        .invoke(null, baseline.brightness);
            }
        }

        java.lang.reflect.Constructor<?> constructor = infoClass.getDeclaredConstructor(
                float.class,
                float.class,
                float.class,
                float.class,
                int.class,
                float.class,
                int.class,
                boolean.class);
        constructor.setAccessible(true);
        Object replacement = constructor.newInstance(
                displayBrightness,
                displayBrightness,
                minimumField.getFloat(info),
                maximumField.getFloat(info),
                highModeField.getInt(info),
                transitionField.getFloat(info),
                maxReasonField.getInt(info),
                false);
        param.setResult(replacement);
        log("presented system slider value: int=" + baseline.brightness
                + ", float=" + displayBrightness
                + ", actualOverride=" + brightnessField.getFloat(info)
                + ", adjusted=" + adjustedField.getFloat(info));
    }

    private static void blockWindowToSystemBrightnessSync(
            Object brightnessUpdate,
            float brightness) {
        boolean appSessionActive;
        synchronized (STATE_LOCK) {
            appSessionActive = activeOverrideOwner != null
                    || (SystemClock.uptimeMillis() < recentOverrideOwnerUntil);
        }
        if (!appSessionActive || Float.isNaN(brightness)) {
            return;
        }

        try {
            Method asIntMethod = brightnessUpdate.getClass()
                    .getDeclaredMethod("getBrightnessAsInt");
            asIntMethod.setAccessible(true);
            int targetIntBrightness = (Integer) asIntMethod.invoke(brightnessUpdate);
            Object synchronizer = readField(brightnessUpdate, "this$0");
            if (synchronizer == null) {
                log("cannot block float->int sync: synchronizer unavailable");
                return;
            }

            // Make BrightnessUpdate believe the integer setting already matches.
            // It therefore updates only the float display value and leaves the
            // control-center slider at its previous system value.
            setField(synchronizer, "mLatestIntBrightness", targetIntBrightness);
        } catch (Throwable failure) {
            log("cannot block float->int sync: " + failure);
        }
    }

    private static void handleControlCenterBrightnessChange(int brightness) {
        boolean appSessionActive;
        synchronized (STATE_LOCK) {
            appSessionActive = appSessionBaseline != null;
        }
        BrightnessState state = readSystemBrightnessState();
        if (!appSessionActive
                || state == null
                || state.mode != 0
                || brightness < 0) {
            return;
        }

        boolean newlySuspended = !appOverrideSuspended;
        synchronized (STATE_LOCK) {
            appSessionBaseline = new BrightnessState(brightness, state.mode, Float.NaN);
            appOverrideSuspended = true;
        }
        if (newlySuspended) {
            clearDisplayBrightnessOverrides("manual control-center brightness");
            log("control center took over: brightness=" + brightness);
        }
        scheduleAppBaselineDisplayCapture(brightness);
    }

    private static void onForegroundChanged(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return;
        }

        captureStableDisplayBrightnessIfIdle();

        long generation;
        synchronized (STATE_LOCK) {
            if (packageName.equals(topPackage)) {
                return;
            }
            topPackage = packageName;
            brightnessRequestSeenForTop = false;
            suppressStaleOverrides = false;
            appOverrideSuspended = false;
            lastAppOverrideBrightness = Float.NaN;
            activeOverrideOwner = null;
            restorePendingSince = SystemClock.uptimeMillis();
            generation = ++focusGeneration;
            log("foreground changed: " + packageName);
        }

        // If the new foreground window submits its own override, preserve it.
        // Otherwise HyperOS may keep the previous window's override, so clear it.
        Handler handler = getMainHandler();
        if (handler == null) {
            log("foreground handler unavailable for " + packageName);
            return;
        }
        handler.postDelayed(() -> {
            synchronized (STATE_LOCK) {
                if (generation != focusGeneration
                        || brightnessRequestSeenForTop
                        || !packageName.equals(topPackage)) {
                    return;
                }
            }
            restoreAppSessionBaseline("foreground without override: " + packageName);
            suppressStaleOverrides = true;
            clearDisplayBrightnessOverrides(packageName);
        }, 150);
    }

    private static Handler getMainHandler() {
        Handler cached = mainHandler;
        if (cached != null) {
            return cached;
        }
        Looper looper = Looper.getMainLooper();
        if (looper == null) {
            looper = Looper.myLooper();
        }
        if (looper == null) {
            return null;
        }
        cached = new Handler(looper);
        mainHandler = cached;
        return cached;
    }

    private static void enforceNativeWindowScope(Object[] args) {
        if (args == null || args.length == 0 || !(args[0] instanceof SparseArray<?> requests)) {
            return;
        }

        BrightnessState currentSystemBrightness = readSystemBrightnessState();
        if (requests.size() == 0) {
            if (currentSystemBrightness != null) {
                lastStableBrightness = currentSystemBrightness;
            }
            return;
        }

        String foregroundPackage = topPackage;
        if (foregroundPackage == null || foregroundPackage.isEmpty()) {
            log("scope check skipped: no foreground package yet");
            return;
        }

        boolean sawMatchingOverride = false;
        float matchingBrightness = Float.NaN;
        String matchingOwner = null;
        for (int index = 0; index < requests.size(); index++) {
            Object request = requests.valueAt(index);
            if (request == null) {
                continue;
            }
            Object tagValue = readField(request, "tag");
            Object brightnessValue = readField(request, "brightness");
            if (!(brightnessValue instanceof Float brightness)
                    || brightness < 0
                    || Float.isNaN(brightness)) {
                continue;
            }

            String tag = tagValue == null ? "" : String.valueOf(tagValue);
            if (tagMatchesPackage(tag, foregroundPackage)) {
                sawMatchingOverride = true;
                matchingBrightness = brightness;
                matchingOwner = packageFromTag(tag, foregroundPackage);
            }
        }

        if (sawMatchingOverride) {
            boolean suppressMatchingOverride;
            synchronized (STATE_LOCK) {
                brightnessRequestSeenForTop = true;
                suppressStaleOverrides = false;
                suppressMatchingOverride = appOverrideSuspended
                        && brightnessMatches(lastAppOverrideBrightness, matchingBrightness);
                if (!suppressMatchingOverride) {
                    appOverrideSuspended = false;
                    lastAppOverrideBrightness = matchingBrightness;
                }
                if (matchingOwner != null) {
                    activeOverrideOwner = matchingOwner;
                    recentOverrideOwnerUntil = SystemClock.uptimeMillis() + 1000;
                }
                if (appSessionBaseline == null) {
                    appSessionBaseline = lastStableBrightness != null
                            ? lastStableBrightness
                            : currentSystemBrightness;
                    if (appSessionBaseline != null) {
                        log("captured app brightness baseline="
                                + appSessionBaseline.brightness
                                + ", mode=" + appSessionBaseline.mode);
                    }
                }
            }
            if (suppressMatchingOverride) {
                invalidateRequests(
                        requests,
                        foregroundPackage,
                        "app override suspended by control center");
            }
            return;
        }

        // Restore Settings first while the app override is still active. This
        // lets PowerManagerService apply the baseline underneath it, avoiding
        // a short bright flash from the previous manual brightness value.
        restoreAppSessionBaseline("stale override from " + foregroundPackage);
        if (!suppressStaleOverrides
                && SystemClock.uptimeMillis() - restorePendingSince < 250) {
            return;
        }
        suppressStaleOverrides = true;

        invalidateRequests(requests, foregroundPackage, "stale override");
    }

    private static void invalidateRequests(
            SparseArray<?> requests,
            String foregroundPackage,
            String reason) {
        for (int index = 0; index < requests.size(); index++) {
            Object request = requests.valueAt(index);
            if (request == null) {
                continue;
            }
            Object tagValue = readField(request, "tag");
            Object brightnessValue = readField(request, "brightness");
            if (!(brightnessValue instanceof Float brightness)
                    || brightness < 0
                    || Float.isNaN(brightness)) {
                continue;
            }
            String tag = tagValue == null ? "" : String.valueOf(tagValue);
            setField(request, "brightness", -1.0f);
            setField(request, "tag", null);
            log("cleared stale override: display=" + requests.keyAt(index)
                    + ", brightness=" + brightness
                    + ", tag=" + tag
                    + ", foreground=" + foregroundPackage
                    + ", reason=" + reason);
        }
    }

    private static boolean tagMatchesPackage(String tag, String packageName) {
        String normalizedTag = tag.toLowerCase(Locale.ROOT);
        String normalizedPackage = packageName.toLowerCase(Locale.ROOT);
        return normalizedTag.contains(normalizedPackage)
                || normalizedPackage.contains(normalizedTag);
    }

    private static boolean brightnessMatches(float first, float second) {
        return !Float.isNaN(first)
                && !Float.isNaN(second)
                && Math.abs(first - second) < 0.01f;
    }

    private static String packageFromTag(String tag, String fallback) {
        int separator = tag.indexOf('/');
        return separator > 0 ? tag.substring(0, separator) : fallback;
    }

    private static void clearDisplayBrightnessOverrides(String foregroundPackage) {
        try {
            Class<?> localServicesClass = Class.forName("com.android.server.LocalServices");
            Class<?> displayManagerInternalClass =
                    Class.forName("android.hardware.display.DisplayManagerInternal");
            Object service = localServicesClass
                    .getMethod("getService", Class.class)
                    .invoke(null, displayManagerInternalClass);
            if (service == null) {
                log("cannot clear override: DisplayManagerInternal unavailable");
                return;
            }

            Method setter = displayManagerInternalClass.getMethod(
                    OVERRIDE_METHOD,
                    SparseArray.class);
            INTERNAL_CALL.set(true);
            try {
                setter.invoke(service, new SparseArray<>());
                log("cleared inherited override for foreground=" + foregroundPackage);
                BrightnessState stable = lastStableBrightness;
                if (stable != null) {
                    applyBrightnessToDisplay(stable);
                }
            } finally {
                INTERNAL_CALL.set(false);
            }
        } catch (Throwable failure) {
            log("cannot clear inherited override: " + failure);
        }
    }

    private static void scheduleAppBaselineDisplayCapture(int settingBrightness) {
        Handler handler = getMainHandler();
        if (handler == null) {
            return;
        }
        handler.postDelayed(() -> {
            Context context = getSystemContext();
            float displayBrightness = readDisplayBrightness(context);
            if (!isValidDisplayBrightness(displayBrightness)) {
                return;
            }
            synchronized (STATE_LOCK) {
                if (appSessionBaseline == null
                        || appSessionBaseline.brightness != settingBrightness
                        || isValidDisplayBrightness(appSessionBaseline.displayBrightness)) {
                    return;
                }
                appSessionBaseline = new BrightnessState(
                        settingBrightness,
                        appSessionBaseline.mode,
                        displayBrightness);
                log("captured control-center display brightness=" + displayBrightness
                        + ", setting=" + settingBrightness);
            }
        }, 80);
    }

    private static void captureStableDisplayBrightnessIfIdle() {
        synchronized (STATE_LOCK) {
            if (appSessionBaseline != null || appOverrideSuspended) {
                return;
            }
        }
        BrightnessState current = readSystemBrightnessState();
        if (current == null || !isValidDisplayBrightness(current.displayBrightness)) {
            return;
        }
        lastStableBrightness = current;
        log("captured stable display brightness=" + current.displayBrightness
                + ", setting=" + current.brightness);
    }

    private static void restoreAppSessionBaseline(String reason) {
        BrightnessState baseline;
        synchronized (STATE_LOCK) {
            baseline = appSessionBaseline;
            appSessionBaseline = null;
            activeOverrideOwner = null;
            recentOverrideOwnerUntil = SystemClock.uptimeMillis() + 1000;
        }
        if (baseline == null) {
            return;
        }
        writeSystemBrightnessSetting(baseline, reason);
    }

    private static void writeSystemBrightnessSetting(
            BrightnessState baseline,
            String reason) {
        Context context = getSystemContext();
        if (context == null) {
            log("cannot restore brightness: no system context");
            return;
        }
        ContentResolver resolver = context.getContentResolver();
        boolean brightnessOk = Settings.System.putInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS,
                baseline.brightness);
        boolean modeOk = Settings.System.putInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                baseline.mode);
        log("restored system brightness: brightness=" + baseline.brightness
                + ", mode=" + baseline.mode
                + ", brightnessOk=" + brightnessOk
                + ", modeOk=" + modeOk
                + ", reason=" + reason);
        applyBrightnessToDisplay(baseline);
        lastStableBrightness = baseline;
    }

    private static void applyBrightnessToDisplay(BrightnessState baseline) {
        Context context = getSystemContext();
        if (context == null) {
            log("cannot apply display brightness: no system context");
            return;
        }
        try {
            float displayBrightness = baseline.displayBrightness;
            if (!isValidDisplayBrightness(displayBrightness)) {
                log("skipped display brightness restore: no captured float value"
                        + ", int=" + baseline.brightness);
                return;
            }
            Object displayManager = context.getSystemService(Context.DISPLAY_SERVICE);
            if (displayManager == null) {
                log("cannot apply display brightness: DisplayManager unavailable");
                return;
            }
            displayManager.getClass()
                    .getMethod("setBrightness", int.class, float.class)
                    .invoke(displayManager, 0, displayBrightness);

            Object synchronizer = brightnessSynchronizerInstance;
            if (synchronizer != null) {
                setField(synchronizer, "mLatestIntBrightness", baseline.brightness);
                setField(synchronizer, "mLatestFloatBrightness", displayBrightness);
            }
            log("applied display brightness: int=" + baseline.brightness
                    + ", float=" + displayBrightness);
        } catch (Throwable failure) {
            log("cannot apply display brightness: " + failure);
        }
    }

    private static float readDisplayBrightness(Context context) {
        if (context == null) {
            return Float.NaN;
        }
        try {
            Object displayManager = context.getSystemService(Context.DISPLAY_SERVICE);
            if (displayManager == null) {
                return Float.NaN;
            }
            return (Float) displayManager.getClass()
                    .getMethod("getBrightness", int.class)
                    .invoke(displayManager, 0);
        } catch (Throwable failure) {
            log("cannot read display brightness: " + failure);
            return Float.NaN;
        }
    }

    private static boolean isValidDisplayBrightness(float brightness) {
        return !Float.isNaN(brightness) && brightness >= 0;
    }

    private static Object readStaticField(
            String className,
            ClassLoader classLoader,
            String fieldName) {
        try {
            Class<?> target = Class.forName(className, false, classLoader);
            Field field = target.getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String findPackageName(Object activityRecord) {
        if (activityRecord == null) {
            return null;
        }
        Object direct = readField(activityRecord, "packageName");
        if (direct instanceof String value && !value.isEmpty()) {
            return value;
        }
        Object info = readField(activityRecord, "info");
        Object nested = info == null ? null : readField(info, "packageName");
        return nested instanceof String value && !value.isEmpty() ? value : null;
    }

    private static String describeArgs(Object[] args) {
        if (args == null || args.length == 0) {
            return "[]";
        }

        StringBuilder result = new StringBuilder();
        for (int index = 0; index < args.length; index++) {
            if (index > 0) {
                result.append(", ");
            }
            result.append('[').append(index).append("]=");
            result.append(describeValue(args[index]));
        }
        return result.toString();
    }

    private static String describeValue(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof SparseArray<?> requests) {
            StringBuilder result = new StringBuilder("SparseArray(size=")
                    .append(requests.size())
                    .append(')');
            for (int index = 0; index < requests.size(); index++) {
                result.append(" {display=").append(requests.keyAt(index));
                result.append(", request=")
                        .append(describeRequest(requests.valueAt(index)))
                        .append('}');
            }
            return result.toString();
        }
        if (value instanceof Object[] values) {
            return Arrays.toString(values);
        }
        return String.valueOf(value);
    }

    private static String describeRequest(Object request) {
        if (request == null) {
            return "null";
        }

        Object tag = readField(request, "tag");
        Object brightness = readField(request, "brightness");
        String tagText = tag == null ? "null" : String.valueOf(tag);
        String foregroundPackage = topPackage;
        return "{class=" + request.getClass().getName()
                + ", brightness=" + brightness
                + ", tag=" + tagText
                + ", foreground=" + foregroundPackage
                + ", tagMatchesForeground="
                + (foregroundPackage != null && tagMatchesPackage(tagText, foregroundPackage))
                + ", fields=" + Arrays.toString(request.getClass().getDeclaredFields())
                + '}';
    }

    private static Object readField(Object target, String fieldName) {
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void setField(Object target, String fieldName, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Throwable failure) {
            log("cannot set field " + fieldName + ": " + failure);
        }
    }

    private static String describeSystemBrightness() {
        BrightnessState state = readSystemBrightnessState();
        return state == null
                ? "unavailable"
                : "{screen_brightness=" + state.brightness
                + ", auto_mode=" + state.mode
                + '}';
    }

    private static BrightnessState readSystemBrightnessState() {
        Context context = getSystemContext();
        if (context == null) {
            return null;
        }
        try {
            ContentResolver resolver = context.getContentResolver();
            int brightness = Settings.System.getInt(
                    resolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    -1);
            int mode = Settings.System.getInt(
                    resolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    -1);
            if (brightness < 0 || mode < 0) {
                return null;
            }
            return new BrightnessState(
                    brightness,
                    mode,
                    readDisplayBrightness(context));
        } catch (Throwable failure) {
            log("cannot read system brightness: " + failure);
            return null;
        }
    }

    private static Context getSystemContext() {
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Object activityThread = activityThreadClass
                    .getMethod("currentActivityThread")
                    .invoke(null);
            if (activityThread == null) {
                return null;
            }
            Object systemContext = activityThread.getClass()
                    .getMethod("getSystemContext")
                    .invoke(activityThread);
            return systemContext instanceof Context ? (Context) systemContext : null;
        } catch (Throwable failure) {
            log("cannot get system context: " + failure);
            return null;
        }
    }

    private static void log(String message) {
        XposedBridge.log(LOG_PREFIX + message);
    }

    private static final class BrightnessState {
        final int brightness;
        final int mode;
        final float displayBrightness;

        BrightnessState(int brightness, int mode, float displayBrightness) {
            this.brightness = brightness;
            this.mode = mode;
            this.displayBrightness = displayBrightness;
        }
    }
}

