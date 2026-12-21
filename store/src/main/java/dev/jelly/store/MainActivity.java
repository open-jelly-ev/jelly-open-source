package dev.jelly.store;

import android.app.AlertDialog;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

public final class MainActivity extends Activity {

    private static final String TAG = "JellyStore";

    private TextView status;
    private LinearLayout rows;
    private Button refresh;
    private StoreIndex index;
    private final Map<String, View> rowByPkg = new HashMap<>();

    static File downloadDir(Context ctx) {
        return new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "jellystore");
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Jelly Store");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        root.addView(title);

        status = new TextView(this);
        status.setTextColor(0xFFAAAAAA);
        status.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(status);

        refresh = new Button(this);
        refresh.setText("Recarregar");
        refresh.setOnClickListener(v -> refresh());
        root.addView(refresh);

        ScrollView scroll = new ScrollView(this);
        rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        InstallStatusReceiver.onInstallFinished =
                () -> runOnUiThread(this::updateRowStates);
        updateRowStates();
    }

    @Override
    protected void onPause() {
        InstallStatusReceiver.onInstallFinished = null;
        super.onPause();
    }

    private void refresh() {
        status.setText("Carregando índice…");
        refresh.setEnabled(false);
        new Thread(() -> {
            try {
                StoreIndex idx = StoreIndex.fetch();
                runOnUiThread(() -> {
                    index = idx;
                    populate();
                    status.setText("");
                    refresh.setEnabled(true);
                });
            } catch (Exception e) {
                Log.e(TAG, "falha ao baixar índice", e);
                runOnUiThread(() -> {
                    status.setText("Sem conexão (" + e.getMessage()
                            + ")\nVerifique o 4G/Wi-Fi e toque em Recarregar.");
                    refresh.setEnabled(true);
                });
            }
        }).start();
    }

    private void populate() {
        rows.removeAllViews();
        rowByPkg.clear();
        for (StoreIndex.App app : index.apps) addRow(app);
        updateRowStates();
    }

    private int installedVersionCode(String pkg) {
        try {
            return getPackageManager().getPackageInfo(pkg, 0).versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return -1;
        }
    }

    private void addRow(StoreIndex.App app) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        box.setPadding(0, pad, 0, pad);

        TextView name = new TextView(this);
        name.setTag("name");
        name.setTextColor(Color.WHITE);
        name.setTextSize(18);
        box.addView(name);

        TextView info = new TextView(this);
        info.setTag("info");
        info.setTextColor(0xFFAAAAAA);
        box.addView(info);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        Button btn = new Button(this);
        btn.setTag("btn");
        btn.setOnClickListener(v -> install(app, app.latest, box));
        actions.addView(btn);

        ProgressBar bar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setTag("bar");
        bar.setMax(100);
        bar.setVisibility(View.GONE);
        actions.addView(bar, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        box.addView(actions);

        // Lista expansível de versões (estilo App Distribution)
        LinearLayout vbox = new LinearLayout(this);
        vbox.setTag("vbox");
        vbox.setOrientation(LinearLayout.VERTICAL);
        vbox.setVisibility(View.GONE);
        for (StoreIndex.Version ver : app.versions) {
            LinearLayout vrow = new LinearLayout(this);
            vrow.setOrientation(LinearLayout.HORIZONTAL);
            vrow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            vrow.setTag(ver);

            TextView vinfo = new TextView(this);
            vinfo.setTag("vinfo");
            vinfo.setTextColor(0xFFAAAAAA);
            vrow.addView(vinfo, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button vbtn = new Button(this);
            vbtn.setTag("vbtn");
            vbtn.setOnClickListener(v -> onVersionTap(app, ver, box));
            vrow.addView(vbtn);

            vbox.addView(vrow);
        }
        box.addView(vbox);

        if (app.versions.size() > 1) {
            name.setTextColor(0xFF90CAF9);
            name.setOnClickListener(v -> vbox.setVisibility(
                    vbox.getVisibility() == View.GONE ? View.VISIBLE : View.GONE));
        }

        box.setTag(app.pkg);
        rows.addView(box);
        rowByPkg.put(app.pkg, box);
    }

    private void onVersionTap(StoreIndex.App app, StoreIndex.Version ver, View row) {
        int installedVc = installedVersionCode(app.pkg);
        if (installedVc >= 0 && ver.versionCode < installedVc) {
            new AlertDialog.Builder(this)
                    .setTitle("Downgrade")
                    .setMessage("Instalar " + ver.versionName + " (vc"
                            + ver.versionCode + ") por cima da versão instalada?")
                    .setPositiveButton("Instalar",
                            (d, w) -> install(app, ver, row))
                    .setNegativeButton("Cancelar", null)
                    .show();
        } else {
            install(app, ver, row);
        }
    }

    private void updateRowStates() {
        if (index == null) return;
        for (StoreIndex.App app : index.apps) {
            View row = rowByPkg.get(app.pkg);
            if (row == null) continue;
            TextView name = row.findViewWithTag("name");
            TextView info = row.findViewWithTag("info");
            Button btn = row.findViewWithTag("btn");
            View vbox = row.findViewWithTag("vbox");

            int installedVc = installedVersionCode(app.pkg);
            String installedVn = null;
            if (installedVc >= 0) {
                try {
                    installedVn = getPackageManager()
                            .getPackageInfo(app.pkg, 0).versionName;
                } catch (PackageManager.NameNotFoundException ignored) { }
            }

            name.setText(app.name);
            StoreIndex.Version latest = app.latest;
            if (installedVc < 0) {
                info.setText("não instalado → " + latest.versionName);
                btn.setText("Instalar");
                btn.setEnabled(true);
            } else if (installedVc < latest.versionCode) {
                info.setText("instalado " + installedVn + " → " + latest.versionName);
                btn.setText("Atualizar");
                btn.setEnabled(true);
            } else {
                info.setText("instalado " + installedVn + " (atualizado)");
                btn.setText("Instalado");
                btn.setEnabled(false);
            }

            if (vbox instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) vbox;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View vrow = vg.getChildAt(i);
                    Object tag = vrow.getTag();
                    if (!(tag instanceof StoreIndex.Version)) continue;
                    StoreIndex.Version ver = (StoreIndex.Version) tag;
                    TextView vinfo = vrow.findViewWithTag("vinfo");
                    Button vbtn = vrow.findViewWithTag("vbtn");
                    String date = ver.publishedAt != null
                            && ver.publishedAt.length() >= 10
                            ? ver.publishedAt.substring(0, 10) : "";
                    vinfo.setText(ver.versionName + " (vc" + ver.versionCode + ")"
                            + (date.isEmpty() ? "" : " — " + date));
                    if (ver.versionCode == installedVc) {
                        vbtn.setText("Instalada");
                        vbtn.setEnabled(false);
                    } else if (installedVc >= 0 && ver.versionCode < installedVc) {
                        vbtn.setText("Downgrade");
                        vbtn.setEnabled(true);
                    } else {
                        vbtn.setText("Instalar");
                        vbtn.setEnabled(true);
                    }
                }
            }
        }
    }

    private void install(StoreIndex.App app, StoreIndex.Version ver, View row) {
        Button btn = row.findViewWithTag("btn");
        ProgressBar bar = row.findViewWithTag("bar");
        TextView info = row.findViewWithTag("info");
        btn.setEnabled(false);
        bar.setVisibility(View.VISIBLE);
        bar.setProgress(0);
        info.setText("baixando " + ver.versionName + "…");

        boolean downgrade = ver.versionCode < installedVersionCode(app.pkg);
        File out = new File(downloadDir(this),
                app.pkg + "-" + ver.versionName + ".apk");
        String url = index.apkUrl(ver);

        new Thread(() -> {
            try {
                ApkDownloader.download(url, out, ver.sha256,
                        (done, total) -> runOnUiThread(() -> {
                            if (total > 0) bar.setProgress((int) (done * 100 / total));
                        }));
                runOnUiThread(() -> info.setText("instalando…"));
                ApkInstaller.install(this, out, app.pkg, ver.sha256, downgrade,
                        (ok, detail) -> runOnUiThread(() -> {
                            bar.setVisibility(View.GONE);
                            if (ok) {
                                info.setText(detail);
                            } else {
                                info.setText("erro: " + detail);
                                btn.setEnabled(true);
                            }
                        }));
            } catch (Exception e) {
                Log.e(TAG, "download falhou", e);
                runOnUiThread(() -> {
                    bar.setVisibility(View.GONE);
                    info.setText("erro no download: " + e.getMessage());
                    btn.setEnabled(true);
                });
            }
        }).start();
    }
}
