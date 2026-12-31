package io.github.h1ddenadm1n.hideicon;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import io.github.h1ddenadm1n.hideicon.common.Prefs;
import io.github.libxposed.service.XposedService;

/**
 * Configuration screen opened by dialing *#*#44332774266#*#*.
 * Lists every app that has a launcher icon; checked apps are hidden from the launcher
 * (workspace, app drawer, folders and search) after pressing "应用".
 */
public class ConfigActivity extends Activity implements App.ServiceListener {

    private static final String TAG = "HideIcon";

    private final List<AppEntry> all = new ArrayList<>();
    private final List<AppEntry> shown = new ArrayList<>();
    private final Set<String> selected = new HashSet<>();

    private EditText searchView;
    private ListView listView;
    private TextView statusView;
    private TextView serviceView;
    private Button applyButton;
    private AppAdapter adapter;

    private boolean loadedFromPrefs = false;
    private String homePackage;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        homePackage = resolveHomePackage();
        // adb-driven test harness (forwarded by the launcher secret-code receiver):
        // android_secret_code://<code> with --es harness_pkg <package> --es harness_op hide|unhide|state
        Intent launch = getIntent();
        android.util.Log.i("HideIcon", "config onCreate: extras="
                + (launch.getExtras() == null ? "null"
                        : java.util.Arrays.toString(launch.getExtras().keySet().toArray(new String[0])))
                + " harness_pkg=" + launch.getStringExtra("harness_pkg"));
        if (launch != null && launch.getStringExtra("harness_pkg") != null) {
            String harnessPkg = launch.getStringExtra("harness_pkg");
            String harnessOp = launch.getStringExtra("harness_op");
            if (harnessOp == null || harnessOp.isEmpty()) {
                harnessOp = "state";
            }
            String result;
            try {
                result = TestHarnessActivity.runHarness(this, harnessPkg, harnessOp);
            } catch (Throwable t) {
                result = "error: " + t;
            }
            android.util.Log.i("HideIcon", "test-harness: " + harnessPkg + ": " + result);
            Toast.makeText(this, harnessPkg + ": " + result, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        buildUi();
        loadApps();
        adapter = new AppAdapter();
        listView.setAdapter(adapter);
        applyFilter();

        App.addListener(this);
        XposedService service = App.getService();
        if (service != null) {
            onServiceChanged(service);
        } else {
            updateServiceView(null);
        }
        updateStatus();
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

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, dp(8));

        TextView title = new TextView(this);
        title.setText("隐藏桌面图标");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setPadding(0, 0, 0, dp(4));
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("勾选要隐藏的应用后点右下角“应用”。隐藏后该应用在桌面、抽屉、文件夹和搜索中均不显示；应用本身仍保持安装。取消隐藏并应用后，图标会回到抽屉（不会回到原桌面位置）；如需保留快捷方式/小部件或还原原位，请进入下方「实验性功能」开启对应开关。\n\n本页没有桌面图标：可随时在拨号盘输入 *#*#44332774266#*#* 回到这里（44332774266 = 九键拼音 HideAppIcon）。");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setAlpha(0.65f);
        hint.setPadding(0, 0, 0, dp(8));
        root.addView(hint);

        serviceView = new TextView(this);
        serviceView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        serviceView.setPadding(0, 0, 0, dp(8));
        root.addView(serviceView);

        TextView expEntry = new TextView(this);
        expEntry.setText("实验性功能 ›");
        expEntry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        expEntry.setPadding(0, dp(2), 0, dp(12));
        expEntry.setOnClickListener(v ->
                startActivity(new Intent(this, ExperimentalActivity.class)));
        root.addView(expEntry);

        searchView = new EditText(this);
        searchView.setHint("搜索应用名称或包名");
        searchView.setSingleLine(true);
        searchView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        searchView.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyFilter();
            }
        });
        root.addView(searchView);

        listView = new ListView(this);
        listView.setDividerHeight(0);
        listView.setChoiceMode(ListView.CHOICE_MODE_NONE);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= shown.size()) {
                return;
            }
            AppEntry entry = shown.get(position);
            entry.checked = !entry.checked;
            if (entry.checked) {
                selected.add(entry.pkg);
            } else {
                selected.remove(entry.pkg);
            }
            adapter.notifyDataSetChanged();
            updateStatus();
        });
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        listView.setLayoutParams(listLp);
        root.addView(listView);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(0, dp(8), 0, 0);

        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        bottom.addView(statusView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        applyButton = new Button(this);
        applyButton.setText("应用");
        applyButton.setAllCaps(false);
        applyButton.setMinWidth(dp(96));
        applyButton.setOnClickListener(v -> onApplyClicked());
        bottom.addView(applyButton);
        root.addView(bottom);

        setContentView(root);
    }

    private String resolveHomePackage() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                return ri.activityInfo.packageName;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void loadApps() {
        all.clear();
        PackageManager pm = getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN, null);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved;
        try {
            resolved = pm.queryIntentActivities(intent, 0);
        } catch (Throwable t) {
            resolved = Collections.emptyList();
        }
        Map<String, AppEntry> unique = new HashMap<>();
        String self = getPackageName();
        for (ResolveInfo ri : resolved) {
            if (ri == null || ri.activityInfo == null) {
                continue;
            }
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.equals(self) || pkg.equals(homePackage)) {
                continue;
            }
            if (unique.containsKey(pkg)) {
                continue;
            }
            AppEntry entry = new AppEntry();
            entry.pkg = pkg;
            try {
                CharSequence label = ri.loadLabel(pm);
                entry.label = label == null ? pkg : label.toString().trim();
            } catch (Throwable t) {
                entry.label = pkg;
            }
            if (entry.label.isEmpty()) {
                entry.label = pkg;
            }
            try {
                entry.icon = ri.loadIcon(pm);
            } catch (Throwable t) {
                entry.icon = null;
            }
            unique.put(pkg, entry);
        }
        all.addAll(unique.values());
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(all, new Comparator<AppEntry>() {
            @Override
            public int compare(AppEntry a, AppEntry b) {
                int c = collator.compare(a.label, b.label);
                return c != 0 ? c : a.pkg.compareTo(b.pkg);
            }
        });
        for (AppEntry entry : all) {
            entry.checked = selected.contains(entry.pkg);
        }
    }

    private void applyFilter() {
        String q = searchView == null ? "" : searchView.getText().toString().trim().toLowerCase(Locale.ROOT);
        shown.clear();
        if (q.isEmpty()) {
            shown.addAll(all);
        } else {
            for (AppEntry entry : all) {
                if (entry.label.toLowerCase(Locale.ROOT).contains(q)
                        || entry.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                    shown.add(entry);
                }
            }
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void updateStatus() {
        if (statusView != null) {
            statusView.setText("已勾选 " + selected.size() + " 项");
        }
    }

    private void updateServiceView(XposedService service) {
        if (serviceView == null) {
            return;
        }
        if (service == null) {
            serviceView.setText("LSPosed 服务：未连接（请确认已在 LSPosed 中启用本模块并重启设备）");
        } else {
            String info;
            try {
                info = service.getFrameworkName() + " " + service.getFrameworkVersion()
                        + " / API " + service.getApiVersion();
            } catch (Throwable t) {
                info = "已连接";
            }
            serviceView.setText("LSPosed 服务：已连接（" + info + "）");
        }
    }

    @Override
    public void onServiceChanged(XposedService service) {
        runOnUiThread(() -> {
            updateServiceView(service);
            if (service != null && !loadedFromPrefs) {
                loadHiddenFromService(service);
            }
        });
    }

    private void loadHiddenFromService(XposedService service) {
        try {
            SharedPreferences prefs = service.getRemotePreferences(Prefs.GROUP);
            Set<String> hidden = prefs.getStringSet(Prefs.KEY_HIDDEN, null);
            selected.clear();
            if (hidden != null) {
                selected.addAll(hidden);
            }
            loadedFromPrefs = true;
            for (AppEntry entry : all) {
                entry.checked = selected.contains(entry.pkg);
            }
            applyFilter();
            updateStatus();
        } catch (Throwable t) {
            // Remote preferences unavailable (framework without remote capability);
            // keep local selection so the user can still see the UI.
        }
    }

    private void onApplyClicked() {
        final XposedService service = App.getService();
        if (service == null) {
            toast("未连接到 LSPosed 服务，请先在 LSPosed 中启用本模块并重启设备");
            return;
        }
        final Set<String> toHide = new HashSet<>(selected);
        if (toHide.contains("com.android.settings") || toHide.contains("com.android.systemui")) {
            new AlertDialog.Builder(this)
                    .setTitle("确认隐藏系统应用")
                    .setMessage("你勾选了“设置”或“系统界面”。隐藏后它们在桌面/抽屉里将不可见，需要输入 *#*#44332774266#*#*（九键拼音 HideAppIcon）回到本页面才能取消隐藏。继续吗？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("继续", (d, w) -> applyHidden(service, toHide))
                    .show();
            return;
        }
        applyHidden(service, toHide);
    }

    private void applyHidden(XposedService service, Set<String> toHide) {
        try {
            SharedPreferences prefs = service.getRemotePreferences(Prefs.GROUP);
            boolean ok = prefs.edit().putStringSet(Prefs.KEY_HIDDEN, new HashSet<>(toHide)).commit();
            if (!ok) {
                toast("写入配置失败");
                return;
            }
        } catch (Throwable t) {
            toast("写入配置失败：" + t.getMessage());
            return;
        }
        toast("已应用，正在重启桌面…");
        final String home = homePackage;
        // The hooked launcher process also listens for remote preference changes and
        // restarts itself. Root force-stop is attempted first as an extra guarantee.
        // Additionally, an explicit apply broadcast nudges the launcher process: on
        // some OEM skins the remote-preference change callback is lost or delayed,
        // and the experimental adapter ops must run before the restart.
        new Thread(() -> {
            try {
                Intent apply = new Intent("io.github.h1ddenadm1n.hideicon.action.APPLY");
                apply.setPackage(home);
                // Carry the new set explicitly: the launcher-side remote prefs cache
                // may not have been refreshed by LSPosed yet when the broadcast arrives.
                apply.putStringArrayListExtra("hidden_set",
                        new java.util.ArrayList<>(toHide));
                sendBroadcast(apply);
            } catch (Throwable ignored) {
            }
            try {
                // Give the in-launcher adapter ops time to finish before the
                // optional root force-stop backup (the launcher kills itself
                // right after its ops complete anyway).
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
            }
            if (home != null) {
                RootUtil.forceStop(home);
            }
        }, "hideicon-force-stop").start();
    }

    private final class AppAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return shown.size();
        }

        @Override
        public Object getItem(int position) {
            return shown.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder holder;
            if (convertView == null) {
                LinearLayout row = new LinearLayout(ConfigActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                int vPad = dp(8);
                row.setPadding(0, vPad, 0, vPad);

                ImageView icon = new ImageView(ConfigActivity.this);
                LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(44), dp(44));
                icon.setLayoutParams(iconLp);
                row.addView(icon);

                LinearLayout texts = new LinearLayout(ConfigActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                textsLp.setMargins(dp(12), 0, dp(8), 0);
                texts.setLayoutParams(textsLp);

                TextView label = new TextView(ConfigActivity.this);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                label.setSingleLine(true);
                texts.addView(label);

                TextView pkg = new TextView(ConfigActivity.this);
                pkg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                pkg.setAlpha(0.55f);
                pkg.setSingleLine(true);
                texts.addView(pkg);

                row.addView(texts);

                CheckBox check = new CheckBox(ConfigActivity.this);
                check.setFocusable(false);
                check.setClickable(false);
                check.setLayoutParams(new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                row.addView(check);

                holder = new ViewHolder();
                holder.icon = icon;
                holder.label = label;
                holder.pkg = pkg;
                holder.check = check;
                row.setTag(holder);
                convertView = row;
            } else {
                holder = (ViewHolder) convertView.getTag();
            }
            AppEntry entry = shown.get(position);
            holder.icon.setImageDrawable(entry.icon);
            holder.label.setText(entry.label);
            holder.pkg.setText(entry.pkg);
            holder.check.setChecked(entry.checked);
            return convertView;
        }
    }

    private static final class ViewHolder {
        ImageView icon;
        TextView label;
        TextView pkg;
        CheckBox check;
    }
}
