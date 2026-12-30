package io.github.h1ddenadm1n.hideicon.xposed;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.LauncherActivityInfo;
import android.net.Uri;
import android.os.Build;
import android.os.UserHandle;
import android.util.Log;

import androidx.annotation.NonNull;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import io.github.h1ddenadm1n.hideicon.common.Prefs;
import io.github.libxposed.api.XposedModule;

/**
 * Module entry loaded into the launcher process by LSPosed (libxposed API 102).
 * <p>
 * Hides selected packages by filtering the client side {@code android.content.pm.LauncherApps}
 * APIs used by both Flyme Launcher (Android 10) and Oplus Launcher (Android 16):
 * <ul>
 *     <li>{@code getActivityList(String, UserHandle)} – app drawer / all apps list</li>
 *     <li>{@code isPackageEnabled(String, UserHandle)} – workspace validation</li>
 *     <li>{@code isActivityEnabled(ComponentName, UserHandle)} – workspace validation</li>
 * </ul>
 * When the hidden set changes through remote preferences, the launcher process kills itself
 * so that the system restarts it with the new configuration immediately.
 */
public class HookEntry extends XposedModule {

    private static final String TAG = "HideIcon";

    private final AtomicReference<Set<String>> hidden =
            new AtomicReference<>(Collections.<String>emptySet());

    private SharedPreferences prefs;
    private volatile boolean secretCodeReceiverRegistered;

    private static final String MODULE_PACKAGE = "io.github.h1ddenadm1n.hideicon";
    private static final String CONFIG_ACTIVITY = "io.github.h1ddenadm1n.hideicon.ConfigActivity";
    private static final String ACTION_SECRET_CODE = "android.provider.Telephony.SECRET_CODE";
    private static final String ACTION_TELEPHONY_SECRET_CODE = "android.telephony.action.SECRET_CODE";

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
                    if (key == null || Prefs.KEY_HIDDEN.equals(key)) {
                        reloadHidden(sharedPreferences);
                        log(Log.INFO, TAG, "hidden set updated: " + hidden.get().size()
                                + " package(s), restarting launcher process");
                        Thread t = new Thread(() -> {
                            try {
                                Thread.sleep(600);
                            } catch (InterruptedException ignored) {
                            }
                            Log.i(TAG, "killing launcher process to apply new configuration");
                            android.os.Process.killProcess(android.os.Process.myPid());
                        }, "hideicon-restart");
                        t.start();
                    }
                }
            };

    @Override
    public void onModuleLoaded(@NonNull ModuleLoadedParam param) {
        log(Log.INFO, TAG, "onModuleLoaded: process=" + param.getProcessName()
                + ", framework=" + getFrameworkName() + " " + getFrameworkVersion()
                + ", api=" + getApiVersion());
    }

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        try {
            prefs = getRemotePreferences(Prefs.GROUP);
            reloadHidden(prefs);
            prefs.registerOnSharedPreferenceChangeListener(prefListener);

            Class<?> launcherApps = Class.forName("android.content.pm.LauncherApps");
            Method getActivityList = launcherApps.getDeclaredMethod(
                    "getActivityList", String.class, UserHandle.class);
            Method isPackageEnabled = launcherApps.getDeclaredMethod(
                    "isPackageEnabled", String.class, UserHandle.class);
            Method isActivityEnabled = launcherApps.getDeclaredMethod(
                    "isActivityEnabled", ComponentName.class, UserHandle.class);

            hook(getActivityList)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Set<String> h = hidden.get();
                        if (h.isEmpty() || !(result instanceof List)) {
                            return result;
                        }
                        List<?> source = (List<?>) result;
                        List<Object> filtered = new ArrayList<>(source.size());
                        int removed = 0;
                        for (Object item : source) {
                            if (item instanceof LauncherActivityInfo) {
                                ComponentName cn = ((LauncherActivityInfo) item).getComponentName();
                                if (cn != null && h.contains(cn.getPackageName())) {
                                    removed++;
                                    continue;
                                }
                            }
                            filtered.add(item);
                        }
                        if (removed > 0) {
                            logFiltered("getActivityList", removed, source.size());
                        }
                        return filtered;
                    });

            hook(isPackageEnabled)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object arg = chain.getArg(0);
                        if (arg instanceof String && hidden.get().contains(arg)) {
                            logFiltered("isPackageEnabled(" + arg + ")", 1, 1);
                            return Boolean.FALSE;
                        }
                        return chain.proceed();
                    });

            hook(isActivityEnabled)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object arg = chain.getArg(0);
                        if (arg instanceof ComponentName
                                && hidden.get().contains(((ComponentName) arg).getPackageName())) {
                            logFiltered("isActivityEnabled(" + arg + ")", 1, 1);
                            return Boolean.FALSE;
                        }
                        return chain.proceed();
                    });

            // Register the secret-code receiver inside the launcher process so the config
            // activity can still be opened when the module app itself is force-stopped
            // (for example by task cleaners or aggressive OEM background management).
            // Note: Application.onCreate is empty and may be inlined by ART, so hook the
            // (non-trivial) Activity.onCreate of the launcher activity instead to obtain
            // a Context.
            Method activityOnCreate = android.app.Activity.class.getDeclaredMethod(
                    "onCreate", android.os.Bundle.class);
            hook(activityOnCreate)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        if (self instanceof android.app.Activity) {
                            Application app = ((android.app.Activity) self).getApplication();
                            if (app != null) {
                                installSecretCodeReceiver(app);
                            }
                        }
                        return result;
                    });

            log(Log.INFO, TAG, "hooks installed for " + param.getPackageName()
                    + ", hidden=" + hidden.get().size());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "install hooks failed", t);
        }
    }

    private void reloadHidden(SharedPreferences sp) {
        try {
            Set<String> value = sp.getStringSet(Prefs.KEY_HIDDEN, null);
            if (value == null || value.isEmpty()) {
                hidden.set(Collections.<String>emptySet());
            } else {
                hidden.set(Collections.unmodifiableSet(new HashSet<>(value)));
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "reloadHidden failed", t);
        }
    }

    private void installSecretCodeReceiver(Application app) {
        if (secretCodeReceiverRegistered) {
            return;
        }
        synchronized (this) {
            if (secretCodeReceiverRegistered) {
                return;
            }
            try {
                IntentFilter filter = new IntentFilter();
                filter.addAction(ACTION_SECRET_CODE);
                filter.addAction(ACTION_TELEPHONY_SECRET_CODE);
                filter.addDataScheme("android_secret_code");
                filter.addDataAuthority(Prefs.SECRET_CODE, null);
                BroadcastReceiver receiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        handleSecretCode(context, intent);
                    }
                };
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
                } else {
                    app.registerReceiver(receiver, filter);
                }
                secretCodeReceiverRegistered = true;
                log(Log.INFO, TAG, "secret code receiver registered in launcher process");
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "register secret code receiver failed", t);
            }
        }
    }

    private void handleSecretCode(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }
        String action = intent.getAction();
        Uri data = intent.getData();
        boolean match = false;
        if (ACTION_SECRET_CODE.equals(action)) {
            match = data != null && Prefs.SECRET_CODE.equals(data.getHost());
        } else if (ACTION_TELEPHONY_SECRET_CODE.equals(action)) {
            match = data != null && (Prefs.SECRET_CODE.equals(data.getHost())
                    || Prefs.SECRET_CODE.equals(data.getSchemeSpecificPart()));
        }
        if (!match) {
            return;
        }
        log(Log.INFO, TAG, "secret code received in launcher process via " + action);
        try {
            // Explicit component (string based): module classes are not visible from the
            // launcher class loader, and an explicit start also clears the stopped state.
            Intent open = new Intent();
            open.setClassName(MODULE_PACKAGE, CONFIG_ACTIVITY);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(open);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "start config activity failed", t);
        }
    }

    private final java.util.Set<String> loggedApis = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private void logFiltered(String api, int removed, int total) {
        if (loggedApis.add(api)) {
            log(Log.INFO, TAG, "filtered " + removed + "/" + total + " via " + api);
        }
    }
}
