package io.github.h1ddenadm1n.hideicon;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.widget.Toast;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import io.github.h1ddenadm1n.hideicon.common.Prefs;
import io.github.libxposed.service.XposedService;

/**
 * adb-driven test harness for the experimental features. Lets a test hide or
 * unhide a package by package name without scrolling the config list:
 * <pre>
 *   adb shell am start -n io.github.h1ddenadm1n.hideicon/.TestHarnessActivity \
 *       --es pkg bin.mt.plus --es op hide
 * </pre>
 * op is one of {@code hide}, {@code unhide} or {@code state} (default: state).
 * The hidden set is updated in remote preferences (persisted) and an APPLY
 * broadcast is sent to the launcher so the adapter runs immediately — same
 * effect as toggling the checkbox in the config UI and pressing Apply.
 */
public class TestHarnessActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String pkg = getIntent() != null ? getIntent().getStringExtra("pkg") : null;
        String op = getIntent() != null ? getIntent().getStringExtra("op") : null;
        if (op == null || op.isEmpty()) {
            op = "state";
        }
        try {
            finishWith(pkg + ": " + runHarness(this, pkg, op));
        } catch (Throwable t) {
            finishWith("error: " + t);
        }
    }

    /**
     * Shared harness logic: updates the persisted hidden set and nudges the
     * launcher via the APPLY broadcast. Returns a human-readable result.
     * {@code pkg} may be null for a state query of nothing in particular.
     */
    public static String runHarness(android.content.Context ctx, String pkg, String op) {
        XposedService service = App.getService();
        if (service == null) {
            return "LSPosed service not connected";
        }
        SharedPreferences prefs = service.getRemotePreferences(Prefs.GROUP);
        Set<String> current = new HashSet<>(
                prefs.getStringSet(Prefs.KEY_HIDDEN, Collections.<String>emptySet()));
        String result;
        if ("hide".equals(op) && pkg != null && !pkg.isEmpty()) {
            if (current.add(pkg)) {
                prefs.edit().putStringSet(Prefs.KEY_HIDDEN, current).commit();
            }
            result = "hidden (total " + current.size() + ")";
        } else if ("unhide".equals(op) && pkg != null && !pkg.isEmpty()) {
            if (current.remove(pkg)) {
                prefs.edit().putStringSet(Prefs.KEY_HIDDEN, current).commit();
            }
            result = "unhidden (total " + current.size() + ")";
        } else if (pkg != null && !pkg.isEmpty()) {
            result = current.contains(pkg) ? "hidden" : "visible";
        } else {
            result = "hidden total " + current.size();
        }
        String home = null;
        try {
            Intent homeIntent = new Intent(Intent.ACTION_MAIN);
            homeIntent.addCategory(Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri = ctx.getPackageManager().resolveActivity(
                    homeIntent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                home = ri.activityInfo.packageName;
            }
        } catch (Throwable ignored) {
        }
        try {
            Intent apply = new Intent("io.github.h1ddenadm1n.hideicon.action.APPLY");
            if (home != null) {
                apply.setPackage(home);
            }
            // Carry the new set explicitly: the launcher-side remote prefs cache may
            // not have been refreshed by LSPosed yet when the broadcast arrives.
            apply.putStringArrayListExtra("hidden_set", new java.util.ArrayList<>(current));
            ctx.sendBroadcast(apply);
        } catch (Throwable ignored) {
        }
        return result + (home != null ? " | apply broadcast -> " + home : " | no home pkg");
    }

    private void finishWith(String msg) {
        android.util.Log.i("HideIcon", "test-harness: " + msg);
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        setResult(RESULT_OK, new Intent().putExtra("result", msg));
        finish();
    }

    private String resolveHomePackage() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = getPackageManager().resolveActivity(
                    home, PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                return ri.activityInfo.packageName;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
