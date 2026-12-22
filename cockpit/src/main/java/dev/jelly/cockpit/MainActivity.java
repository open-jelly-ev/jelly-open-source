package dev.jelly.cockpit;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Dashboard: rail lateral esquerdo (~56dp: relógio, bateria, atalhos) +
 * PanelLayout com os slots. A MainActivity informa ao CockpitService os
 * bounds desejados de cada app hospedado (HostedProvider) — o serviço
 * lança/posiciona/remove as tasks freeform.
 */
public final class MainActivity extends Activity {

    private PanelLayout panels;
    private TextView clock;
    private TextView batt;
    private TextView bootToggle;
    private float d;

    private final Handler ticker = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat hhmm = new SimpleDateFormat("HH:mm", Locale.US);

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            clock.setText(hhmm.format(new Date()));
            refreshBattery();
            ticker.postDelayed(this, 1_000);
        }
    };

    private final CockpitService.HostedProvider provider =
            new CockpitService.HostedProvider() {
                @Override
                public Map<String, Rect> hostedBounds() {
                    Map<String, Rect> m = new HashMap<String, Rect>();
                    panels.fillHostedBounds(m);
                    return m;
                }
            };

    private final PanelLayout.Callback panelCb = new PanelLayout.Callback() {
        @Override
        public void onPickRequest(PanelHost host) {
            showPicker(host);
        }

        @Override
        public void onClearRequest(PanelHost host) {
            clearSlot(host);
        }

        @Override
        public void onBoundsChanged() {
            persistAndApply();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        d = getResources().getDisplayMetrics().density;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(0xFF000000);
        root.addView(buildRail(), new LinearLayout.LayoutParams(
                dp(56), LinearLayout.LayoutParams.MATCH_PARENT));

        panels = new PanelLayout(this);
        panels.setCallback(panelCb);
        panels.setSlots(ConfigStore.load(this));
        root.addView(panels, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        setContentView(root);
        startForegroundService(CockpitService.intent(this));
        CockpitService.setProvider(provider);
    }

    // ------------------------------------------------------------ rail

    private View buildRail() {
        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        rail.setBackgroundColor(0xFF0E141A);
        rail.setPadding(0, dp(8), 0, dp(8));

        clock = new TextView(this);
        clock.setTextSize(15f);
        clock.setTextColor(0xFFECEFF1);
        clock.setText("--:--");
        rail.addView(clock);

        batt = new TextView(this);
        batt.setTextSize(11f);
        batt.setTextColor(0xFF90A4AE);
        batt.setPadding(0, dp(2), 0, dp(6));
        batt.setText("—");
        rail.addView(batt);

        View div = new View(this);
        div.setBackgroundColor(0xFF263238);
        rail.addView(div, new LinearLayout.LayoutParams(dp(36), dp(1)));

        rail.addView(railButton("Painéis", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // reaplica bounds e relança tasks mortas imediatamente
                CockpitService.kick();
                Toast.makeText(MainActivity.this,
                        "reaplicando painéis", Toast.LENGTH_SHORT).show();
            }
        }));
        rail.addView(railButton("+ Slot", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickForNextSlot();
            }
        }));
        rail.addView(railButton("Presets", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showPresets();
            }
        }));

        TextView spacer = new TextView(this);
        rail.addView(spacer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        bootToggle = new TextView(this);
        bootToggle.setTextSize(10f);
        bootToggle.setTextColor(0xFF78909C);
        bootToggle.setGravity(Gravity.CENTER);
        bootToggle.setPadding(dp(4), dp(6), dp(4), dp(6));
        refreshBootLabel();
        bootToggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ConfigStore.setOpenOnBoot(MainActivity.this,
                        !ConfigStore.openOnBoot(MainActivity.this));
                refreshBootLabel();
            }
        });
        rail.addView(bootToggle);
        return rail;
    }

    private TextView railButton(String label, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(11f);
        b.setTextColor(0xFFCFD8DC);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(2), dp(10), dp(2), dp(10));
        b.setOnClickListener(l);
        return b;
    }

    private void refreshBootLabel() {
        bootToggle.setText("boot\n"
                + (ConfigStore.openOnBoot(this) ? "ON" : "off"));
    }

    private void refreshBattery() {
        try {
            Intent i = registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) {
                return;
            }
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (level < 0 || scale <= 0) {
                return;
            }
            boolean charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            batt.setText((level * 100 / scale) + "%" + (charging ? " +" : ""));
        } catch (Throwable t) {
            // sem bateria na unidade — mantém "—"
        }
    }

    // ------------------------------------------------------------ slots

    /** Picker para o primeiro slot vazio — ou um slot novo se houver espaço. */
    private void pickForNextSlot() {
        final PanelHost target = panels.firstEmptyOrNull();
        if (target == null && !panels.canAddSlot()) {
            Toast.makeText(this, "máximo de " + PanelLayout.MAX_SLOTS
                    + " painéis", Toast.LENGTH_SHORT).show();
            return;
        }
        new PanelPickerSheet(this, false, new PanelPickerSheet.OnPick() {
            @Override
            public void onPick(int type, String ref) {
                if (target != null) {
                    target.fillSlot(type, ref);
                } else {
                    panels.addSlot(type, ref);
                }
                persistAndApply();
            }
        }).show();
    }

    private void showPicker(final PanelHost host) {
        new PanelPickerSheet(this, host.type != PanelHost.TYPE_EMPTY,
                new PanelPickerSheet.OnPick() {
                    @Override
                    public void onPick(int type, String ref) {
                        if (type == PanelHost.TYPE_EMPTY) {
                            clearSlot(host);
                        } else {
                            if (host.type == PanelHost.TYPE_APP) {
                                // trocando um app hospedado por outro conteúdo
                                removeHostedTask(host.ref);
                            }
                            host.fillSlot(type, ref);
                        }
                        persistAndApply();
                    }
                }).show();
    }

    private void clearSlot(PanelHost host) {
        if (host.type == PanelHost.TYPE_APP && host.ref != null) {
            removeHostedTask(host.ref);
        }
        host.clear();
        persistAndApply();
    }

    private void removeHostedTask(String pkg) {
        int taskId = FreeformTasks.findTaskId(this, pkg);
        if (taskId >= 0) {
            FreeformTasks.removeTask(taskId);
        }
    }

    private void persistAndApply() {
        ConfigStore.save(this, panels.model());
        CockpitService.kick();
    }

    // ------------------------------------------------------------ presets

    private void showPresets() {
        final List<String> names = ConfigStore.presetNames(this);
        String[] items = new String[names.size() + 1];
        for (int i = 0; i < names.size(); i++) {
            items[i] = names.get(i);
        }
        items[names.size()] = "Salvar layout atual…";
        new AlertDialog.Builder(this)
                .setTitle("Presets")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dlg, int which) {
                        if (which < names.size()) {
                            applyPreset(names.get(which));
                        } else {
                            promptPresetName();
                        }
                    }
                })
                .setNegativeButton("Fechar", null)
                .show();
    }

    private void applyPreset(String name) {
        List<ConfigStore.Slot> slots = ConfigStore.loadPreset(this, name);
        if (slots == null) {
            Toast.makeText(this, "preset inválido", Toast.LENGTH_SHORT).show();
            return;
        }
        // fecha tasks de apps que não estão no preset novo
        for (ConfigStore.Slot s : panels.model()) {
            if (s.type == PanelHost.TYPE_APP && s.ref != null) {
                boolean still = false;
                for (ConfigStore.Slot n : slots) {
                    if (n.type == PanelHost.TYPE_APP && s.ref.equals(n.ref)) {
                        still = true;
                    }
                }
                if (!still) {
                    removeHostedTask(s.ref);
                }
            }
        }
        panels.setSlots(slots);
        persistAndApply();
    }

    private void promptPresetName() {
        final EditText in = new EditText(this);
        in.setHint("nome do preset");
        new AlertDialog.Builder(this)
                .setTitle("Salvar preset")
                .setView(in)
                .setPositiveButton("Salvar", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String name = in.getText().toString().trim();
                        if (!name.isEmpty()) {
                            ConfigStore.savePreset(MainActivity.this, name,
                                    panels.model());
                        }
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    // ------------------------------------------------------------ ciclo

    @Override
    protected void onResume() {
        super.onResume();
        ticker.post(tick);
        CockpitService.setProvider(provider);
        CockpitService.kick();
    }

    @Override
    protected void onPause() {
        ticker.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        CockpitService.setProvider(null);
        super.onDestroy();
    }

    private int dp(int v) {
        return (int) (v * d);
    }
}
