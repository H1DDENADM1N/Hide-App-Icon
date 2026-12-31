package io.github.h1ddenadm1n.hideicon;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

import io.github.h1ddenadm1n.hideicon.common.Prefs;
import io.github.libxposed.service.XposedService;

/**
 * Experimental features sub-page.
 * <p>
 * Two toggles persisted in the remote preferences shared with the launcher
 * process, plus a list of recorded workspace snapshots with per-package clear
 * buttons. All toggles default to off; changes take effect on the next
 * hide/unhide apply. Failures inside the launcher fall back to the legacy
 * behavior, so the toggles can be freely tried on unsupported launchers.
 */
public class ExperimentalActivity extends Activity implements App.ServiceListener {

    private TextView serviceView;
    private TextView statusView;
    private TextView errorView;
    private Switch switchA;
    private Switch switchB;
    private LinearLayout snapshotBox;

    private String homePackage;
    private boolean uiReady;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        homePackage = resolveHomePackage();
        buildUi();
        App.addListener(this);
        XposedService service = App.getService();
        if (service != null) {
            onServiceChanged(service);
        } else {
            refresh();
        }
    }

    @Override
    protected void onDestroy() {
        App.removeListener(this);
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private String resolveHomePackage() {
        try {
            android.content.Intent home = new android.content.Intent(android.content.Intent.ACTION_MAIN);
            home.addCategory(android.content.Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri = getPackageManager()
                    .resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                return ri.activityInfo.packageName;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void buildUi() {
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        scroll.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("实验性功能");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setPadding(0, 0, 0, dp(6));
        root.addView(title);

        TextView warn = new TextView(this);
        warn.setText("两个开关默认关闭，可随时开启/关闭；失败会自动回退默认行为，不会丢失应用数据。开关在下次点「应用」时生效。\n\n"
                + "· 只隐藏应用图标：隐藏时保留该应用的桌面快捷方式和小部件。\n"
                + "· 取消隐藏还原原位：按隐藏前记录的页面与格位放回图标，位置被占用时自动找最近空位。\n\n"
                + "已知限制：小部件被删除后不会自动恢复（需手动重新添加）；实测适配 Flyme 8 / ColorOS 16，其他桌面可尝试、失败自动回退。");
        warn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        warn.setAlpha(0.65f);
        warn.setPadding(0, 0, 0, dp(10));
        root.addView(warn);

        serviceView = new TextView(this);
        serviceView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        serviceView.setPadding(0, 0, 0, dp(6));
        root.addView(serviceView);

        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusView.setAlpha(0.8f);
        statusView.setPadding(0, 0, 0, dp(6));
        root.addView(statusView);

        errorView = new TextView(this);
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        errorView.setTextColor(0xFFB3261E);
        errorView.setPadding(0, 0, 0, dp(6));
        root.addView(errorView);

        switchA = buildSwitchRow(root, "只隐藏应用图标（保留快捷方式和小部件）",
                "隐藏时只删除应用图标行，桌面快捷方式与小部件保持原样");
        switchB = buildSwitchRow(root, "取消隐藏后还原到桌面原位",
                "按隐藏前记录的页面与格位还原图标；位置被占用时找最近空位");

        TextView snapTitle = new TextView(this);
        snapTitle.setText("已记录原位置");
        snapTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        snapTitle.setPadding(0, dp(14), 0, dp(4));
        root.addView(snapTitle);

        TextView snapHint = new TextView(this);
        snapHint.setText("隐藏应用时会自动记录其桌面布局；取消隐藏成功后自动清除。若恢复失败可在此清除后重试。");
        snapHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        snapHint.setAlpha(0.55f);
        snapHint.setPadding(0, 0, 0, dp(4));
        root.addView(snapHint);

        snapshotBox = new LinearLayout(this);
        snapshotBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(snapshotBox);

        setContentView(scroll);
        uiReady = true;

        switchA.setOnCheckedChangeListener((button, checked) ->
                onToggle(Prefs.EXP_KEEP_SHORTCUTS, checked, "只隐藏应用图标"));
        switchB.setOnCheckedChangeListener((button, checked) ->
                onToggle(Prefs.EXP_RESTORE_POSITION, checked, "还原到桌面原位"));
    }

    private Switch buildSwitchRow(LinearLayout root, String title, String sub) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        texts.addView(t);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        s.setAlpha(0.55f);
        texts.addView(s);

        row.addView(texts);

        Switch sw = new Switch(this);
        sw.setFocusable(true);
        row.addView(sw);
        root.addView(row);
        return sw;
    }

    private void onToggle(String key, boolean checked, String label) {
        XposedService service = App.getService();
        if (service == null) {
            toast("未连接 LSPosed 服务，无法保存");
            refresh();
            return;
        }
        try {
            SharedPreferences prefs = service.getRemotePreferences(Prefs.GROUP);
            boolean ok = prefs.edit().putBoolean(key, checked).commit();
            toast(ok ? label + (checked ? " 已开启" : " 已关闭") + "，下次「应用」时生效"
                    : "写入配置失败");
        } catch (Throwable t) {
            toast("写入配置失败：" + t.getMessage());
        }
        refresh();
    }

    private void refresh() {
        if (!uiReady) {
            return;
        }
        XposedService service = App.getService();
        if (service == null) {
            serviceView.setText("LSPosed 服务：未连接（请确认已在 LSPosed 中启用本模块并重启设备）");
            statusView.setText("");
            errorView.setVisibility(android.view.View.GONE);
            switchA.setEnabled(false);
            switchB.setEnabled(false);
            snapshotBox.removeAllViews();
            return;
        }
        serviceView.setText("LSPosed 服务：已连接");
        switchA.setEnabled(true);
        switchB.setEnabled(true);

        SharedPreferences prefs;
        try {
            prefs = service.getRemotePreferences(Prefs.GROUP);
        } catch (Throwable t) {
            statusView.setText("读取远程配置失败：" + t.getMessage());
            return;
        }
        boolean a = prefs.getBoolean(Prefs.EXP_KEEP_SHORTCUTS, false);
        boolean b = prefs.getBoolean(Prefs.EXP_RESTORE_POSITION, false);
        if (switchA.isChecked() != a) {
            switchA.setOnCheckedChangeListener(null);
            switchA.setChecked(a);
            switchA.setOnCheckedChangeListener((button, checked) ->
                    onToggle(Prefs.EXP_KEEP_SHORTCUTS, checked, "只隐藏应用图标"));
        }
        if (switchB.isChecked() != b) {
            switchB.setOnCheckedChangeListener(null);
            switchB.setChecked(b);
            switchB.setOnCheckedChangeListener((button, checked) ->
                    onToggle(Prefs.EXP_RESTORE_POSITION, checked, "还原到桌面原位"));
        }

        JSONObject root = readSnapRoot(service);
        StringBuilder status = new StringBuilder("当前桌面：");
        status.append(homePackage == null ? "未知" : homePackage);
        if (root != null) {
            org.json.JSONArray active = root.optJSONArray("aActive");
            if (active != null && active.length() > 0) {
                status.append(" · 图标收走中：").append(active.length()).append(" 个应用");
            }
        }
        statusView.setText(status.toString());

        String err = root == null ? "" : root.optString("lastError", "");
        if (err != null && !err.isEmpty()) {
            errorView.setVisibility(android.view.View.VISIBLE);
            errorView.setText("最近一次适配层错误：" + err);
        } else {
            errorView.setVisibility(android.view.View.GONE);
        }

        snapshotBox.removeAllViews();
        JSONObject snaps = root == null ? null : root.optJSONObject("snaps");
        if (snaps == null) {
            TextView empty = new TextView(this);
            empty.setText("（暂无记录）");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            empty.setAlpha(0.5f);
            snapshotBox.addView(empty);
            return;
        }
        boolean any = false;
        for (Iterator<String> it = snaps.keys(); it.hasNext(); ) {
            String pkg = it.next();
            JSONObject entry = snaps.optJSONObject(pkg);
            int rows = entry == null || entry.optJSONArray("rows") == null
                    ? 0 : entry.optJSONArray("rows").length();
            long time = entry == null ? 0 : entry.optLong("time", 0);
            any = true;
            snapshotBox.addView(buildSnapshotRow(pkg, rows, time, root));
        }
        if (!any) {
            TextView empty = new TextView(this);
            empty.setText("（暂无记录）");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            empty.setAlpha(0.5f);
            snapshotBox.addView(empty);
        }
    }

    /** Reads the launcher-managed snapshot file (length-prefixed JSON envelope). */
    private JSONObject readSnapRoot(XposedService service) {
        android.os.ParcelFileDescriptor pfd = null;
        try {
            pfd = service.openRemoteFile("workspace_snapshots.json");
            if (pfd == null) {
                return null;
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            java.io.InputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            String s = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            if (!s.startsWith("v1|")) {
                return null;
            }
            int sep = s.indexOf('|', 3);
            int len = Integer.parseInt(s.substring(3, sep));
            int end = Math.min(sep + 1 + len, s.length());
            return new JSONObject(s.substring(sep + 1, end));
        } catch (Throwable t) {
            return null;
        } finally {
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private android.view.View buildSnapshotRow(String pkg, int rows, long time, JSONObject root) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));

        TextView text = new TextView(this);
        String when = time > 0
                ? new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(time)) : "";
        text.setText(pkg + " · " + rows + " 行" + (when.isEmpty() ? "" : " · " + when));
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        text.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(text);

        TextView clear = new TextView(this);
        clear.setText("清除记录");
        clear.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        clear.setPadding(dp(12), dp(6), dp(4), dp(6));
        clear.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("清除记录")
                .setMessage("清除 " + pkg + " 的位置记录？清除后取消隐藏时将无法还原到原位（图标回抽屉/默认位）。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清除", (d, w) -> {
                    try {
                        XposedService service = App.getService();
                        if (service != null) {
                            SharedPreferences prefs = service.getRemotePreferences(Prefs.GROUP);
                            prefs.edit().putString(Prefs.EXP_CLEAR_REQUEST, pkg).commit();
                            toast("清除请求已提交");
                            v.postDelayed(this::refresh, 900);
                        }
                    } catch (Throwable t) {
                        toast("清除失败：" + t.getMessage());
                    }
                })
                .show());
        row.addView(clear);
        return row;
    }

    @Override
    public void onServiceChanged(XposedService service) {
        runOnUiThread(this::refresh);
    }
}
