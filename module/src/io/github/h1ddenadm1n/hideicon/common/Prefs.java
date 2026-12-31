package io.github.h1ddenadm1n.hideicon.common;

/**
 * Shared constants between the module app and the hooked launcher process.
 */
public final class Prefs {
    /** Remote preferences group name registered through libxposed service. */
    public static final String GROUP = "config";
    /** Key of the hidden package set (Set&lt;String&gt;). */
    public static final String KEY_HIDDEN = "hidden_packages";
    /** Secret dial code entered as *#*#44332774266#*#*. */
    public static final String SECRET_CODE = "44332774266";

    // ---- Experimental features (issues #1 / #2), all default-off ----

    /** Exp A (issue #1): hide app icons only, keep launcher shortcuts and widgets. */
    public static final String EXP_KEEP_SHORTCUTS = "exp_keep_shortcuts_widgets";
    /** Exp B (issue #2): restore icons to their recorded desktop position on unhide. */
    public static final String EXP_RESTORE_POSITION = "exp_restore_position";
    /**
     * UI -> launcher request to clear one package's recorded snapshot (remote prefs
     * are writable only from the module app side; snapshots themselves live in an
     * LSPosed remote file managed by the launcher process).
     */
    public static final String EXP_CLEAR_REQUEST = "exp_clear_snapshot_request";

    private Prefs() {
    }
}
