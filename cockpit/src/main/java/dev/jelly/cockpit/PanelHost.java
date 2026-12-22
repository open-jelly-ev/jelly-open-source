package dev.jelly.cockpit;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Um slot do dashboard. Guarda o conteúdo (widget nativo ou app hospedado)
 * e sabe seu Rect em coordenadas de tela — é esse rect que posiciona a
 * task freeform por cima. Como a janela hospedada fica ACIMA da activity,
 * o slot de app mostra só um placeholder escuro com ícone/nome.
 */
public final class PanelHost extends FrameLayout {

    public static final int TYPE_EMPTY = 0;
    public static final int TYPE_WIDGET = 1;
    public static final int TYPE_APP = 2;

    int type = TYPE_EMPTY;
    String ref;        // widget id ou packageName
    float weight = 1f; // fração da largura dentro do PanelLayout

    private final PanelLayout owner;
    private final float d;

    PanelHost(Context ctx, PanelLayout owner) {
        super(ctx);
        this.owner = owner;
        this.d = ctx.getResources().getDisplayMetrics().density;
        setBackgroundColor(0xFF12161B);
        setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                owner.onPickRequest(PanelHost.this);
                return true;
            }
        });
    }

    /** Reconstrói o conteúdo do slot conforme type/ref. */
    void render() {
        removeAllViews();
        if (type == TYPE_WIDGET) {
            addView(PanelCatalog.create(getContext(), ref),
                    new LayoutParams(LayoutParams.MATCH_PARENT,
                            LayoutParams.MATCH_PARENT));
            addChrome();
        } else if (type == TYPE_APP) {
            addView(appPlaceholder(),
                    new LayoutParams(LayoutParams.MATCH_PARENT,
                            LayoutParams.MATCH_PARENT));
            addChrome();
        } else {
            addView(emptyPlaceholder(),
                    new LayoutParams(LayoutParams.MATCH_PARENT,
                            LayoutParams.MATCH_PARENT));
        }
    }

    /** Botão "×" no canto: esvazia o slot. */
    private void addChrome() {
        TextView close = new TextView(getContext());
        close.setText("×");
        close.setTextSize(18f);
        close.setTextColor(0xFF78909C);
        close.setGravity(Gravity.CENTER);
        int sz = dp(28);
        LayoutParams lp = new LayoutParams(sz, sz, Gravity.TOP | Gravity.END);
        addView(close, lp);
        close.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                owner.onClearRequest(PanelHost.this);
            }
        });
    }

    /** Slot vazio: "+" central abre o picker. */
    private View emptyPlaceholder() {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        TextView plus = new TextView(getContext());
        plus.setText("+");
        plus.setTextSize(44f);
        plus.setTextColor(0xFF546E7A);
        plus.setGravity(Gravity.CENTER);
        TextView hint = new TextView(getContext());
        hint.setText("toque p/ adicionar");
        hint.setTextSize(12f);
        hint.setTextColor(0xFF546E7A);
        hint.setGravity(Gravity.CENTER);
        box.addView(plus);
        box.addView(hint);
        box.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                owner.onPickRequest(PanelHost.this);
            }
        });
        return box;
    }

    /** Placeholder do app hospedado (a janela real cobre este slot). */
    private View appPlaceholder() {
        Context ctx = getContext();
        PackageManager pm = ctx.getPackageManager();
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        String label = ref;
        Drawable icon = null;
        try {
            label = String.valueOf(pm.getApplicationLabel(
                    pm.getApplicationInfo(ref, 0)));
            icon = pm.getApplicationIcon(ref);
        } catch (Throwable t) {
            // pacote sumiu — mostra o nome cru
        }
        if (icon != null) {
            ImageView iv = new ImageView(ctx);
            iv.setImageDrawable(icon);
            int sz = dp(56);
            box.addView(iv, new LinearLayout.LayoutParams(sz, sz));
        }
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(13f);
        tv.setTextColor(0xFF90A4AE);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, dp(8), 0, 0);
        box.addView(tv);
        TextView sub = new TextView(ctx);
        sub.setText("app hospedado");
        sub.setTextSize(10f);
        sub.setTextColor(0xFF546E7A);
        sub.setGravity(Gravity.CENTER);
        box.addView(sub);
        return box;
    }

    /** Bounds do slot em coordenadas de tela (posiciona a task freeform). */
    Rect screenRect() {
        int[] loc = new int[2];
        getLocationOnScreen(loc);
        return new Rect(loc[0], loc[1],
                loc[0] + getWidth(), loc[1] + getHeight());
    }

    void fillSlot(int newType, String newRef) {
        type = newType;
        ref = newRef;
        render();
    }

    void clear() {
        type = TYPE_EMPTY;
        ref = null;
        render();
    }

    private int dp(int v) {
        return (int) (v * d);
    }
}
