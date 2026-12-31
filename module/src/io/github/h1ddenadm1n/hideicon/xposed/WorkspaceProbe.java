package io.github.h1ddenadm1n.hideicon.xposed;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.os.Process;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 0 read-only probe (experimental features, issues #1/#2).
 * <p>
 * Runs once per launcher process on a background thread and logs, under tag
 * {@code HideIcon} (also written to adb logcat so it is readable without root):
 * <ul>
 *     <li>every database file of the launcher's own data dir and its tables;</li>
 *     <li>for each database containing a {@code favorites} table: CREATE statement,
 *     column list, journal mode, row count, item type distribution and the
 *     container/screen/cell layout summary used for grid inference;</li>
 *     <li>whether the database can be opened READ_WRITE with a rolled-back
 *     transaction (writability check without mutating any data);</li>
 *     <li>all providers of the launcher package and which ones serve a queryable
 *     {@code content://<authority>/favorites} URI in-process;</li>
 *     <li>if no direct database file exists (provider-managed launchers such as
 *     OplusLauncher): item type / container / layout statistics aggregated from
 *     the first working favorites provider.</li>
 * </ul>
 * The probe never writes to the workspace database: the only write-mode open is
 * used to begin and immediately roll back a transaction that runs a SELECT.
 */
public final class WorkspaceProbe {

    /** Sink for probe output; implementors must not throw. */
    public interface Logger {
        void log(int priority, String msg);
    }

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);

    private WorkspaceProbe() {
    }

    /**
     * Runs the probe at most once per process on a daemon background thread.
     * Safe to call from any thread; all failures are contained and logged.
     */
    public static void runOnce(Context app, Logger logger) {
        if (app == null || logger == null || !STARTED.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                probe(app, logger);
            } catch (Throwable th) {
                logger.log(android.util.Log.ERROR, "probe crashed: " + th);
            }
        }, "hideicon-probe");
        t.setDaemon(true);
        t.start();
    }

    private static void info(Logger log, String msg) {
        log.log(android.util.Log.INFO, msg);
    }

    private static void warn(Logger log, String msg) {
        log.log(android.util.Log.WARN, msg);
    }

    private static void probe(Context app, Logger log) {
        info(log, "probe begin: pkg=" + app.getPackageName()
                + ", uid=" + Process.myUid()
                + ", user=" + Process.myUserHandle()
                + ", sdk=" + Build.VERSION.SDK_INT);

        List<File> dbCandidates = new ArrayList<>();
        try {
            File dbDir = new File(app.getApplicationInfo().dataDir, "databases");
            File[] files = dbDir.isDirectory() ? dbDir.listFiles() : null;
            if (files == null || files.length == 0) {
                warn(log, "databases dir missing/empty/unreadable: " + dbDir);
            } else {
                StringBuilder names = new StringBuilder("db files:");
                for (File f : files) {
                    names.append(' ').append(f.getName()).append('(').append(f.length()).append("B)");
                }
                info(log, names.toString());
                for (File f : files) {
                    if (!f.isFile()) {
                        continue;
                    }
                    List<String> tables = listTables(f, log);
                    if (tables != null && tables.contains("favorites")) {
                        dbCandidates.add(f);
                    }
                }
            }
        } catch (Throwable t) {
            warn(log, "db discovery failed: " + t);
        }

        if (dbCandidates.isEmpty()) {
            warn(log, "no direct database file with a favorites table found");
        } else {
            StringBuilder found = new StringBuilder("favorites db candidates:");
            for (File f : dbCandidates) {
                found.append(' ').append(f.getName());
            }
            info(log, found.toString());
            for (File f : dbCandidates) {
                dumpFavorites(f, log);
                checkWritable(f, log);
            }
        }

        List<String> favAuthorities = new ArrayList<>();
        probeProviders(app, log, favAuthorities);

        if (dbCandidates.isEmpty() && !favAuthorities.isEmpty()) {
            info(log, "favorites backend is provider-managed; aggregating stats via "
                    + favAuthorities.get(0));
            dumpFavoritesViaProvider(app, log, favAuthorities.get(0));
        }
        info(log, "probe end");
    }

    private static List<String> listTables(File f, Logger log) {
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
            info(log, f.getName() + " tables=" + tables);
            return tables;
        } catch (Throwable t) {
            warn(log, f.getName() + " open failed: " + t);
            return null;
        } finally {
            if (db != null) {
                db.close();
            }
        }
    }

    private static void dumpFavorites(File f, Logger log) {
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(f.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);

            info(log, f.getName() + " favorites CREATE: "
                    + scalar(db, "SELECT sql FROM sqlite_master WHERE type='table' AND name='favorites'"));

            List<String> cols = new ArrayList<>();
            Cursor ci = db.rawQuery("PRAGMA table_info('favorites')", null);
            try {
                while (ci.moveToNext()) {
                    cols.add(ci.getString(1));
                }
            } finally {
                ci.close();
            }
            info(log, f.getName() + " favorites cols=" + cols);
            info(log, f.getName() + " journal_mode=" + scalar(db, "PRAGMA journal_mode"));
            info(log, f.getName() + " rows=" + scalar(db, "SELECT COUNT(*) FROM favorites"));

            Cursor cd = db.rawQuery(
                    "SELECT itemType, COUNT(*) FROM favorites GROUP BY itemType ORDER BY itemType", null);
            try {
                StringBuilder sb = new StringBuilder("itemType dist:");
                while (cd.moveToNext()) {
                    sb.append(' ').append(cd.getInt(0)).append("x").append(cd.getInt(1));
                }
                info(log, f.getName() + " " + sb);
            } finally {
                cd.close();
            }

            // Layout summary: rows grouped by container/screen with occupied extents,
            // used for grid inference. Container -100 is the desktop and -101 the
            // hotseat in Launcher3 derivatives; positive values are folder ids.
            Cursor cc = db.rawQuery(
                    "SELECT container, screen, COUNT(*), MAX(cellX), MAX(cellY), MAX(spanX), MAX(spanY)"
                            + " FROM favorites GROUP BY container, screen ORDER BY container, screen", null);
            try {
                int lines = 0;
                while (cc.moveToNext() && lines < 30) {
                    info(log, f.getName() + " layout: container=" + cc.getInt(0) + " screen=" + cc.getInt(1)
                            + " items=" + cc.getInt(2) + " maxX=" + cc.getInt(3) + " maxY=" + cc.getInt(4)
                            + " maxSpanX=" + cc.getInt(5) + " maxSpanY=" + cc.getInt(6));
                    lines++;
                }
            } finally {
                cc.close();
            }
        } catch (Throwable t) {
            warn(log, f.getName() + " dump failed: " + t);
        } finally {
            if (db != null) {
                db.close();
            }
        }
    }

    private static void checkWritable(File f, Logger log) {
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(f.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
            db.beginTransaction();
            try {
                // SQLiteDatabase.execSQL() rejects SELECTs, so verify with rawQuery;
                // no setTransactionSuccessful() -> rolled back, nothing written.
                Cursor c = db.rawQuery("SELECT 1", null);
                c.close();
            } finally {
                db.endTransaction();
            }
            info(log, f.getName() + " writable: yes (transaction rollback ok)");
        } catch (Throwable t) {
            warn(log, f.getName() + " writable check failed: " + t);
        } finally {
            if (db != null) {
                db.close();
            }
        }
    }

    /**
     * Logs every declared provider of the launcher package, tries a
     * /favorites query against each authority and collects the ones that serve it.
     */
    private static void probeProviders(Context app, Logger log, List<String> favAuthorities) {
        try {
            PackageManager pm = app.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(app.getPackageName(), PackageManager.GET_PROVIDERS);
            ProviderInfo[] providers = (pi == null || pi.providers == null)
                    ? new ProviderInfo[0] : pi.providers;
            if (providers.length == 0) {
                info(log, "providers: none declared");
            }
            for (ProviderInfo p : providers) {
                info(log, "provider: name=" + p.name + " authority=" + p.authority
                        + " exported=" + p.exported
                        + (p.readPermission != null ? " readPerm=" + p.readPermission : ""));
                if (tryQueryFavorites(app, log, p.authority) && p.authority != null) {
                    favAuthorities.add(p.authority);
                }
            }
        } catch (Throwable t) {
            warn(log, "provider probe failed: " + t);
        }
    }

    private static boolean tryQueryFavorites(Context app, Logger log, String authority) {
        Uri uri = Uri.parse("content://" + authority + "/favorites");
        Cursor c = null;
        try {
            c = app.getContentResolver().query(uri, null, null, null, null);
            if (c == null) {
                warn(log, authority + " favorites query -> null cursor");
                return false;
            }
            StringBuilder sb = new StringBuilder(authority + " favorites query ok: rows=" + c.getCount()
                    + " cols=[");
            for (int i = 0; i < c.getColumnCount(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(c.getColumnName(i));
            }
            sb.append(']');
            if (c.moveToFirst()) {
                sb.append(" firstRow:");
                String[] names = {"_id", "itemType", "container", "screen", "cellX", "cellY"};
                for (String name : names) {
                    int idx = c.getColumnIndex(name);
                    sb.append(' ').append(name).append('=')
                            .append(idx >= 0 ? String.valueOf(c.getInt(idx)) : "n/a");
                }
            }
            info(log, sb.toString());
            return c.getCount() > 0;
        } catch (Throwable t) {
            warn(log, authority + " favorites query failed: " + t);
            return false;
        } finally {
            if (c != null) {
                c.close();
            }
        }
    }

    /**
     * Aggregates favorites statistics through a provider (no GROUP BY support), used
     * when the launcher keeps no direct database file (provider-managed backends).
     */
    private static void dumpFavoritesViaProvider(Context app, Logger log, String authority) {
        Cursor c = null;
        try {
            c = app.getContentResolver().query(
                    Uri.parse("content://" + authority + "/favorites"), null, null, null, null);
            if (c == null) {
                warn(log, authority + " provider stats: null cursor");
                return;
            }
            int iType = c.getColumnIndex("itemType");
            int iContainer = c.getColumnIndex("container");
            int iScreen = c.getColumnIndex("screen");
            int iCellX = c.getColumnIndex("cellX");
            int iCellY = c.getColumnIndex("cellY");
            int iSpanX = c.getColumnIndex("spanX");
            int iSpanY = c.getColumnIndex("spanY");
            boolean usable = iType >= 0 && iContainer >= 0;
            info(log, authority + " provider favorites rows=" + c.getCount() + " usable=" + usable);
            if (!usable) {
                return;
            }
            Map<Integer, Integer> typeDist = new TreeMap<>();
            Map<String, int[]> layout = new TreeMap<>();
            while (c.moveToNext()) {
                int type = c.getInt(iType);
                typeDist.merge(type, 1, Integer::sum);
                String key = c.getInt(iContainer) + ":" + c.getInt(iScreen >= 0 ? iScreen : 0);
                int[] agg = layout.get(key);
                if (agg == null) {
                    agg = new int[]{0, -1, -1, -1, -1};
                    layout.put(key, agg);
                }
                agg[0]++;
                if (iCellX >= 0 && c.getInt(iCellX) > agg[1]) {
                    agg[1] = c.getInt(iCellX);
                }
                if (iCellY >= 0 && c.getInt(iCellY) > agg[2]) {
                    agg[2] = c.getInt(iCellY);
                }
                if (iSpanX >= 0 && c.getInt(iSpanX) > agg[3]) {
                    agg[3] = c.getInt(iSpanX);
                }
                if (iSpanY >= 0 && c.getInt(iSpanY) > agg[4]) {
                    agg[4] = c.getInt(iSpanY);
                }
            }
            StringBuilder sb = new StringBuilder("itemType dist:");
            for (Map.Entry<Integer, Integer> e : typeDist.entrySet()) {
                sb.append(' ').append(e.getKey()).append("x").append(e.getValue());
            }
            info(log, authority + " " + sb);
            for (Map.Entry<String, int[]> e : layout.entrySet()) {
                int[] agg = e.getValue();
                int sep = e.getKey().indexOf(':');
                info(log, authority + " layout: container=" + e.getKey().substring(0, sep)
                        + " screen=" + e.getKey().substring(sep + 1)
                        + " items=" + agg[0] + " maxX=" + agg[1] + " maxY=" + agg[2]
                        + " maxSpanX=" + agg[3] + " maxSpanY=" + agg[4]);
            }
        } catch (Throwable t) {
            warn(log, authority + " provider stats failed: " + t);
        } finally {
            if (c != null) {
                c.close();
            }
        }
    }

    private static String scalar(SQLiteDatabase db, String sql) {
        Cursor c = db.rawQuery(sql, null);
        try {
            return c.moveToFirst() ? String.valueOf(c.getString(0)) : "null";
        } finally {
            c.close();
        }
    }
}
