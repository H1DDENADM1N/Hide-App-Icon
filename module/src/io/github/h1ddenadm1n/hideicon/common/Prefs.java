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

    private Prefs() {
    }
}
