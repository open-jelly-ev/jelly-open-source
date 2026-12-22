package dev.jelly.cockpit;

import android.content.Context;
import android.graphics.Rect;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A área principal do dashboard: 1–3 PanelHost lado a lado separados por
 * divisor arrastável (razão livre — os pesos dos vizinhos são ajustados
 * no drag). Ao soltar, avisa para reaplicar os bounds das tasks hospedadas.
 */
public final class PanelLayout extends LinearLayout {

    public static final int MAX_SLOTS = 3;

    public interface Callback {
        void onPickRequest(PanelHost host);

        void onClearRequest(PanelHost host);

        /** Divisor solto ou layout mudou — recalcular bounds/serializar. */
        void onBoundsChanged();
    }

    private final List<PanelHost> hosts = new ArrayList<PanelHost>();
    private Callback cb;
    private final float d;

    public PanelLayout(Context ctx) {
        super(ctx);
        d = ctx.getResources().getDisplayMetrics().density;
        setOrientation(HORIZONTAL);
        setBackgroundColor(0xFF000000);
    }

    public void setCallback(Callback cb) {
        this.cb = cb;
    }

    /** Reconstrói os slots a partir do modelo persistido. */
    public void setSlots(List<ConfigStore.Slot> slots) {
        hosts.clear();
        removeAllViews();
        for (ConfigStore.Slot s : slots) {
            PanelHost h = new PanelHost(getContext(), this);
            h.type = s.type;
            h.ref = s.ref;
            h.weight = s.weight > 0 ? s.weight : 1f;
            h.render();
            hosts.add(h);
        }
        for (int i = 0; i < hosts.size(); i++) {
            PanelHost h = hosts.get(i);
            addView(h, new LinearLayout.LayoutParams(
                    0, LayoutParams.MATCH_PARENT, h.weight));
            if (i < hosts.size() - 1) {
                addView(makeDivider(h, hosts.get(i + 1)),
                        new LinearLayout.LayoutParams(
                                dp(12), LayoutParams.MATCH_PARENT));
            }
        }
        notifyBounds();
    }

    /** Modelo atual (para ConfigStore.save). */
    public List<ConfigStore.Slot> model() {
        List<ConfigStore.Slot> out = new ArrayList<ConfigStore.Slot>();
        for (PanelHost h : hosts) {
            ConfigStore.Slot s = new ConfigStore.Slot(h.type, h.ref, h.weight);
            out.add(s);
        }
        return out;
    }

    /** pkg -> rect de tela dos slots que hospedam apps. */
    public void fillHostedBounds(Map<String, Rect> out) {
        for (PanelHost h : hosts) {
            if (h.type == PanelHost.TYPE_APP && h.ref != null && h.getWidth() > 0) {
                out.put(h.ref, h.screenRect());
            }
        }
    }

    public PanelHost firstEmptyOrNull() {
        for (PanelHost h : hosts) {
            if (h.type == PanelHost.TYPE_EMPTY) {
                return h;
            }
        }
        return null;
    }

    public boolean canAddSlot() {
        return hosts.size() < MAX_SLOTS;
    }

    /** Adiciona slot no fim com o conteúdo escolhido. */
    public PanelHost addSlot(int type, String ref) {
        List<ConfigStore.Slot> slots = model();
        slots.add(new ConfigStore.Slot(type, ref, 1f));
        setSlots(slots);
        return hosts.get(hosts.size() - 1);
    }

    // ------------------------------------------------------------ divisor

    private View makeDivider(final PanelHost left, final PanelHost right) {
        FrameLayout div = new FrameLayout(getContext());
        View grip = new View(getContext());
        grip.setBackgroundColor(0xFF37474F);
        div.addView(grip, new FrameLayout.LayoutParams(
                dp(3), LayoutParams.MATCH_PARENT, Gravity.CENTER));
        div.setOnTouchListener(new OnTouchListener() {
            private float downX;
            private float baseL;
            private float baseR;
            private float combinedW;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        baseL = left.getWidth();
                        baseR = right.getWidth();
                        combinedW = left.weight + right.weight;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float total = baseL + baseR;
                        if (total <= 0 || combinedW <= 0) {
                            return true;
                        }
                        float f = (baseL + (e.getRawX() - downX)) / total;
                        // trava: nenhum vizinho abaixo de 15% do par
                        f = Math.max(0.15f, Math.min(0.85f, f));
                        left.weight = f * combinedW;
                        right.weight = (1f - f) * combinedW;
                        ((LinearLayout.LayoutParams) left.getLayoutParams())
                                .weight = left.weight;
                        ((LinearLayout.LayoutParams) right.getLayoutParams())
                                .weight = right.weight;
                        left.requestLayout();
                        right.requestLayout();
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        notifyBounds();
                        return true;
                    default:
                        return false;
                }
            }
        });
        return div;
    }

    // ------------------------------------------------------------ callbacks

    void onPickRequest(PanelHost h) {
        if (cb != null) {
            cb.onPickRequest(h);
        }
    }

    void onClearRequest(PanelHost h) {
        if (cb != null) {
            cb.onClearRequest(h);
        }
    }

    private void notifyBounds() {
        if (cb != null) {
            cb.onBoundsChanged();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        notifyBounds();
    }

    private int dp(int v) {
        return (int) (v * d);
    }
}
