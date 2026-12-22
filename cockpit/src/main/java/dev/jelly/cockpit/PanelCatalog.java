package dev.jelly.cockpit;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Registro dos widgets nativos + catálogo de apps instalados
 * (launcher intents), usado pelo picker e pelos painéis.
 */
public final class PanelCatalog {

    public static final String WIDGET_CAR = "car";
    public static final String WIDGET_MUSIC = "music";
    public static final String WIDGET_APPS = "apps";

    /** Um widget nativo disponível para slots. */
    public static final class Widget {
        public final String id;
        public final String title;

        Widget(String id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    /** Um app instalado com launcher intent. */
    public static final class AppInfo {
        public String pkg;
        public String label;
        public Drawable icon;
    }

    private PanelCatalog() {
    }

    public static List<Widget> widgets() {
        List<Widget> w = new ArrayList<Widget>();
        w.add(new Widget(WIDGET_CAR, "Carro"));
        w.add(new Widget(WIDGET_MUSIC, "Música"));
        w.add(new Widget(WIDGET_APPS, "Apps"));
        return w;
    }

    public static String widgetTitle(String id) {
        for (Widget w : widgets()) {
            if (w.id.equals(id)) {
                return w.title;
            }
        }
        return "Widget";
    }

    /** Fábrica de views dos widgets nativos. */
    public static View create(Context ctx, String id) {
        if (WIDGET_CAR.equals(id)) {
            return new CarPanelView(ctx);
        }
        if (WIDGET_MUSIC.equals(id)) {
            return new MusicPanelView(ctx);
        }
        if (WIDGET_APPS.equals(id)) {
            return new AppsPanelView(ctx);
        }
        TextView tv = new TextView(ctx);
        tv.setText("widget desconhecido");
        return tv;
    }

    /** Apps com MAIN/LAUNCHER, excluindo o próprio cockpit. */
    public static List<AppInfo> installedApps(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
        List<AppInfo> apps = new ArrayList<AppInfo>();
        for (ResolveInfo ri : ris) {
            String pkg = ri.activityInfo.packageName;
            if (ctx.getPackageName().equals(pkg)) {
                continue;
            }
            AppInfo a = new AppInfo();
            a.pkg = pkg;
            a.label = String.valueOf(ri.loadLabel(pm));
            a.icon = ri.loadIcon(pm);
            apps.add(a);
        }
        Collections.sort(apps, new Comparator<AppInfo>() {
            @Override
            public int compare(AppInfo a, AppInfo b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return apps;
    }

    /** Adapter grade ícone+label reutilizado no picker e no painel Apps. */
    public static final class AppAdapter extends BaseAdapter {
        private final List<AppInfo> apps;
        private final int cellW;

        public AppAdapter(List<AppInfo> apps, int cellWdp, float density) {
            this.apps = apps;
            this.cellW = (int) (cellWdp * density);
        }

        @Override public int getCount() { return apps.size(); }
        @Override public Object getItem(int i) { return apps.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int i, View convert, ViewGroup parent) {
            Context ctx = parent.getContext();
            float d = ctx.getResources().getDisplayMetrics().density;
            LinearLayout cell;
            ImageView icon;
            TextView label;
            if (convert instanceof LinearLayout && convert.getTag() != null) {
                cell = (LinearLayout) convert;
                icon = (ImageView) cell.getChildAt(0);
                label = (TextView) cell.getChildAt(1);
            } else {
                cell = new LinearLayout(ctx);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(android.view.Gravity.CENTER);
                cell.setPadding(0, (int) (8 * d), 0, (int) (8 * d));
                icon = new ImageView(ctx);
                int isz = (int) (44 * d);
                cell.addView(icon, new LinearLayout.LayoutParams(isz, isz));
                label = new TextView(ctx);
                label.setTextSize(11f);
                label.setTextColor(0xFFCFD8DC);
                label.setSingleLine(true);
                label.setEllipsize(android.text.TextUtils.TruncateAt.END);
                label.setGravity(android.view.Gravity.CENTER);
                cell.addView(label, new LinearLayout.LayoutParams(
                        cellW - (int) (8 * d), ViewGroup.LayoutParams.WRAP_CONTENT));
                cell.setTag(Boolean.TRUE);
            }
            AppInfo a = apps.get(i);
            icon.setImageDrawable(a.icon);
            label.setText(a.label);
            return cell;
        }
    }
}
