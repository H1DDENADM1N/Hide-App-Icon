package io.github.h1ddenadm1n.hideicon;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/**
 * adb-driven test receiver: hides/unhides a package without any UI. Works even
 * when the module process was dead (the broadcast wakes it up; we poll for the
 * async LSPosed service bind before acting):
 * <pre>
 *   adb shell am broadcast -n io.github.h1ddenadm1n.hideicon/.TestReceiver \
 *       --es pkg bin.mt.plus --es op hide
 * </pre>
 * op is hide | unhide | state (default state). The result is logged to logcat
 * under the HideIcon tag so a test script can read it back.
 */
public class TestReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        final PendingResult pending = goAsync();
        final String pkg = intent.getStringExtra("pkg");
        final String op = intent.getStringExtra("op");
        new Thread(() -> {
            String result;
            try {
                result = awaitServiceAndRun(context, pkg, op);
            } catch (Throwable t) {
                result = "error: " + t;
            }
            android.util.Log.i("HideIcon", "test-receiver: " + (pkg == null ? "-" : pkg)
                    + " " + (op == null ? "state" : op) + " -> " + result);
            pending.finish();
        }, "hideicon-test").start();
    }

    private static String awaitServiceAndRun(Context context, String pkg, String op)
            throws InterruptedException {
        // The broadcast may cold-start the process; the LSPosed service bind is async.
        for (int i = 0; i < 40; i++) {
            if (App.getService() != null) {
                return TestHarnessActivity.runHarness(context, pkg,
                        op == null || op.isEmpty() ? "state" : op);
            }
            Thread.sleep(100);
        }
        return "LSPosed service not connected after 4s";
    }
}
