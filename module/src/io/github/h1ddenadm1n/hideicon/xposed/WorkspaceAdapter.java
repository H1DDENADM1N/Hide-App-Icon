package io.github.h1ddenadm1n.hideicon.xposed;

import android.content.ContentResolver;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.LauncherApps;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ShortcutInfo;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;


/**
 * Workspace layout adapter for the experimental features (issues #1 / #2).
 * <p>
 * Runs inside the launcher process (uid = launcher) and reads/writes the
 * launcher's own favorites store, so no root is required:
 * <ul>
 *     <li><b>Data channel</b>: the launcher's own content provider is preferred
 *     ({@code content://<authority>/favorites}, verified read-only in Phase 0 on
 *     Flyme and Oplus); a direct SQLite connection to a discovered favorites
 *     database serves as fallback (Flyme only, provider-managed backends such as
 *     OplusLauncher have no direct favorites DB file).</li>
 *     <li><b>Snapshots</b>: stored in an LSPosed remote file (readable from the
 *     config UI) with a launcher-private file as fallback. Remote preferences are
 *     read-only inside the hooked process, so they are never written here.</li>
 *     <li><b>hide</b> (exp A on): snapshot all favorites rows belonging to the
 *     package, then delete only app-icon rows (itemType 0); shortcut/widget rows
 *     survive because {@code isPackageEnabled} returns {@code true} for the
 *     package in this mode. With exp A off (exp B only) nothing is deleted here;
 *     the launcher itself deletes the rows and the snapshot preserves them.</li>
 *     <li><b>restore</b> (unhide): re-insert snapshot rows that are missing,
 *     rebuilding folder container chains, remapping colliding ids, and placing
 *     each row either at its recorded position (exp B on) or at the nearest free
 *     cell (exp B off). Widget rows are not restored automatically.</li>
 * </ul>
 * Every failure is contained and logged; the caller falls back to the v1.2
 * behavior ({@code isPackageEnabled = false}), so the adapter can never make
 * things worse than the previous release.
 */
public final class WorkspaceAdapter {

    /** Sink for adapter output; implementors must not throw. */
    public interface Logger {
        void log(int priority, String msg);
    }

    /** favorites item types that are safe to re-insert on restore. */
    private static final Set<Integer> RESTORABLE_TYPES = new HashSet<>(Arrays.asList(0, 1, 2, 6));
    /** favorites columns stored as BLOB (base64 in JSON snapshots). */
    private static final Set<String> BLOB_COLUMNS = new HashSet<>(Collections.singletonList("icon"));
    /** Hotseat (dock) container id used by Launcher3 derivatives. */
    private static final long CONTAINER_HOTSEAT = -101L;
    /** LSPosed remote file holding snapshots + A-active state + last error. */
    private static final String SNAP_REMOTE_FILE = "workspace_snapshots.json";
    /** Envelope prefix: "v1|<jsonLen>|<json>"; trailing bytes are ignored. */
    private static final String SNAP_ENVELOPE_PREFIX = "v1|";

    private final Context app;
    private final Logger log;
    private final RemoteFileOpener opener;

    private boolean resolved;
    private String lastError = "";
    /**
     * Set when the hooked-side remote file turns out to be unwritable (some
     * LSPosed builds hand out a read-only descriptor; observed EBADF on write on
     * LSPosed 2.2.3). Once set, all reads/writes use the launcher-private file
     * only, so a stale app-side bootstrap file can never shadow the real data.
     */
    private boolean remoteWriteBroken;

    /** Opens an LSPosed remote file (supported on both module and hooked sides). */
    public interface RemoteFileOpener {
        ParcelFileDescriptor open(String name) throws Throwable;
    }

    public WorkspaceAdapter(Context app, Logger log, RemoteFileOpener opener) {
        this.app = app;
        this.log = log;
        this.opener = opener;
    }

    private void info(String msg) {
        log.log(android.util.Log.INFO, msg);
    }

    private void warn(String msg) {
        log.log(android.util.Log.WARN, msg);
    }

    private void fail(String msg) {
        warn(msg);
        try {
            lastError = android.text.format.DateFormat
                    .format("MM-dd HH:mm:ss", System.currentTimeMillis()) + " " + msg;
            JSONObject root = readRoot();
            root.put("lastError", lastError);
            writeRoot(root);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Public operations (invoked from the launcher pref-change listener)
    // ------------------------------------------------------------------

    /**
     * Prepares hiding the given packages. Always writes a snapshot; with
     * {@code keepShortcuts} (exp A) additionally deletes only the app-icon rows
     * and marks the packages A-active.
     *
     * @return the subset of {@code pkgs} for which exp-A deletion succeeded
     * (empty when exp A is off or anything failed).
     */
    public synchronized Set<String> prepareHide(Set<String> pkgs, boolean keepShortcuts) {
        Set<String> aActive = new HashSet<>();
        if (!resolveStore()) {
            return aActive;
        }
        for (String pkg : pkgs) {
            try {
                if (hidePackage(pkg, keepShortcuts, aActive)) {
                    aActive.add(pkg);
                }
            } catch (Throwable t) {
                fail("hide " + pkg + " failed: " + t);
            }
        }
        return aActive;
    }

    /** Restores snapshot rows for the given unhidden packages. */
    public synchronized void prepareRestore(Set<String> pkgs, boolean restorePosition) {
        if (!resolveStore()) {
            return;
        }
        for (String pkg : pkgs) {
            try {
                restorePackage(pkg, restorePosition);
            } catch (Throwable t) {
                fail("restore " + pkg + " failed: " + t);
            }
        }
    }

    /** Removes a package from the A-active set (called on unhide regardless of success). */
    public synchronized void clearActivePackage(String pkg) {
        try {
            JSONObject root = readRoot();
            JSONArray a = root.optJSONArray("aActive");
            if (a == null) {
                return;
            }
            JSONArray out = new JSONArray();
            for (int i = 0; i < a.length(); i++) {
                String v = a.optString(i);
                if (!pkg.equals(v) && !v.isEmpty()) {
                    out.put(v);
                }
            }
            root.put("aActive", out);
            writeRoot(root);
        } catch (Throwable t) {
            warn("clearActivePackage failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // Hide / restore per package
    // ------------------------------------------------------------------

    private boolean hidePackage(String pkg, boolean keepShortcuts, Set<String> aActiveOut) {
        List<Row> all = writeTargets().get(0).queryAll();
        List<Row> matched = new ArrayList<>();
        for (Row row : all) {
            if (rowBelongsToPackage(row, pkg)) {
                matched.add(row);
            }
        }
        List<Row> chain = containerChain(all, matched);
        List<Row> snapshot = new ArrayList<>(matched);
        Set<Long> seen = new HashSet<>();
        for (Row row : matched) {
            seen.add(row.id);
        }
        for (Row row : chain) {
            if (seen.add(row.id)) {
                snapshot.add(row);
            }
        }
        info("hide " + pkg + ": matched " + matched.size() + " row(s), snapshot "
                + snapshot.size() + " row(s)");
        if (!writeSnapshot(pkg, snapshot)) {
            return false;
        }
        if (!keepShortcuts) {
            return false; // exp B only: the launcher deletes the rows itself
        }
        List<Long> iconIds = new ArrayList<>();
        for (Row row : matched) {
            // Only app icon rows (itemType=0) are removed. Plain shortcut rows (1)
            // stay in place: with the LoaderTask-scoped getActivityList exemption the
            // launcher can still resolve their target during reloads, so Oplus keeps
            // them where the user put them instead of "repairing" them to the
            // desktop. Widgets (4/5) and deep shortcuts (6) are left alone too.
            if (row.itemType == 0) {
                iconIds.add(row.id);
            }
        }
        boolean deleted = false;
        for (FavoritesStore s : writeTargets()) {
            if (s.deleteByIds(iconIds)) {
                deleted = true;
                info("delete succeeded via " + s.describe());
                break;
            }
        }
        if (!deleted) {
            warn("delete of " + iconIds.size() + " icon row(s) for " + pkg + " failed on all "
                    + writeTargets().size() + " store(s); falling back to legacy "
                    + "isPackageEnabled=false");
            return false;
        }
        info("deleted " + iconIds.size() + " icon/shortcut row(s) for " + pkg
                + " (shortcuts/widgets kept)");
        aActiveOut.add(pkg);
        try {
            JSONObject root = readRoot();
            JSONArray a = root.optJSONArray("aActive");
            if (a == null) {
                a = new JSONArray();
            }
            if (!jsonHas(a, pkg)) {
                a.put(pkg);
            }
            root.put("aActive", a);
            writeRoot(root);
        } catch (Throwable t) {
            warn("aActive persist failed: " + t);
        }
        return true;
    }

    private void restorePackage(String pkg, boolean restorePosition) {
        JSONObject snap = readSnapshot(pkg);
        clearActivePackage(pkg);
        if (snap == null) {
            warn("restore " + pkg + ": no snapshot recorded");
            return;
        }
        List<Row> snapshot = decodeRows(snap.optJSONArray("rows"));
        List<Row> all = writeTargets().get(0).queryAll();
        Map<Long, Row> current = new HashMap<>();
        for (Row row : all) {
            current.put(row.id, row);
        }
        Occupancy occ = Occupancy.fromRows(all);

        List<Row> folders = new ArrayList<>();
        List<Row> others = new ArrayList<>();
        int skippedWidgets = 0;
        int skippedDeepShortcuts = 0;
        for (Row row : snapshot) {
            Row existing = current.get(row.id);
            if (existing != null && rowStillSame(existing, row, pkg)) {
                continue; // row survived (never deleted)
            }
            if (!RESTORABLE_TYPES.contains(row.itemType)) {
                skippedWidgets++;
                continue; // widget rows need manual re-add (binding is lost)
            }
            if (row.itemType == 6) {
                // Flyme (and possibly other OEM skins) drops DEEP_SHORTCUT favorites
                // rows on every full reload once they are re-inserted externally, and
                // the real shortcut intent is not obtainable in-process — a downgraded
                // row would only open the app's main entry. Skip them; the user
                // re-creates the shortcut in the source app to get icon + function
                // back in one step.
                skippedDeepShortcuts++;
                continue;
            }
            if (row.itemType == 2) {
                folders.add(row);
            } else {
                others.add(row);
            }
        }
        List<Row> toRestore = new ArrayList<>(folders);
        toRestore.addAll(others);

        // Some OEM launchers (Oplus) "repair" a shortcut row pointing at a hidden
        // package by deleting it and re-creating it on the desktop (same intent, new
        // id). Those orphan rows would duplicate the restored ones — remove them.
        try {
            Set<String> missingIntents = new HashSet<>();
            for (Row row : toRestore) {
                Object v = row.values.get("intent");
                if (v != null) {
                    missingIntents.add(String.valueOf(v));
                }
            }
            List<Long> orphanIds = new ArrayList<>();
            for (Row cur : current.values()) {
                if (cur == null || cur.id == 0) {
                    continue;
                }
                if (cur.itemType == 1
                        && missingIntents.contains(String.valueOf(cur.values.get("intent")))) {
                    orphanIds.add(cur.id);
                }
            }
            if (!orphanIds.isEmpty()) {
                boolean removed = false;
                for (FavoritesStore s : writeTargets()) {
                    if (s.deleteByIds(orphanIds)) {
                        removed = true;
                        info("removed " + orphanIds.size()
                                + " orphan shortcut row(s) the launcher had moved to the desktop, via "
                                + s.describe());
                        break;
                    }
                }
                if (removed) {
                    for (Long oid : orphanIds) {
                        current.remove(oid);
                    }
                }
            }
        } catch (Throwable t) {
            warn("orphan shortcut cleanup failed: " + t);
        }
        info("restore " + pkg + ": " + toRestore.size() + " row(s) to insert, "
                + skippedWidgets + " widget row(s) skipped (manual re-add)"
                + (skippedDeepShortcuts > 0
                        ? ", " + skippedDeepShortcuts + " deep shortcut(s) skipped"
                                + " (re-create in source app)"
                        : ""));
        if (toRestore.isEmpty()) {
            deleteSnapshot(pkg);
            return;
        }

        Map<Long, Long> idMap = new HashMap<>();
        int inserted = 0;
        List<Row> insertedRows = new ArrayList<>();
        for (Row row : toRestore) {
            try {
                long newId = insertRow(row, pkg, current, occ, idMap, restorePosition);
                if (newId >= 0) {
                    inserted++;
                    insertedRows.add(row);
                }
            } catch (Throwable t) {
                fail("restore " + pkg + " row _id=" + row.id + " failed: " + t);
            }
        }
        info("restore " + pkg + ": inserted " + inserted + "/" + toRestore.size() + " row(s)"
                + (restorePosition ? " at recorded positions" : " at nearest free cells"));
        // NOTE: deliberately NOT re-pinning on Oplus — its reload re-creates pinned
        // shortcuts at desktop default positions and clears the in-folder rows we
        // just restored, duplicating them. The restored rows survive as plain
        // shortcut rows instead.
        if (inserted == toRestore.size()) {
            deleteSnapshot(pkg);
            try {
                JSONObject root = readRoot();
                root.put("lastError", "");
                writeRoot(root);
            } catch (Throwable ignored) {
            }
        } else {
            fail("restore " + pkg + ": kept snapshot for retry ("
                    + (toRestore.size() - inserted) + " row(s) not restored)");
        }
    }

    /** Unpins all system shortcuts of a package (id-scoped rows only). */
    private void unpinPackageShortcuts(String pkg) {
        try {
            Set<String> ids = new HashSet<>();
            List<Row> all = writeTargets().get(0).queryAll();
            for (Row row : all) {
                if (row.itemType != 1 || !rowBelongsToPackage(row, pkg)) {
                    continue;
                }
                Object v = row.values.get("intent");
                if (!(v instanceof String)) {
                    continue;
                }
                Intent parsed = Intent.parseUri((String) v, 0);
                String sid = parsed.getStringExtra("shortcut_id");
                if (sid != null) {
                    ids.add(sid);
                }
            }
            if (ids.isEmpty()) {
                return;
            }
            LauncherApps la = (LauncherApps) app.getSystemService(Context.LAUNCHER_APPS_SERVICE);
            LauncherApps.ShortcutQuery q = new LauncherApps.ShortcutQuery();
            q.setPackage(pkg);
            q.setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED);
            List<ShortcutInfo> pinned = la.getShortcuts(q, android.os.Process.myUserHandle());
            Set<String> pinnedIds = new HashSet<>();
            if (pinned != null) {
                for (ShortcutInfo si : pinned) {
                    if (si != null) {
                        pinnedIds.add(si.getId());
                    }
                }
            }
            ids.retainAll(pinnedIds);
            if (ids.isEmpty()) {
                info("unpin: no pinned system shortcuts for " + pkg + "; skip");
                return;
            }
            Set<String> newPinned = new HashSet<>(pinnedIds);
            newPinned.removeAll(ids);
            la.pinShortcuts(pkg, new ArrayList<>(newPinned), android.os.Process.myUserHandle());
            info("unpinned " + ids.size() + " pinned shortcut(s) of " + pkg
                    + " so the reload will not re-create them");
        } catch (Throwable t) {
            warn("unpin of " + pkg + " failed: " + t);
        }
    }

    /** Re-pins previously unpinned shortcuts of a package after its rows are restored. */
    private void repinPackageShortcuts(String pkg, List<Row> restoredRows) {
        try {
            Set<String> ids = new HashSet<>();
            for (Row row : restoredRows) {
                if (row.itemType != 1) {
                    continue;
                }
                Object v = row.values.get("intent");
                if (!(v instanceof String)) {
                    continue;
                }
                Intent parsed = Intent.parseUri((String) v, 0);
                String sid = parsed.getStringExtra("shortcut_id");
                if (sid != null) {
                    ids.add(sid);
                }
            }
            if (ids.isEmpty()) {
                return;
            }
            LauncherApps la = (LauncherApps) app.getSystemService(Context.LAUNCHER_APPS_SERVICE);
            LauncherApps.ShortcutQuery q = new LauncherApps.ShortcutQuery();
            q.setPackage(pkg);
            q.setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED);
            Set<String> currentPinned = new HashSet<>();
            List<ShortcutInfo> pinned = la.getShortcuts(q, android.os.Process.myUserHandle());
            if (pinned != null) {
                for (ShortcutInfo si : pinned) {
                    if (si != null) {
                        currentPinned.add(si.getId());
                    }
                }
            }
            currentPinned.addAll(ids);
            la.pinShortcuts(pkg, new ArrayList<>(currentPinned), android.os.Process.myUserHandle());
            info("re-pinned " + ids.size() + " shortcut(s) of " + pkg);
        } catch (Throwable t) {
            warn("re-pin of " + pkg + " failed: " + t);
        }
    }

    private long insertRow(Row row, String pkg, Map<Long, Row> current, Occupancy occ,
            Map<Long, Long> idMap, boolean restorePosition) {
        List<FavoritesStore> targets = writeTargets();
        FavoritesStore store = targets.get(0);
        if (row.downgraded) {
            // Flyme's provider mangles plain-shortcut rows on insert (itemType ends
            // up NULL); write them through the direct-db store when available.
            for (FavoritesStore s : targets) {
                if (s instanceof DbStore) {
                    store = s;
                    break;
                }
            }
        }
        long container = row.container;
        int screen = row.screen;
        int cellX = row.cellX;
        int cellY = row.cellY;

        // Resolve container: remap to the re-inserted folder row if it got a new id.
        if (container > 0 && !idMap.containsKey(container)
                && !current.containsKey(container)) {
            warn("container " + container + " missing for row _id=" + row.id
                    + "; placing on desktop");
            container = -100L;
            screen = 0;
            cellX = -1;
            cellY = -1;
        } else if (container > 0 && idMap.containsKey(container)) {
            container = idMap.get(container);
        }

        // Coordinates: special containers (cellX < 0) keep recorded values as-is;
        // otherwise honour the recorded position when free (exp B) or find the
        // nearest free cell (default-position restore).
        if (cellX >= 0 && container != CONTAINER_HOTSEAT) {
            boolean free = occ.isFree(container, screen, cellX, cellY);
            if (restorePosition && free) {
                // keep recorded position
            } else if (!restorePosition || !free) {
                int[] pos = occ.findFree(container, screen, cellX, cellY);
                screen = pos[0];
                cellX = pos[1];
                cellY = pos[2];
            }
        } else if (container == CONTAINER_HOTSEAT) {
            int slot = occ.findHotseatSlot(screen);
            if (slot != screen) {
                info("hotseat slot " + screen + " occupied; moved to slot " + slot);
            }
            screen = slot;
            cellX = row.cellX >= 0 ? row.cellX : 0;
            cellY = 0;
        }

        ContentValues cv = new ContentValues();
        Set<String> columns = store.columns();

        // Folder items are ordered by the rank column on OEM launchers: the Oplus
        // folder layout is rank-driven (stored cells are leftovers and get compacted
        // when a member is removed), so restoring with the recorded rank collides
        // with the shifted members and the item lands one position late. Make room
        // at the recorded rank by shifting same-folder members ranked after it.
        if (container > 0 && row.hasRank && columns.contains("rank")) {
            int shifted = 0;
            for (Map.Entry<Long, Row> e : current.entrySet()) {
                Row m = e.getValue();
                if (m == null || m.container != container || m.id == row.id) {
                    continue;
                }
                if (m.hasRank && m.rank >= row.rank) {
                    ContentValues u = new ContentValues();
                    u.put("rank", m.rank + 1);
                    boolean ok = false;
                    for (FavoritesStore s : targets) {
                        if (s.update(m.id, u)) {
                            ok = true;
                            break;
                        }
                    }
                    if (ok) {
                        shifted++;
                    } else {
                        warn("rank shift for folder member " + m.id + " failed on all stores");
                    }
                }
            }
            if (shifted > 0) {
                info("shifted " + shifted + " member(s) of folder " + container
                        + " to make room at rank " + row.rank);
            }
        }

        for (Map.Entry<String, Object> e : row.values.entrySet()) {
            String col = e.getKey();
            if (!columns.contains(col) || "_id".equals(col)) {
                continue;
            }
            putValue(cv, col, e.getValue());
        }
        cv.put("container", container);
        if (columns.contains("screen")) {
            cv.put("screen", screen);
        }
        if (columns.contains("cellX") && cellX >= 0) {
            cv.put("cellX", cellX);
        }
        if (columns.contains("cellY") && cellY >= 0) {
            cv.put("cellY", cellY);
        }

        // Prefer the recorded _id (keeps folder references intact); retry without
        // it when the id is taken (races with launcher-side writes). Every write
        // target is tried in order before giving up.
        List<FavoritesStore> insertTargets = targets;
        if (row.downgraded) {
            // Flyme's provider mangles plain-shortcut rows on insert (itemType ends
            // up NULL even when the value is supplied); write them through the
            // direct-db store first when available.
            for (int i = 0; i < targets.size(); i++) {
                if (targets.get(i) instanceof DbStore) {
                    insertTargets = new ArrayList<>(targets);
                    FavoritesStore db = insertTargets.remove(i);
                    insertTargets.add(0, db);
                    break;
                }
            }
        }
        long newId = -1;
        if (!current.containsKey(row.id)) {
            cv.put("_id", row.id);
            for (FavoritesStore s : insertTargets) {
                newId = s.insert(cv);
                if (newId >= 0) {
                    info("insert with explicit _id succeeded via " + s.describe());
                    break;
                }
            }
        }
        if (newId < 0) {
            cv.remove("_id");
            for (FavoritesStore s : insertTargets) {
                newId = s.insert(cv);
                if (newId >= 0) {
                    info("insert succeeded via " + s.describe());
                    break;
                }
            }
        }
        if (newId >= 0 && row.downgraded) {
            // Re-assert the plain-shortcut type after insert: some OEM skins mangle
            // the itemType on insert (it ends up NULL), which makes the row unloadable.
            ContentValues fix = new ContentValues();
            fix.put("itemType", 1);
            for (FavoritesStore s : insertTargets) {
                if (s.update(newId, fix)) {
                    info("re-asserted itemType=1 on downgraded row " + newId
                            + " via " + s.describe());
                    break;
                }
            }
        }
        if (newId < 0) {
            throw new IllegalStateException("insert returned no row id");
        }
        if (newId != row.id) {
            idMap.put(row.id, newId);
        }
        current.put(newId, null);
        occ.addRow(container, screen, cellX, cellY, row.spanX <= 0 ? 1 : row.spanX,
                row.spanY <= 0 ? 1 : row.spanY, row.itemType);
        info("restored row _id=" + row.id + " -> newId=" + newId + " itemType=" + row.itemType
                + " container=" + container + " screen=" + screen + " cell=(" + cellX + "," + cellY + ")");
        return newId;
    }

    // ------------------------------------------------------------------
    // Row model + package matching
    // ------------------------------------------------------------------

    static final class Row {
        long id;
        int itemType;
        long container;
        int screen;
        int cellX;
        int cellY;
        int spanX = 1;
        int spanY = 1;
        int rank;
        boolean hasRank;
        String appWidgetProvider;
        String iconPackage;
        /** Set when a DEEP_SHORTCUT row was downgraded to a plain SHORTCUT row. */
        boolean downgraded;
        final Map<String, Object> values = new HashMap<>();
    }

    private static Row rowFromCursor(Cursor c) {
        Row row = new Row();
        for (int i = 0; i < c.getColumnCount(); i++) {
            String col = c.getColumnName(i);
            Object value;
            switch (c.getType(i)) {
                case Cursor.FIELD_TYPE_INTEGER:
                    value = c.getLong(i);
                    break;
                case Cursor.FIELD_TYPE_FLOAT:
                    value = c.getDouble(i);
                    break;
                case Cursor.FIELD_TYPE_STRING:
                    value = c.getString(i);
                    break;
                case Cursor.FIELD_TYPE_BLOB:
                    value = c.getBlob(i);
                    break;
                default:
                    continue; // NULL
            }
            row.values.put(col, value);
        }
        applyDerived(row);
        return row;
    }

    private static void applyDerived(Row row) {
        Object v;
        row.id = asLong(row.values.get("_id"), 0L);
        row.itemType = (int) asLong(row.values.get("itemType"), 0L);
        row.container = asLong(row.values.get("container"), -100L);
        row.screen = (int) asLong(row.values.get("screen"), 0L);
        row.cellX = (int) asLong(row.values.get("cellX"), 0L);
        row.cellY = (int) asLong(row.values.get("cellY"), 0L);
        row.spanX = Math.max(1, (int) asLong(row.values.get("spanX"), 1L));
        row.spanY = Math.max(1, (int) asLong(row.values.get("spanY"), 1L));
        row.hasRank = row.values.containsKey("rank");
        row.rank = (int) asLong(row.values.get("rank"), 0L);
        v = row.values.get("appWidgetProvider");
        row.appWidgetProvider = v instanceof String ? (String) v : null;
        v = row.values.get("iconPackage");
        row.iconPackage = v instanceof String ? (String) v : null;
    }

    private static long asLong(Object v, long def) {
        if (v instanceof Long) {
            return (Long) v;
        }
        if (v instanceof Double) {
            return (long) (double) (Double) v;
        }
        if (v instanceof String) {
            try {
                return Long.parseLong((String) v);
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    /**
     * Returns true when the row holding the snapshot's _id is still "the same
     * row". Folder rows are matched by id alone (they belong to no package, so
     * the old package-only check wrongly flagged living folders as missing and
     * duplicated them). Package rows must belong to the package and carry the
     * same intent, so an id reused by another app's icon is re-inserted with a
     * fresh id instead of being skipped.
     */
    private static boolean rowStillSame(Row existing, Row snapshot, String pkg) {
        if (snapshot.itemType == 2) {
            return existing.itemType == 2;
        }
        return rowBelongsToPackage(existing, pkg)
                && String.valueOf(existing.values.get("intent"))
                        .equals(String.valueOf(snapshot.values.get("intent")));
    }

    private static boolean rowBelongsToPackage(Row row, String pkg) {
        if (pkg == null) {
            return false;
        }
        if (row.appWidgetProvider != null
                && (row.appWidgetProvider.equals(pkg) || row.appWidgetProvider.startsWith(pkg + "/"))) {
            return true;
        }
        if (pkg.equals(row.iconPackage)) {
            return true;
        }
        Object v = row.values.get("intent");
        if (!(v instanceof String)) {
            return false;
        }
        String intent = (String) v;
        try {
            Intent parsed = Intent.parseUri(intent, 0);
            if (parsed.getComponent() != null
                    && pkg.equals(parsed.getComponent().getPackageName())) {
                return true;
            }
            if (pkg.equals(parsed.getPackage())) {
                return true;
            }
        } catch (Throwable t) {
            // Unparseable intent: do not match (conservative).
        }
        return false;
    }

    /** Collects ancestor folder rows for the given rows (folder chains up to the root). */
    private static List<Row> containerChain(List<Row> all, List<Row> matched) {
        Map<Long, Row> byId = new HashMap<>();
        for (Row row : all) {
            byId.put(row.id, row);
        }
        Map<Long, Row> chain = new TreeMap<>();
        Set<Long> visited = new HashSet<>();
        for (Row row : matched) {
            long container = row.container;
            while (container > 0 && visited.add(container)) {
                Row parent = byId.get(container);
                if (parent == null) {
                    break;
                }
                chain.put(parent.id, parent);
                container = parent.container;
            }
        }
        return new ArrayList<>(chain.values());
    }

    // ------------------------------------------------------------------
    // Snapshot storage: LSPosed remote file + launcher-private fallback.
    // Remote preferences are READ-ONLY inside the hooked process, so all
    // persistence happens through files. The remote file uses a length
    // prefixed envelope ("v1|<len>|<json>") because the returned descriptor
    // may not truncate on write; trailing bytes are ignored when reading.
    // ------------------------------------------------------------------

    private File privateSnapFile() {
        return new File(app.getFilesDir(), "hideicon_snapshots.json");
    }

    /** Package names that currently have a persisted hide-snapshot. */
    /**
     * True when the package still has app-icon rows in favorites even though the
     * hide path marked it active — used by startup reconciliation to detect a
     * deletion that was lost across launcher restarts.
     */
    public synchronized boolean hasIconRows(String pkg) {
        try {
            List<FavoritesStore> targets = writeTargets();
            if (targets.isEmpty()) {
                warn("hasIconRows(" + pkg + "): no favorites store resolved");
                return false;
            }
            FavoritesStore store = targets.get(0);
            for (Row row : store.queryAll()) {
                if (row.itemType == 0 && rowBelongsToPackage(row, pkg)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            warn("hasIconRows(" + pkg + ") failed: " + t);
            return false;
        }
    }

    public synchronized Set<String> listSnapshotPackages() {
        Set<String> out = new HashSet<>();
        try {
            JSONObject snaps = readRoot().optJSONObject("snaps");
            if (snaps != null) {
                Iterator<String> it = snaps.keys();
                while (it.hasNext()) {
                    out.add(it.next());
                }
            }
        } catch (Throwable t) {
            warn("listSnapshotPackages failed: " + t);
        }
        return out;
    }

    /**
     * Rate-limits reconcile-driven launcher restarts: allows at most 3 within a
     * 60-second window (elapsedRealtime survives process restarts). Fails closed
     * so a persistent op failure can never turn into an unbounded kill loop.
     */
    public synchronized boolean allowReconcileRestart() {
        try {
            JSONObject root = readRoot();
            long now = android.os.SystemClock.elapsedRealtime();
            JSONArray recent = root.optJSONArray("rr");
            java.util.List<Long> kept = new ArrayList<>();
            if (recent != null) {
                for (int i = 0; i < recent.length(); i++) {
                    long ts = recent.optLong(i);
                    if (ts > 0 && now - ts < 60000L) {
                        kept.add(ts);
                    }
                }
            }
            if (kept.size() >= 3) {
                warn("reconcile restart limit reached (" + kept.size() + "/3 in 60s); skip");
                return false;
            }
            kept.add(now);
            JSONArray outArr = new JSONArray();
            for (long ts : kept) {
                outArr.put(ts);
            }
            root.put("rr", outArr);
            writeRoot(root);
            return true;
        } catch (Throwable t) {
            warn("allowReconcileRestart check failed: " + t);
            return false;
        }
    }

    /** Loads the persisted A-active packages (at launcher start and after ops). */
    public synchronized Set<String> loadAActive() {
        Set<String> out = new HashSet<>();
        try {
            JSONArray a = readRoot().optJSONArray("aActive");
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    String v = a.optString(i);
                    if (!v.isEmpty()) {
                        out.add(v);
                    }
                }
            }
        } catch (Throwable t) {
            warn("loadAActive failed: " + t);
        }
        return out;
    }

    private static boolean jsonHas(JSONArray a, String v) {
        for (int i = 0; i < a.length(); i++) {
            if (v.equals(a.optString(i))) {
                return true;
            }
        }
        return false;
    }

    private JSONObject readRoot() {
        // The launcher-private file is authoritative whenever it holds data: the
        // remote file may only contain a stale app-side bootstrap on builds where
        // the hooked side cannot write it.
        byte[] raw = readBytes(false);
        if ((raw == null || raw.length == 0) && !remoteWriteBroken) {
            raw = readBytes(true);
        }
        if (raw == null || raw.length == 0) {
            return new JSONObject();
        }
        try {
            String s = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
            if (!s.startsWith(SNAP_ENVELOPE_PREFIX)) {
                return new JSONObject();
            }
            int sep = s.indexOf('|', SNAP_ENVELOPE_PREFIX.length());
            if (sep < 0) {
                return new JSONObject();
            }
            int len = Integer.parseInt(s.substring(SNAP_ENVELOPE_PREFIX.length(), sep));
            int start = sep + 1;
            int end = Math.min(start + len, s.length());
            return new JSONObject(s.substring(start, end));
        } catch (Throwable t) {
            warn("snapshot file parse failed: " + t);
            return new JSONObject();
        }
    }

    private byte[] readBytes(boolean remoteFile) {
        InputStream in = null;
        try {
            if (remoteFile) {
                ParcelFileDescriptor pfd = opener.open(SNAP_REMOTE_FILE);
                if (pfd == null) {
                    return null;
                }
                in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
            } else {
                File f = privateSnapFile();
                if (!f.isFile()) {
                    return null;
                }
                in = new FileInputStream(f);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            byte[] data = out.toByteArray();
            return data.length == 0 ? null : data;
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private boolean writeRoot(JSONObject root) {
        String json = root.toString();
        String envelope = SNAP_ENVELOPE_PREFIX + json.length() + "|" + json;
        byte[] data = envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (!remoteWriteBroken) {
            try {
                ParcelFileDescriptor pfd = opener.open(SNAP_REMOTE_FILE);
                if (pfd != null) {
                    try {
                        ParcelFileDescriptor.AutoCloseOutputStream out =
                                new ParcelFileDescriptor.AutoCloseOutputStream(pfd);
                        out.write(data);
                        out.flush();
                        out.close();
                        return true;
                    } catch (Throwable t) {
                        // Some LSPosed builds hand the hooked side a read-only
                        // descriptor (EBADF on write): switch to private storage
                        // permanently for this process.
                        remoteWriteBroken = true;
                        warn("remote snapshot write failed (" + t
                                + "); switching to launcher-private storage for this session");
                    }
                } else {
                    remoteWriteBroken = true;
                    warn("openRemoteFile unavailable; switching to launcher-private storage "
                            + "for this session");
                }
            } catch (Throwable t) {
                remoteWriteBroken = true;
                warn("remote snapshot open failed (" + t
                        + "); switching to launcher-private storage for this session");
            }
        }
        try {
            FileOutputStream out = new FileOutputStream(privateSnapFile()); // truncates
            out.write(data);
            out.flush();
            out.close();
            return true;
        } catch (Throwable t) {
            warn("private snapshot write failed: " + t);
            return false;
        }
    }

    private JSONObject readAllSnapshots() {
        JSONObject snaps = readRoot().optJSONObject("snaps");
        return snaps != null ? snaps : new JSONObject();
    }

    private boolean writeSnapshot(String pkg, List<Row> rows) {
        try {
            JSONObject root = readRoot();
            JSONObject snaps = root.optJSONObject("snaps");
            if (snaps == null) {
                snaps = new JSONObject();
            }
            JSONObject existing = snaps.optJSONObject(pkg);
            if (rows.isEmpty() && existing != null
                    && existing.optJSONArray("rows") != null
                    && existing.optJSONArray("rows").length() > 0) {
                warn("hide " + pkg + ": captured 0 rows but a non-empty snapshot exists; keeping it");
                return true;
            }
            JSONObject entry = new JSONObject();
            entry.put("time", System.currentTimeMillis());
            JSONArray arr = new JSONArray();
            for (Row row : rows) {
                JSONObject o = new JSONObject();
                for (Map.Entry<String, Object> e : row.values.entrySet()) {
                    Object v = e.getValue();
                    if (v instanceof byte[]) {
                        o.put(e.getKey(), Base64.encodeToString((byte[]) v, Base64.NO_WRAP));
                    } else if (v instanceof Long) {
                        o.put(e.getKey(), (long) v);
                    } else if (v instanceof Double) {
                        o.put(e.getKey(), (double) v);
                    } else if (v != null) {
                        o.put(e.getKey(), v.toString());
                    }
                }
                arr.put(o);
            }
            entry.put("rows", arr);
            snaps.put(pkg, entry);
            root.put("snaps", snaps);
            return writeRoot(root);
        } catch (Throwable t) {
            fail("snapshot write for " + pkg + " failed: " + t);
            return false;
        }
    }

    private JSONObject readSnapshot(String pkg) {
        try {
            return readAllSnapshots().optJSONObject(pkg);
        } catch (Throwable t) {
            return null;
        }
    }

    private void deleteSnapshot(String pkg) {
        try {
            JSONObject root = readRoot();
            JSONObject snaps = root.optJSONObject("snaps");
            if (snaps != null && snaps.has(pkg)) {
                snaps.remove(pkg);
                root.put("snaps", snaps);
                writeRoot(root);
            }
        } catch (Throwable t) {
            warn("snapshot cleanup for " + pkg + " failed: " + t);
        }
    }

    /** Removes one package's snapshot without touching the A-active state (UI action). */
    public synchronized void clearSnapshot(String pkg) {
        deleteSnapshot(pkg);
        info("snapshot cleared for " + pkg);
    }

    /** Returns snapshot package names with row counts for UI display. */
    public synchronized Map<String, Integer> listSnapshots() {
        Map<String, Integer> out = new TreeMap<>();
        JSONObject all = readAllSnapshots();
        for (Iterator<String> it = all.keys(); it.hasNext(); ) {
            String pkg = it.next();
            JSONObject entry = all.optJSONObject(pkg);
            int n = entry != null && entry.optJSONArray("rows") != null
                    ? entry.optJSONArray("rows").length() : 0;
            out.put(pkg, n);
        }
        return out;
    }

    private static List<Row> decodeRows(JSONArray arr) {
        List<Row> out = new ArrayList<>();
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            Row row = new Row();
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String col = it.next();
                Object v = o.opt(col);
                if (v == null) {
                    continue;
                }
                if (BLOB_COLUMNS.contains(col)) {
                    try {
                        row.values.put(col, Base64.decode((String) v, Base64.NO_WRAP));
                    } catch (Throwable ignored) {
                    }
                } else if (v instanceof Integer) {
                    row.values.put(col, (long) (int) v);
                } else if (v instanceof Long) {
                    row.values.put(col, v);
                } else if (v instanceof Double) {
                    row.values.put(col, v);
                } else {
                    row.values.put(col, v.toString());
                }
            }
            applyDerived(row);
            out.add(row);
        }
        return out;
    }

    /** True when a type=6 re-insert for this package is awaiting reload validation. */
    public synchronized boolean isDsPending(String pkg) {
        try {
            JSONObject pending = readRoot().optJSONObject("dsPending");
            return pending != null && pending.has(pkg);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Startup reconciliation for DEEP_SHORTCUT rows: when rows we re-inserted as
     * itemType=6 got dropped by the launcher during the next reload (checked via
     * the dsPending registry), mark the package as ds-fail and re-insert them as
     * plain SHORTCUT rows so the user at least keeps a working launcher icon.
     */
    public synchronized void reconcileDeepShortcuts() {
        try {
            if (!resolveStore()) {
                info("ds reconcile: no favorites store; skip");
                return;
            }
            JSONObject root = readRoot();
            JSONObject pending = root.optJSONObject("dsPending");
            info("ds reconcile: pending=" + (pending == null ? "null"
                    : String.valueOf(pending.length()))
                    + " targets=" + writeTargets().size());
            if (pending == null || pending.length() == 0) {
                return;
            }
            List<FavoritesStore> targets = writeTargets();
            if (targets.isEmpty()) {
                return;
            }
            Map<Long, Row> current = new HashMap<>();
            for (Row row : targets.get(0).queryAll()) {
                current.put(row.id, row);
            }
            List<String> doneKeys = new ArrayList<>();
            JSONArray fail = root.optJSONArray("dsFail");
            boolean failChanged = false;
            Iterator<String> keys = pending.keys();
            while (keys.hasNext()) {
                String pkg = keys.next();
                JSONArray rows = pending.optJSONArray(pkg);
                if (rows == null) {
                    doneKeys.add(pkg);
                    continue;
                }
                List<Row> snapRows = decodeRows(rows);
                List<Row> missing = new ArrayList<>();
                for (Row r : snapRows) {
                    if (!current.containsKey(r.id)) {
                        missing.add(r);
                    }
                }
                doneKeys.add(pkg);
                if (missing.isEmpty()) {
                    continue; // rows survived the reload: deep shortcuts work here
                }
                if (fail == null) {
                    fail = new JSONArray();
                }
                fail.put(pkg);
                failChanged = true;
                // direct-db store first: Flyme's provider mangles plain-shortcut rows
                List<FavoritesStore> insertTargets = new ArrayList<>(targets);
                for (int i = 0; i < insertTargets.size(); i++) {
                    if (insertTargets.get(i) instanceof DbStore) {
                        FavoritesStore db = insertTargets.remove(i);
                        insertTargets.add(0, db);
                        break;
                    }
                }
                int reinserted = 0;
                for (Row row : missing) {
                    row.itemType = 1;
                    row.values.put("itemType", 1);
                    row.downgraded = true;
                    try {
                        ContentValues cv = new ContentValues();
                        cv.put("itemType", 1);
                        cv.put("container", row.container);
                        if (row.screen >= 0) {
                            cv.put("screen", row.screen);
                        }
                        if (row.cellX >= 0) {
                            cv.put("cellX", row.cellX);
                        }
                        if (row.cellY >= 0) {
                            cv.put("cellY", row.cellY);
                        }
                        for (Map.Entry<String, Object> e : row.values.entrySet()) {
                            if ("_id".equals(e.getKey()) || "itemType".equals(e.getKey())
                                    || "container".equals(e.getKey())
                                    || "screen".equals(e.getKey())
                                    || "cellX".equals(e.getKey())
                                    || "cellY".equals(e.getKey())) {
                                continue;
                            }
                            putValue(cv, e.getKey(), e.getValue());
                        }
                        long newId = -1;
                        cv.put("_id", row.id);
                        for (FavoritesStore s : insertTargets) {
                            newId = s.insert(cv);
                            if (newId >= 0) {
                                info("ds reconcile: explicit _id " + newId
                                        + " via " + s.describe());
                                break;
                            }
                        }
                        if (newId < 0) {
                            cv.remove("_id");
                            for (FavoritesStore s : insertTargets) {
                                newId = s.insert(cv);
                                if (newId >= 0) {
                                    break;
                                }
                            }
                        }
                        if (newId >= 0) {
                            reinserted++;
                        }
                    } catch (Throwable t) {
                        warn("ds reconcile re-insert for " + pkg + " row " + row.id
                                + " failed: " + t);
                    }
                }
                info("reconcile ds: " + pkg + " lost " + missing.size()
                        + " deep shortcut row(s) on reload; re-inserted " + reinserted
                        + " as plain shortcuts");
            }
            for (String k : doneKeys) {
                pending.remove(k);
            }
            if (failChanged) {
                root.put("dsFail", fail);
            }
            if (!doneKeys.isEmpty() || failChanged) {
                writeRoot(root);
            }
        } catch (Throwable t) {
            warn("reconcileDeepShortcuts failed: " + t);
        }
    }

    /** Serializes a row into the snapshot JSON form used by writeSnapshot. */
    private static JSONObject rowToSnapshot(Row row) throws org.json.JSONException {
        JSONObject o = new JSONObject();
        for (Map.Entry<String, Object> e : row.values.entrySet()) {
            Object v = e.getValue();
            if (v instanceof byte[]) {
                o.put(e.getKey(), Base64.encodeToString((byte[]) v, Base64.NO_WRAP));
            } else if (v instanceof Long) {
                o.put(e.getKey(), (long) v);
            } else if (v instanceof Double) {
                o.put(e.getKey(), (double) v);
            } else if (v != null) {
                o.put(e.getKey(), v.toString());
            }
        }
        return o;
    }

    private static Set<String> jsonArrayToSet(JSONArray a) {
        Set<String> out = new HashSet<>();
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                String v = a.optString(i, null);
                if (v != null) {
                    out.add(v);
                }
            }
        }
        return out;
    }

    private static void putValue(ContentValues cv, String col, Object v) {
        if (v instanceof byte[]) {
            cv.put(col, (byte[]) v);
        } else if (v instanceof Long) {
            cv.put(col, (long) v);
        } else if (v instanceof Integer) {
            cv.put(col, (Integer) v);
        } else if (v instanceof Double) {
            cv.put(col, (double) v);
        } else if (v instanceof String) {
            cv.put(col, (String) v);
        }
    }

    // ------------------------------------------------------------------
    // Store discovery: providers first (query store + write fallbacks), then
    // direct DBs whose tables look like favorites by schema (covers OEM stores
    // such as Oplus singledesktopitems, and Flyme's oddly named favorites DB).
    // ------------------------------------------------------------------

    private final List<FavoritesStore> extraWriteStores = new ArrayList<>();
    private FavoritesStore queryStore;

    /** All stores usable for writes, query store first. */
    private List<FavoritesStore> writeTargets() {
        // Choke point: callers may run before any op triggered lazy store
        // resolution (e.g. startup reconcile) — resolve here so the list is
        // never silently empty.
        resolveStore();
        List<FavoritesStore> out = new ArrayList<>();
        if (queryStore != null) {
            out.add(queryStore);
        }
        out.addAll(extraWriteStores);
        return out;
    }

    private boolean resolveStore() {
        if (resolved) {
            return queryStore != null || !extraWriteStores.isEmpty();
        }
        resolved = true;
        try {
            int providerRows = -1;
            PackageManager pm = app.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(app.getPackageName(), PackageManager.GET_PROVIDERS);
            if (pi != null && pi.providers != null) {
                for (ProviderInfo p : pi.providers) {
                    if (p.authority == null) {
                        continue;
                    }
                    try {
                        ProviderStore candidate = new ProviderStore(app, p.authority);
                        candidate.queryAll(); // probe
                        if (candidate.lastCount <= 0 || !candidate.looksLikeFavorites()) {
                            continue;
                        }
                        if (queryStore == null) {
                            queryStore = candidate;
                            providerRows = candidate.lastCount;
                            info("favorites store [primary/query]: provider " + p.authority
                                    + " (" + providerRows + " rows)");
                        } else {
                            extraWriteStores.add(candidate);
                            info("favorites store [write fallback]: provider " + p.authority
                                    + " (" + candidate.lastCount + " rows)");
                        }
                    } catch (Throwable t) {
                        // not a favorites provider
                    }
                }
            }

            List<DbCandidate> dbCandidates = new ArrayList<>();
            File dbDir = new File(app.getApplicationInfo().dataDir, "databases");
            File[] files = dbDir.isDirectory() ? dbDir.listFiles() : null;
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile()) {
                        continue;
                    }
                    dbCandidates.addAll(probeFavoritesTables(f, providerRows));
                }
                Collections.sort(dbCandidates, (a, b) -> Long.compare(a.score, b.score));
            }
            if (!dbCandidates.isEmpty()) {
                DbCandidate best = dbCandidates.remove(0);
                try {
                    DbStore store = new DbStore(best.file, best.table);
                    extraWriteStores.add(store);
                    info("favorites store [db fallback]: " + best.file.getName() + "/" + best.table
                            + " (" + best.count + " rows); "
                            + dbCandidates.size() + " other candidate(s) skipped");
                } catch (Throwable t) {
                    warn("direct db open failed for " + best.file.getName() + "/" + best.table
                            + ": " + t);
                }
            }

            if (queryStore == null && !extraWriteStores.isEmpty()) {
                queryStore = extraWriteStores.remove(0);
                info("favorites store [primary/query]: " + queryStore.describe());
            }
            if (queryStore == null) {
                warn("no favorites store available; experimental ops disabled (legacy behavior)");
                return false;
            }
            return true;
        } catch (Throwable t) {
            fail("store discovery failed: " + t);
            return false;
        }
    }

    /** Columns a favorites-like table must have for row surgery. */
    private static final Set<String> REQUIRED_COLUMNS = new HashSet<>(Arrays.asList(
            "_id", "itemType", "container", "screen", "cellX", "cellY", "spanX", "spanY", "intent"));

    private static final class DbCandidate {
        final File file;
        final String table;
        final long count;
        final long score;

        DbCandidate(File file, String table, long count, long score) {
            this.file = file;
            this.table = table;
            this.count = count;
            this.score = score;
        }
    }

    /** Opens the database read-only and finds favorites-like tables with rows. */
    private List<DbCandidate> probeFavoritesTables(File f, int providerRows) {
        List<DbCandidate> out = new ArrayList<>();
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(f.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            List<String> tables = new ArrayList<>();
            Cursor c = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
            try {
                while (c.moveToNext()) {
                    tables.add(c.getString(0));
                }
            } finally {
                c.close();
            }
            for (String table : tables) {
                if (table.startsWith("sqlite_") || "android_metadata".equals(table)) {
                    continue;
                }
                try {
                    Set<String> cols = new HashSet<>();
                    Cursor ci = db.rawQuery("PRAGMA table_info('" + table + "')", null);
                    try {
                        while (ci.moveToNext()) {
                            cols.add(ci.getString(1));
                        }
                    } finally {
                        ci.close();
                    }
                    if (!cols.containsAll(REQUIRED_COLUMNS)) {
                        continue;
                    }
                    Cursor cc = db.rawQuery("SELECT COUNT(*) FROM \"" + table + "\"", null);
                    long n = cc.moveToFirst() ? cc.getLong(0) : -1;
                    cc.close();
                    if (n <= 0) {
                        continue;
                    }
                    long score = providerRows >= 0
                            ? Math.abs(n - providerRows)
                            : Long.MAX_VALUE - f.lastModified();
                    out.add(new DbCandidate(f, table, n, score));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            return out;
        } finally {
            if (db != null) {
                db.close();
            }
        }
        return out;
    }

    private interface FavoritesStore {
        Set<String> columns();

        String describe();

        List<Row> queryAll();

        /** @return new row id, or -1 on failure. */
        long insert(ContentValues cv);

        boolean deleteByIds(List<Long> ids);

        /** Updates columns of one row; false when the store refuses the write. */
        boolean update(long id, ContentValues cv);
    }

    private final class ProviderStore implements FavoritesStore {
        private final ContentResolver resolver = app.getContentResolver();
        private final Uri base;
        private final Set<String> cols;
        int lastCount;

        ProviderStore(Context context, String authority) {
            this.base = Uri.parse("content://" + authority + "/favorites");
            Set<String> probe = null;
            Cursor c = null;
            try {
                c = context.getContentResolver().query(base, null, null, null, null);
                if (c == null) {
                    throw new IllegalStateException("null cursor");
                }
                probe = new HashSet<>(Arrays.asList(c.getColumnNames()));
                lastCount = c.getCount();
            } finally {
                if (c != null) {
                    c.close();
                }
            }
            this.cols = probe;
        }

        boolean looksLikeFavorites() {
            return cols != null && cols.containsAll(REQUIRED_COLUMNS);
        }

        @Override
        public String describe() {
            return "provider " + base.getAuthority();
        }

        @Override
        public Set<String> columns() {
            return cols;
        }

        @Override
        public List<Row> queryAll() {
            Cursor c = null;
            try {
                c = resolver.query(base, null, null, null, null);
                if (c == null) {
                    throw new IllegalStateException("null cursor");
                }
                lastCount = c.getCount();
                List<Row> out = new ArrayList<>(c.getCount());
                while (c.moveToNext()) {
                    out.add(rowFromCursor(c));
                }
                return out;
            } finally {
                if (c != null) {
                    c.close();
                }
            }
        }

        @Override
        public long insert(ContentValues cv) {
            try {
                Uri uri = resolver.insert(base, cv);
                if (uri == null || uri.getLastPathSegment() == null) {
                    return -1;
                }
                return Long.parseLong(uri.getLastPathSegment());
            } catch (Throwable t) {
                warn("provider insert failed: " + t);
                return -1;
            }
        }

        @Override
        public boolean update(long id, ContentValues cv) {
            try {
                int n = resolver.update(base, cv, "_id=" + id, null);
                if (n != 1) {
                    info(describe() + " update of " + id + " returned " + n);
                }
                return n == 1;
            } catch (Throwable t) {
                warn(describe() + " update failed: " + t);
                return false;
            }
        }

        @Override
        public boolean deleteByIds(List<Long> ids) {
            if (ids.isEmpty()) {
                return true;
            }
            try {
                StringBuilder where = new StringBuilder("_id IN (");
                String[] args = new String[ids.size()];
                for (int i = 0; i < ids.size(); i++) {
                    if (i > 0) {
                        where.append(',');
                    }
                    where.append('?');
                    args[i] = String.valueOf(ids.get(i));
                }
                where.append(')');
                int n = resolver.delete(base, where.toString(), args);
                info(describe() + " bulk delete returned " + n + "/" + ids.size());
                if (n == ids.size()) {
                    return true;
                }
            } catch (Throwable t) {
                warn(describe() + " bulk delete failed: " + t);
            }
            try {
                int done = 0;
                for (Long id : ids) {
                    int r = resolver.delete(Uri.withAppendedPath(base, String.valueOf(id)),
                            null, null);
                    info(describe() + " delete by id " + id + " returned " + r);
                    done += r;
                }
                return done == ids.size();
            } catch (Throwable t) {
                warn(describe() + " per-id delete failed: " + t);
                return false;
            }
        }
    }

    private final class DbStore implements FavoritesStore {
        private final SQLiteDatabase db;
        private final Set<String> cols;
        private final String table;
        private final String describe;
        int lastCount;

        DbStore(File file, String table) {
            this.db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE);
            this.table = table;
            this.describe = "db " + file.getName() + "/" + table;
            List<String> names = new ArrayList<>();
            Cursor c = db.rawQuery("PRAGMA table_info('" + table + "')", null);
            try {
                while (c.moveToNext()) {
                    names.add(c.getString(1));
                }
            } finally {
                c.close();
            }
            this.cols = new HashSet<>(names);
        }

        @Override
        public String describe() {
            return describe;
        }

        @Override
        public Set<String> columns() {
            return cols;
        }

        @Override
        public List<Row> queryAll() {
            Cursor c = null;
            try {
                c = db.rawQuery("SELECT * FROM \"" + table + "\"", null);
                List<Row> out = new ArrayList<>(c.getCount());
                while (c.moveToNext()) {
                    out.add(rowFromCursor(c));
                }
                return out;
            } catch (Throwable t) {
                if (t instanceof android.database.sqlite.SQLiteException
                        && String.valueOf(t.getMessage()).contains("no such table")) {
                    return null; // not a favorites database
                }
                throw t;
            } finally {
                if (c != null) {
                    c.close();
                }
            }
        }

        @Override
        public long insert(ContentValues cv) {
            try {
                return db.insertWithOnConflict("\"" + table + "\"", null, cv,
                        SQLiteDatabase.CONFLICT_NONE);
            } catch (Throwable t) {
                warn("db insert failed: " + t);
                return -1;
            }
        }

        @Override
        public boolean update(long id, ContentValues cv) {
            try {
                int n = db.update("\"" + table + "\"", cv, "_id=" + id, null);
                if (n != 1) {
                    info(describe() + " update of " + id + " returned " + n);
                }
                return n == 1;
            } catch (Throwable t) {
                warn(describe() + " update failed: " + t);
                return false;
            }
        }

        @Override
        public boolean deleteByIds(List<Long> ids) {
            if (ids.isEmpty()) {
                return true;
            }
            try {
                StringBuilder where = new StringBuilder("_id IN (");
                String[] args = new String[ids.size()];
                for (int i = 0; i < ids.size(); i++) {
                    if (i > 0) {
                        where.append(',');
                    }
                    where.append('?');
                    args[i] = String.valueOf(ids.get(i));
                }
                where.append(')');
                int n = db.delete("\"" + table + "\"", where.toString(), args);
                info(describe() + " delete returned " + n + "/" + ids.size());
                return n == ids.size();
            } catch (Throwable t) {
                warn("db delete failed: " + t);
                return false;
            }
        }
    }

    // ------------------------------------------------------------------
    // Placement engine
    // ------------------------------------------------------------------

    /**
     * Tracks occupied cells per (container, screen) and infers per-container grid
     * extents from existing rows. Special containers with negative coordinates are
     * left untouched by the caller; the hotseat is handled slot-wise.
     */
    private static final class Occupancy {
        private final Map<Long, Map<Integer, boolean[][]>> cells = new HashMap<>();
        private final Map<Long, int[]> dims = new HashMap<>(); // {cols, rows}
        private final Set<Integer> hotseatSlots = new HashSet<>();
        private final Map<Long, Set<Integer>> screensByContainer = new HashMap<>();

        static Occupancy fromRows(List<Row> rows) {
            Occupancy occ = new Occupancy();
            for (Row row : rows) {
                occ.addRow(row.container, row.screen, row.cellX, row.cellY, row.spanX, row.spanY,
                        row.itemType);
            }
            return occ;
        }

        void addRow(long container, int screen, int cellX, int cellY, int spanX, int spanY,
                int itemType) {
            if (container == CONTAINER_HOTSEAT) {
                hotseatSlots.add(screen);
                screensByContainer.computeIfAbsent(container, k -> new HashSet<>()).add(screen);
                return;
            }
            if (cellX < 0 || cellY < 0) {
                return; // special containers with synthetic coordinates
            }
            int[] d = dims.computeIfAbsent(container, k -> new int[]{0, 0});
            d[0] = Math.max(d[0], cellX + spanX);
            d[1] = Math.max(d[1], cellY + spanY);
            boolean[][] grid = gridFor(container, screen, cellX + spanX, cellY + spanY);
            mark(grid, cellX, cellY, spanX, spanY, true);
            screensByContainer.computeIfAbsent(container, k -> new HashSet<>()).add(screen);
        }

        private boolean[][] gridFor(long container, int screen, int needX, int needY) {
            Map<Integer, boolean[][]> byScreen =
                    cells.computeIfAbsent(container, k -> new HashMap<>());
            boolean[][] grid = byScreen.get(screen);
            if (grid == null || grid.length < needY || grid[0].length < needX) {
                grid = new boolean[Math.max(32, needY)][Math.max(32, needX)];
                byScreen.put(screen, grid);
            }
            return grid;
        }

        private static void mark(boolean[][] grid, int cellX, int cellY, int spanX, int spanY,
                boolean value) {
            for (int y = cellY; y < cellY + spanY; y++) {
                for (int x = cellX; x < cellX + spanX; x++) {
                    if (y >= 0 && y < grid.length && x >= 0 && x < grid[0].length) {
                        grid[y][x] = value;
                    }
                }
            }
        }

        private static boolean areaFree(boolean[][] grid, int cellX, int cellY, int spanX,
                int spanY) {
            for (int y = cellY; y < cellY + spanY; y++) {
                for (int x = cellX; x < cellX + spanX; x++) {
                    if (y < 0 || y >= grid.length || x < 0 || x >= grid[0].length
                            || grid[y][x]) {
                        return false;
                    }
                }
            }
            return true;
        }

        boolean isFree(long container, int screen, int cellX, int cellY) {
            if (container == CONTAINER_HOTSEAT) {
                return !hotseatSlots.contains(screen);
            }
            boolean[][] grid = cells.get(container) == null
                    ? null : cells.get(container).get(screen);
            if (grid == null) {
                return true;
            }
            return areaFree(grid, cellX, cellY, 1, 1);
        }

        /** Scans slots of the hotseat for the nearest free one, appending if full. */
        int findHotseatSlot(int preferred) {
            int max = -1;
            for (int s : hotseatSlots) {
                max = Math.max(max, s);
            }
            for (int d = 0; d <= max + 1; d++) {
                if (preferred - d >= 0 && !hotseatSlots.contains(preferred - d)) {
                    return preferred - d;
                }
                if (!hotseatSlots.contains(preferred + d)) {
                    return preferred + d;
                }
            }
            return max + 1;
        }

        /**
         * Finds a free cell near the preferred one: same screen first, ordered by
         * Manhattan distance; then neighbouring screens; finally a fresh screen.
         *
         * @return {@code {screen, cellX, cellY}}
         */
        int[] findFree(long container, int origScreen, int origCellX, int origCellY) {
            Set<Integer> screens = screensByContainer.get(container);
            int[] d = dims.get(container);
            if (screens == null || d == null || d[0] == 0 || d[1] == 0) {
                // Unknown/empty container: keep the recorded position.
                return new int[]{origScreen, origCellX, origCellY};
            }
            List<Integer> orderedScreens = new ArrayList<>(screens);
            Collections.sort(orderedScreens, (a, b) -> {
                int da = Math.abs(a - origScreen);
                int db = Math.abs(b - origScreen);
                return da != db ? Integer.compare(da, db) : Integer.compare(a, b);
            });
            List<int[]> offsets = new ArrayList<>();
            for (int dy = -(d[1] - 1); dy <= d[1] - 1; dy++) {
                for (int dx = -(d[0] - 1); dx <= d[0] - 1; dx++) {
                    offsets.add(new int[]{dx, dy});
                }
            }
            Collections.sort(offsets, (a, b) -> {
                int da = Math.abs(a[0]) + Math.abs(a[1]);
                int db = Math.abs(b[0]) + Math.abs(b[1]);
                return da != db ? Integer.compare(da, db) : Integer.compare(a[0], b[0]);
            });
            for (int screen : orderedScreens) {
                boolean[][] grid = cells.get(container).get(screen);
                if (grid == null) {
                    grid = gridFor(container, screen, 1, 1);
                }
                for (int[] off : offsets) {
                    int x = origCellX + off[0];
                    int y = origCellY + off[1];
                    if (x >= 0 && y >= 0 && areaFree(grid, x, y, 1, 1)) {
                        return new int[]{screen, x, y};
                    }
                }
            }
            int newScreen = screens.isEmpty() ? origScreen
                    : Collections.max(orderedScreens) + 1;
            return new int[]{newScreen, 0, 0};
        }
    }
}
