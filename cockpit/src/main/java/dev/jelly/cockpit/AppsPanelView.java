package dev.jelly.cockpit;

import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.AdapterView;
import android.widget.GridView;

/**
 * Widget "Apps": grade launcher completa dentro do slot. Toque abre o
 * app em tela cheia (hospedar em slot é via picker / long-press).
 */
public final class AppsPanelView extends GridView {

    public AppsPanelView(final Context ctx) {
        super(ctx);
        setNumColumns(4);
        setVerticalSpacing(8);
        setAdapter(new PanelCatalog.AppAdapter(
                PanelCatalog.installedApps(ctx), 96,
                ctx.getResources().getDisplayMetrics().density));
        setOnItemClickListener(new OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> p, View v, int i, long id) {
                PanelCatalog.AppInfo app =
                        (PanelCatalog.AppInfo) p.getItemAtPosition(i);
                Intent it = ctx.getPackageManager()
                        .getLaunchIntentForPackage(app.pkg);
                if (it != null) {
                    ctx.startActivity(it);
                }
            }
        });
    }
}
