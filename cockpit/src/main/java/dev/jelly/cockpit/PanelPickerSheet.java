package dev.jelly.cockpit;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Picker pela base da tela: seção "Widgets" (nativos) + "Apps instalados"
 * (grade ícone+label). Tocar fecha e preenche o slot. Em slot preenchido
 * oferece também "Esvaziar slot".
 */
public final class PanelPickerSheet extends Dialog {

    public interface OnPick {
        void onPick(int type, String ref);
    }

    private final float d;

    public PanelPickerSheet(Activity a, boolean slotFilled, final OnPick cb) {
        super(a);
        d = a.getResources().getDisplayMetrics().density;
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        final Context ctx = a;
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(16));

        TextView title = new TextView(ctx);
        title.setText("Adicionar ao painel");
        title.setTextSize(16f);
        title.setTextColor(0xFFECEFF1);
        root.addView(title);

        // ---- widgets nativos
        TextView wLabel = section(ctx, "Widgets");
        root.addView(wLabel);
        LinearLayout wRow = new LinearLayout(ctx);
        wRow.setOrientation(LinearLayout.HORIZONTAL);
        for (final PanelCatalog.Widget w : PanelCatalog.widgets()) {
            TextView card = new TextView(ctx);
            card.setText(w.title);
            card.setTextSize(14f);
            card.setTextColor(0xFFB0BEC5);
            card.setGravity(Gravity.CENTER);
            card.setBackgroundColor(0xFF263238);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, dp(64), 1f);
            lp.setMargins(dp(4), dp(4), dp(4), dp(4));
            wRow.addView(card, lp);
            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismiss();
                    cb.onPick(PanelHost.TYPE_WIDGET, w.id);
                }
            });
        }
        root.addView(wRow);

        // ---- apps instalados
        root.addView(section(ctx, "Apps instalados"));
        List<PanelCatalog.AppInfo> apps = PanelCatalog.installedApps(ctx);
        GridView grid = new GridView(ctx);
        grid.setNumColumns(4);
        grid.setVerticalSpacing(dp(4));
        grid.setAdapter(new PanelCatalog.AppAdapter(apps, 96, d));
        root.addView(grid, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(300)));
        grid.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> p, View v, int i, long id) {
                PanelCatalog.AppInfo app =
                        (PanelCatalog.AppInfo) p.getItemAtPosition(i);
                dismiss();
                cb.onPick(PanelHost.TYPE_APP, app.pkg);
            }
        });

        if (slotFilled) {
            Button clear = new Button(ctx);
            clear.setText("Esvaziar slot");
            root.addView(clear);
            clear.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismiss();
                    cb.onPick(PanelHost.TYPE_EMPTY, null);
                }
            });
        }

        ScrollView scroll = new ScrollView(ctx);
        scroll.addView(root);
        setContentView(scroll);

        Window w = getWindow();
        if (w != null) {
            w.setGravity(Gravity.BOTTOM);
            w.setBackgroundDrawable(new ColorDrawable(0xFF1A1F26));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    private TextView section(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(12f);
        tv.setTextColor(0xFF78909C);
        tv.setPadding(0, dp(12), 0, dp(4));
        return tv;
    }

    private int dp(int v) {
        return (int) (v * d);
    }
}
