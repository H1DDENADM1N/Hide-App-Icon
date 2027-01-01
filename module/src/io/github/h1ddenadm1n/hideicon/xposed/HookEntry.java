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
import android.os.ParcelFileDescriptor;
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
    /** Packages whose icon rows were deleted by the adapter (exp A active). */
    private final AtomicReference<Set<String>> aActive =
            new AtomicReference<>(Collections.<String>emptySet());
    /** Last seen hidden set, used to compute added/removed on each change. */
    private Set<String> prevHidden = Collections.emptySet();
    /** Experimental flag A (issue #1): keep shortcuts/widgets of hidden apps. */
    private volatile boolean expKeepShortcuts;
    /** Experimental flag B (issue #2): restore recorded desktop position on unhide. */
    private volatile boolean expRestorePosition;

    private SharedPreferences prefs;
    private volatile boolean secretCodeReceiverRegistered;
    /** Launcher base context captured via Application#attach for adapter operations. */
    private volatile android.content.Context adapterContext;
    private WorkspaceAdapter adapter;
    /** Whether the A-active set has been loaded from the snapshot file. */
    private volatile boolean activeLoaded;
    /** Package name of the launcher process being hooked (drives per-launcher semantics). */
    private volatile String hookedPackage;

    private static final String MODULE_PACKAGE = "io.github.h1ddenadm1n.hideicon";
    private static final String CONFIG_ACTIVITY = "io.github.h1ddenadm1n.hideicon.ConfigActivity";
    private static final String ACTION_SECRET_CODE = "android.provider.Telephony.SECRET_CODE";
    private static final String ACTION_TELEPHONY_SECRET_CODE = "android.telephony.action.SECRET_CODE";
    /**
     * Explicit apply broadcast sent by the config UI after committing the hidden
     * set. Remote-preference change callbacks are unreliable on some OEM skins
     * (observed lost/delayed on ColorOS 16), so the UI notifies the launcher
     * process directly; the preference listener remains as a fallback path.
     */
    private static final String ACTION_APPLY = "io.github.h1ddenadm1n.hideicon.action.APPLY";

    /** Timestamp (uptimeMillis) of the last handled hidden-set change, for debouncing. */
    private volatile long lastHandledApply;
    /** Guards the one-shot startup reconciliation. */
    private final java.util.concurrent.atomic.AtomicBoolean reconciled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
                    if (Prefs.EXP_CLEAR_REQUEST.equals(key)) {
                        handleClearRequest(sharedPreferences);
                        return;
                    }
                    if (key == null || Prefs.KEY_HIDDEN.equals(key)) {
                        handleHiddenChange(null); // prefs callback: no intent, read fresh state
                    } else {
                        reloadState(sharedPreferences);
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
            hookedPackage = param.getPackageName();
            log(Log.INFO, TAG, "hooked launcher=" + hookedPackage
                    + ", loader exemption=" + (shortcutPreservationLoader() ? "on" : "off"));
            prefs = getRemotePreferences(Prefs.GROUP);
            reloadState(prefs);
            prevHidden = new HashSet<>(hidden.get());
            prefs.registerOnSharedPreferenceChangeListener(prefListener);
            ensureActiveLoaded();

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
                        Set<String> a = aActive.get();
                        // The loader exemption exists solely to keep Oplus folder
                        // shortcut rows resolvable during workspace reloads. On other
                        // launchers (e.g. Flyme) the loader context must keep filtering:
                        // their "verify applications" repair enumerates launcher
                        // activities from this very call and re-adds deleted icons to
                        // the workspace when it finds enabled apps without rows.
                        //
                        // Oplus (ColorOS 16) has a comparable repair flow: on a package
                        // change followed by the launcher leaving the foreground it
                        // enumerates launchable activities and fills every enabled app
                        // that has no workspace row back onto the desktop. That
                        // enumeration calls getActivityList(null, user); exempting the
                        // all-packages query made every hidden package look enabled and
                        // launchable, so the launcher re-added icon rows for ALL of them
                        // at once (they became visible again until the next process
                        // start re-ran startup reconciliation). Keep the exemption
                        // strictly for per-package lookups (workspace rows resolving
                        // their target component); never for the all-packages list.
                        Object pkgArg = chain.getArg(0);
                        boolean allPackagesQuery = !(pkgArg instanceof String);
                        boolean workspaceContext = !a.isEmpty()
                                && shortcutPreservationLoader()
                                && calledFromWorkspaceLoading();
                        boolean exemptionUsed = false;
                        List<?> source = (List<?>) result;
                        List<Object> filtered = new ArrayList<>(source.size());
                        int removed = 0;
                        for (Object item : source) {
                            if (item instanceof LauncherActivityInfo) {
                                ComponentName cn = ((LauncherActivityInfo) item).getComponentName();
                                if (cn != null && h.contains(cn.getPackageName())) {
                                    // Exp A active for this package: keep its launcher
                                    // activities visible to workspace/folder validation
                                    // (loader context, per-package query) so shortcut
                                    // rows survive, but keep filtering the all-apps
                                    // (drawer) construction and missing-apps repair paths.
                                    if (workspaceContext && !allPackagesQuery) {
                                        filtered.add(item);
                                        exemptionUsed = true;
                                        continue;
                                    }
                                    removed++;
                                    continue;
                                }
                            }
                            filtered.add(item);
                        }
                        if (exemptionUsed) {
                            logExemptionOnce(String.valueOf(pkgArg));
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
                            ensureActiveLoaded();
                            if (aActive.get().contains(arg)) {
                                // Exp A active for this package: icon rows were deleted
                                // by the adapter, so report the package as enabled to
                                // keep its shortcuts and widgets alive in the workspace.
                                return Boolean.TRUE;
                            }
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

            // Guard: favorites writes executed in the launcher process. Blocks
            // icon-row re-adds for hidden packages (Flyme LoaderTask
            // verifyApplications auto-restores them) and traces other writes.
            installFavoritesWriteGuard();

            // Capture the launcher base context as soon as the Application attaches,
            // so adapter operations can run even if no Activity was created yet.
            // Hooked separately: if the signature differs on some ROM this must not
            // break the core LauncherApps hooks above.
            try {
                Method appAttach = Application.class.getDeclaredMethod("attach", Context.class);
                hook(appAttach)
                        .setExceptionMode(ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            Object arg = chain.getArg(0);
                            if (adapterContext == null && arg instanceof Context) {
                                adapterContext = (Context) arg;
                            }
                            return result;
                        });
            } catch (Throwable t) {
                log(Log.WARN, TAG, "Application.attach hook unavailable: " + t);
            }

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
                                if (adapterContext == null) {
                                    adapterContext = app;
                                }
                                reconcileOnce();
                                // Phase 0 read-only probe (experimental features #1/#2):
                                // discover the launcher's favorites database/provider and log
                                // schema, layout stats and writability. Logs go to both adb
                                // logcat (tag HideIcon) and the LSPosed module log.
                                WorkspaceProbe.runOnce(app, (priority, msg) -> {
                                    android.util.Log.println(priority, TAG, msg);
                                    log(priority, TAG, msg);
                                });
                            }
                        }
                        return result;
                    });

            log(Log.INFO, TAG, "hooks installed for " + param.getPackageName()
                    + ", hidden=" + hidden.get().size()
                    + ", expA=" + expKeepShortcuts + ", expB=" + expRestorePosition);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "install hooks failed", t);
        }
    }

    private void reloadState(SharedPreferences sp) {
        try {
            Set<String> value = sp.getStringSet(Prefs.KEY_HIDDEN, null);
            if (value == null || value.isEmpty()) {
                hidden.set(Collections.<String>emptySet());
            } else {
                hidden.set(Collections.unmodifiableSet(new HashSet<>(value)));
            }
            expKeepShortcuts = sp.getBoolean(Prefs.EXP_KEEP_SHORTCUTS, false);
            expRestorePosition = sp.getBoolean(Prefs.EXP_RESTORE_POSITION, false);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "reloadState failed", t);
        }
    }

    /** Creates the adapter once the launcher context is available. */
    private WorkspaceAdapter ensureAdapter() {
        if (adapter != null) {
            return adapter;
        }
        Context ctx = adapterContext;
        if (ctx == null) {
            return null;
        }
        adapter = new WorkspaceAdapter(ctx, (priority, msg) -> {
            android.util.Log.println(priority, TAG, msg);
            log(priority, TAG, msg);
        }, this::openRemoteFileCompat);
        return adapter;
    }

    /** openRemoteFile(String) exists on API 102; wrapped for safety across versions. */
    private ParcelFileDescriptor openRemoteFileCompat(String name) {
        try {
            ParcelFileDescriptor pfd = openRemoteFile(name);
            if (pfd == null) {
                Log.w(TAG, "openRemoteFile returned null for " + name);
            }
            return pfd;
        } catch (Throwable t) {
            Log.w(TAG, "openRemoteFile failed for " + name + ": " + t);
            return null;
        }
    }

    /** Loads the persisted A-active set once (called from the hook and onPackageReady). */
    private void ensureActiveLoaded() {
        if (activeLoaded) {
            return;
        }
        try {
            WorkspaceAdapter wa = ensureAdapter();
            if (wa != null) {
                Set<String> active = wa.loadAActive();
                aActive.set(Collections.unmodifiableSet(new HashSet<>(active)));
                activeLoaded = true;
                log(Log.INFO, TAG, "aActive loaded from snapshot file: " + active);
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "aActive load failed", t);
        }
    }

    /**
     * Handles a hidden-set change: computes the added/removed diff against the
     * previously seen set, runs the experimental adapter ops when needed and
     * restarts the launcher process. Triggered by both the remote-preference
     * listener and the explicit APPLY broadcast from the config UI.
     */
    private void handleHiddenChange(Intent intent) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastHandledApply < 800) {
            return; // debounce duplicate deliveries of the same change
        }
        lastHandledApply = now;
        java.util.List<String> passed = intent != null
                ? intent.getStringArrayListExtra("hidden_set") : null;
        reloadState(prefs); // best-effort refresh of exp flags / aActive (may read stale)
        if (passed != null) {
            // Value carried by the broadcast: the launcher-side remote prefs cache
            // may lag behind the module-side write (LSPosed push delay), so trust
            // the sender and adopt the set directly.
            reloadFromList(passed);
        }
        Set<String> cur = hidden.get();
        Set<String> added = new HashSet<>(cur);
        added.removeAll(prevHidden);
        Set<String> removed = new HashSet<>(prevHidden);
        removed.removeAll(cur);
        prevHidden = new HashSet<>(cur);

        boolean experimental = expKeepShortcuts || expRestorePosition;
        boolean needsAdapter = experimental && (!added.isEmpty() || !removed.isEmpty());
        if (!needsAdapter) {
            if (added.isEmpty() && removed.isEmpty()) {
                return; // nothing changed (e.g. a delayed duplicate callback)
            }
            log(Log.INFO, TAG, "hidden set updated: " + cur.size() + " package(s)"
                    + " (experimental off), restarting launcher process");
        } else {
            log(Log.INFO, TAG, "hidden set updated: " + cur.size() + " package(s)"
                    + ", adapter ops for +" + added.size() + "/-" + removed.size()
                    + ", restarting launcher process");
        }
        final Set<String> addedF = added;
        final Set<String> removedF = removed;
        final boolean needsAdapterF = needsAdapter;
        Thread t = new Thread(() -> {
            if (needsAdapterF) {
                Thread ops = new Thread(() -> {
                    try {
                        runAdapterOps(addedF, removedF);
                    } catch (Throwable th) {
                        log(Log.ERROR, TAG, "adapter ops failed", th);
                    }
                }, "hideicon-adapter");
                ops.start();
                try {
                    ops.join(8000); // watchdog: never block the restart forever
                } catch (InterruptedException ignored) {
                }
            }
            try {
                Thread.sleep(needsAdapterF ? 250 : 600);
            } catch (InterruptedException ignored) {
            }
            Log.i(TAG, "killing launcher process to apply new configuration");
            android.os.Process.killProcess(android.os.Process.myPid());
        }, "hideicon-restart");
        t.start();
    }

    /** Handles a UI snapshot-clear request (remote prefs are app-side writable). */
    private void handleClearRequest(SharedPreferences sp) {
        try {
            String pkg = sp.getString(Prefs.EXP_CLEAR_REQUEST, "");
            if (pkg == null || pkg.isEmpty()) {
                return;
            }
            WorkspaceAdapter wa = ensureAdapter();
            if (wa != null) {
                wa.clearSnapshot(pkg);
                aActive.set(Collections.unmodifiableSet(new HashSet<>(wa.loadAActive())));
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "clear request handling failed", t);
        }
    }

    /** Runs the startup reconciliation exactly once, after a context is available. */
    private void reconcileOnce() {
        if (reconciled.compareAndSet(false, true)) {
            reconcileOnStartup();
        }
    }

    /**
     * True when the current call stack originates from workspace/folder loading
     * (LoaderTask) rather than all-apps drawer construction (AllAppsList). Used to
     * scope the exp-A getActivityList exemption: shortcut rows must stay resolvable
     * during workspace reloads, while the drawer must keep filtering.
     */
    private static boolean calledFromWorkspaceLoading() {
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            String c = e.getClassName();
            if (c.contains("AllAppsList") || c.contains("allapps")) {
                return false; // drawer construction wins ties
            }
            if (c.endsWith("LoaderTask") || c.contains("model.Model")) {
                return true;
            }
        }
        return false;
    }

    /**
     * True only on launchers whose exp-A semantics need the LoaderTask
     * getActivityList exemption (Oplus: folder shortcut rows are repaired to the
     * desktop when their target cannot be resolved). Every other launcher keeps
     * the loader context filtered so its repair flows never enumerate hidden
     * packages.
     */
    private boolean shortcutPreservationLoader() {
        return hookedPackage != null
                && (hookedPackage.equals("com.android.launcher")
                        || hookedPackage.startsWith("com.oplus."));
    }

    /**
     * Startup reconciliation: an adapter op can be lost when the launcher process
     * is dead (or missed the apply broadcast) while the hidden set changed — the
     * fresh process fast-forwards prevHidden past it. Compare hidden set vs the
     * persisted snapshots / aActive and re-run whatever is missing.
     */
    private void reconcileOnStartup() {
        WorkspaceAdapter wa = ensureAdapter();
        if (wa == null) {
            log(Log.WARN, TAG, "reconcile: adapter unavailable; skip");
            return;
        }
        Set<String> snaps = wa.listSnapshotPackages();
        Set<String> aActiveNow = wa.loadAActive();
        Set<String> needHide = new HashSet<>(hidden.get());
        needHide.removeAll(snaps);
        needHide.removeAll(aActiveNow);
        // aActive-marked packages whose icon rows still exist: the deletion was
        // lost across restarts — re-run it (self-healing for stale markers).
        for (String pkg : aActiveNow) {
            if (hidden.get().contains(pkg) && wa.hasIconRows(pkg)) {
                needHide.add(pkg);
            }
        }
        Set<String> needRestore = new HashSet<>(aActiveNow);
        needRestore.removeAll(hidden.get());
        if (!needHide.isEmpty() || !needRestore.isEmpty()) {
            log(Log.INFO, TAG, "reconcile on startup: hide " + needHide
                    + ", restore " + needRestore);
            runAdapterOps(needHide, needRestore);
            scheduleReconcileRestart();
        } else {
            log(Log.INFO, TAG, "reconcile on startup: consistent");
        }
    }

    /**
     * Restarts the launcher process after startup reconcile ops. The workspace
     * model of THIS process was loaded from the pre-op database, so a stale
     * model would eventually be re-persisted over the corrected rows. Mirrors
     * the restart performed by the hidden-set change path, guarded by a rate
     * limit against kill loops.
     */
    private void scheduleReconcileRestart() {
        WorkspaceAdapter wa = ensureAdapter();
        if (wa == null || !wa.allowReconcileRestart()) {
            log(Log.WARN, TAG, "reconcile restart skipped (rate limit or no adapter)");
            return;
        }
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
            }
            Log.i(TAG, "killing launcher process after startup reconcile");
            android.os.Process.killProcess(android.os.Process.myPid());
        }, "hideicon-reconcile-restart");
        t.start();
    }

    /** Remaining favorites write traces for this process (spam cap). */
    private final java.util.concurrent.atomic.AtomicInteger favTraceLeft =
            new java.util.concurrent.atomic.AtomicInteger(16);

    /**
     * Guards favorites writes executed in the launcher process: icon rows
     * (itemType=0) targeting a hidden package are blocked so loader-side
     * "verify applications" repair flows cannot re-add deleted icons — either
     * to the database or to the live workspace model (a null insert URI skips
     * the model binding too). Non-hidden writes proceed; a capped trace logs
     * caller stacks for diagnosis.
     */
    private void installFavoritesWriteGuard() {
        try {
            Class<?> db = android.database.sqlite.SQLiteDatabase.class;
            Method insert = db.getDeclaredMethod("insertWithOnConflict",
                    String.class, String.class, android.content.ContentValues.class, int.class);
            hook(insert)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            Object tableArg = chain.getArg(0);
                            if (isGuardedFavoritesTable(tableArg)) {
                                String blocked = hiddenTypeZeroRowPackage(chain.getArg(2));
                                if (blocked != null) {
                                    Log.i(TAG, "blocked favorites re-add of icon row for hidden "
                                            + blocked + " (table " + tableArg + ")");
                                    if (favTraceLeft.getAndDecrement() > 0) {
                                        Log.i(TAG, Log.getStackTraceString(
                                                new Throwable("blocked-insert-caller")));
                                    }
                                    return Long.valueOf(-1);
                                }
                                if (favTraceLeft.getAndDecrement() > 0) {
                                    Log.i(TAG, "favorites INSERT trace table=" + tableArg
                                            + " values=" + describeContentValues(chain.getArg(2))
                                            + "\n" + Log.getStackTraceString(
                                                    new Throwable("insert-caller")));
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
            Method update = db.getDeclaredMethod("updateWithOnConflict",
                    String.class, android.content.ContentValues.class,
                    String.class, String[].class, int.class);
            hook(update)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            Object tableArg = chain.getArg(0);
                            if (isGuardedFavoritesTable(tableArg)) {
                                // A row inserted without itemType (or rewritten later) must
                                // not turn into a hidden package's icon row either.
                                String blocked = hiddenTypeZeroRowPackage(chain.getArg(1));
                                if (blocked != null) {
                                    Log.i(TAG, "blocked favorites update to icon row for hidden "
                                            + blocked + " (table " + tableArg + ")");
                                    return Integer.valueOf(0);
                                }
                                if (favTraceLeft.getAndDecrement() > 0) {
                                    Log.i(TAG, "favorites UPDATE trace table=" + tableArg
                                            + " values=" + describeContentValues(chain.getArg(1))
                                            + "\n" + Log.getStackTraceString(
                                                    new Throwable("update-caller")));
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
            Log.i(TAG, "favorites write guard hooks installed");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "favorites write guard unavailable: " + t);
        }
    }

    /**
     * Favorites-like tables the icon-row write guard protects. Flyme/AOSP launchers
     * store rows in {@code favorites}; Oplus (ColorOS 16) keeps the same schema in
     * {@code singledesktopitems} (queried/written through OplusFavoritesProvider /
     * FacadeProvider). The guard used to match only "favorites", so on Oplus the
     * launcher's missing-apps repair could insert icon rows for hidden packages
     * unchecked.
     */
    private static boolean isGuardedFavoritesTable(Object table) {
        if (!(table instanceof String)) {
            return false;
        }
        String name = ((String) table).toLowerCase(java.util.Locale.ROOT);
        return "favorites".equals(name)
                || "singledesktopitems".equals(name)
                || "singledesktopitems_draw".equals(name);
    }

    /**
     * Returns the package when the ContentValues describe a type-0 (application
     * icon) favorites row targeting a currently hidden package — such rows are
     * re-added by loader repair flows and must not reach the database. Returns
     * null for anything we cannot interpret (fail-open: legitimate writes such
     * as unhide-restore of a package already removed from the hidden set and
     * non-icon rows pass through untouched).
     */
    private String hiddenTypeZeroRowPackage(Object cvObj) {
        try {
            if (!(cvObj instanceof android.content.ContentValues)) {
                return null;
            }
            android.content.ContentValues cv = (android.content.ContentValues) cvObj;
            Integer type = cv.getAsInteger("itemType");
            if (type == null || type.intValue() != 0) {
                return null;
            }
            String intent = cv.getAsString("intent");
            if (intent == null || intent.isEmpty()) {
                return null;
            }
            android.content.Intent i = android.content.Intent.parseUri(intent, 0);
            android.content.ComponentName cn = i.getComponent();
            String pkg = cn != null ? cn.getPackageName() : i.getPackage();
            if (pkg != null && hidden.get().contains(pkg)) {
                return pkg;
            }
        } catch (Throwable t) {
            // fail-open: never block rows we cannot interpret
        }
        return null;
    }

    /** Compact ContentValues summary for trace logs (truncates long values). */
    private static String describeContentValues(Object vals) {
        if (!(vals instanceof android.content.ContentValues)) {
            return String.valueOf(vals);
        }
        android.content.ContentValues cv = (android.content.ContentValues) vals;
        StringBuilder sb = new StringBuilder("{");
        for (String key : cv.keySet()) {
            String s = String.valueOf(cv.get(key));
            if (s.length() > 50) {
                s = s.substring(0, 50) + "...";
            }
            sb.append(key).append('=').append(s).append(", ");
        }
        return sb.append('}').toString();
    }

    private void reloadFromList(java.util.List<String> passed) {
        try {
            if (passed == null || passed.isEmpty()) {
                hidden.set(Collections.<String>emptySet());
            } else {
                hidden.set(Collections.unmodifiableSet(new HashSet<>(passed)));
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "reloadFromList failed", t);
        }
    }

    /** Runs the experimental hide/restore adapter operations for a hidden-set change. */
    private void runAdapterOps(Set<String> added, Set<String> removed) {
        WorkspaceAdapter wa = ensureAdapter();
        if (wa == null) {
            log(Log.ERROR, TAG, "adapter: launcher context not captured yet; skipping ops");
            return;
        }
        if (!added.isEmpty()) {
            wa.prepareHide(added, expKeepShortcuts);
        }
        if (!removed.isEmpty()) {
            if (expRestorePosition) {
                wa.prepareRestore(removed, true);
            } else {
                for (String pkg : removed) {
                    wa.clearActivePackage(pkg);
                }
            }
        }
        aActive.set(Collections.unmodifiableSet(new HashSet<>(wa.loadAActive())));
        log(Log.INFO, TAG, "adapter ops done: hidden=" + hidden.get().size()
                + ", aActive=" + aActive.get());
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
                // Explicit apply broadcast from the config UI (reliable trigger for
                // experimental adapter ops; see ACTION_APPLY documentation).
                IntentFilter applyFilter = new IntentFilter(ACTION_APPLY);
                BroadcastReceiver applyReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        log(Log.INFO, TAG, "apply broadcast received");
                        handleHiddenChange(intent);
                    }
                };
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(applyReceiver, applyFilter, Context.RECEIVER_EXPORTED);
                } else {
                    app.registerReceiver(applyReceiver, applyFilter);
                }
                secretCodeReceiverRegistered = true;
                log(Log.INFO, TAG, "secret code + apply receivers registered in launcher process");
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
            // adb-driven test harness: forward harness extras when present
            // (android_secret_code://<code> with --es harness_pkg / --es harness_op).
            String harnessPkg = intent.getStringExtra("harness_pkg");
            log(Log.INFO, TAG, "secret-code extras: harness_pkg=" + harnessPkg
                    + " op=" + intent.getStringExtra("harness_op")
                    + " allKeys=" + java.util.Arrays.toString(intent.getExtras() == null
                            ? new String[0]
                            : intent.getExtras().keySet().toArray(new String[0])));
            if (harnessPkg != null) {
                open.putExtra("harness_pkg", harnessPkg);
                String harnessOp = intent.getStringExtra("harness_op");
                if (harnessOp != null) {
                    open.putExtra("harness_op", harnessOp);
                }
            }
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

    private void logExemptionOnce(String pkg) {
        if (loggedApis.add("workspace-exemption")) {
            log(Log.INFO, TAG, "getActivityList workspace exemption (per-package query): " + pkg);
        }
    }
}
