package io.github.h1ddenadm1n.hideicon;

import java.util.concurrent.TimeUnit;

/**
 * Best effort root helper used to force-stop the hooked launcher so that it reloads
 * its app list immediately after the configuration is applied.
 */
final class RootUtil {

    private RootUtil() {
    }

    /**
     * Runs {@code su -c "am force-stop <pkg>"} and waits for completion.
     *
     * @return true when the command finished with exit code 0.
     */
    static boolean forceStop(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", "am force-stop " + pkg)
                    .redirectErrorStream(true)
                    .start();
            boolean finished = process.waitFor(15, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
