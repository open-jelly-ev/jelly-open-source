package dev.jelly.settings;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Jelly Settings — ajustes que a IHU629G escondeu desta versão.
 * v0.1: volume do bip do sensor de ré (PDC) via adaptapi ECARX.
 * Mapeamentos em docs/pdc-volume.md.
 */
public final class MainActivity extends Activity {
    private static final int BG = 0xff0e1116;
    private static final int CARD = 0xff1a222c;
    private static final int TXT = 0xffe8edf2;
    private static final int DIM = 0xff8b98a5;
    private static final int ACCENT = 0xff3d8bff;
    private static final int BTN_BG = 0xff2a3442;

    // Níveis canônicos: 0=off, 1=low, 2=mid, 3=high
    private static final String[] LEVEL_NAMES = {"Desligado", "Baixo", "Médio", "Alto"};

    // Alavancas adaptapi (docs/pdc-volume.md):
    // PARK_ASSIST_SYS_VOLUME → prop 537723392 (write 0/1/2 via conversão)
    private static final int F_PAS_VOL = 537723392;
    private static final int[] PAS_VOL_VALS = {0, 537723393, 537723394, 537723395};
    // PDC_WARNING_VOLUME (IADAS) — inclui OFF
    private static final int F_PDC_WARN_VOL = 671416576;
    private static final int[] PDC_WARN_VALS = {0, 671416577, 671416578, 671416579};
    // PAS_FUNC_RCTA_WARNING_VOLUME → CarAudioManager.setVehicleAlarmLevel —
    // alavanca confirmada no carro. O adaptapi só expõe 1..3; 0 entra via
    // audio_alarm_level. Remap pedido pelo usuário: Desligado/Baixo=0
    // (corte máximo), Médio=1, Alto=2 (original de fábrica).
    private static final int F_VEHICLE_ALARM = 587531520;
    private static final int[] ALARM_LEVELS = {0, 0, 1, 2};
    // SETTING_FUNC_SOUND_WARNING_VOLUME → prop (write 1..3)
    private static final int F_SOUND_WARN = 538771712;
    private static final int[] SOUND_WARN_VALS = {538771713, 538771713, 538771714, 538771715};
    // Switches
    private static final int F_PDC_SWITCH = 537264896;      // → PARKING_AUXILIARY_SWITCH
    private static final int F_PDC_MUTE = 540038912;        // SETTING_FUNC_PDC_MUTE_SWITCH
    private static final int F_PDC_VOLUMES_SW = 588294912;  // PAS_FUNC_PDC_VOLUMES_SWITCH

    private static final int[] DIAG_FUNCS = {
            F_PAS_VOL, F_PDC_WARN_VOL, F_VEHICLE_ALARM, F_SOUND_WARN,
            F_PDC_SWITCH, F_PDC_MUTE, F_PDC_VOLUMES_SW, 588320512 /*PAS_FUNC_PDC_SHOW*/};
    private static final int[] DIAG_PROPS = {
            CarProps.PARKING_AUXILIARY_SWITCH, CarProps.PDC_UART_REQUEST,
            CarProps.PDC_VOLUME_REQUEST, CarProps.PCP_VOLUME_MUTE,
            CarProps.PCP_VOLUME_STATUS, CarProps.PCP_VOLUME_ADJUST,
            CarProps.PCP_VOLUME_MUTE_SET, CarProps.BODY_ALARM_VOLUME_SET,
            CarProps.MCU_DSP_VOLUME_CTR, CarProps.AVAS_VOLUME};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder logBuf = new StringBuilder();
    private TextView statusView;
    private TextView diagView;
    private TextView logView;
    private TextView levelView;
    private final Button[] levelBtns = new Button[4];
    private final Button[] muteBtns = new Button[2];

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildUi();
        connectAndRefresh();
        // Hook de teste via adb: am start -n .../MainActivity --ei level <0..3>
        int level = getIntent().getIntExtra("level", -1);
        if (level >= 0 && level <= 3) {
            ui.postDelayed(() -> applyLevel(level), 1500);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        sv.addView(root);

        TextView title = text("Jelly Settings", 24, TXT, true);
        root.addView(title);
        TextView sub = text("Ajustes escondidos da IHU629G", 14, DIM, false);
        sub.setPadding(0, 0, 0, dp(12));
        root.addView(sub);

        statusView = text("conectando…", 13, DIM, false);
        statusView.setPadding(0, 0, 0, dp(12));
        root.addView(statusView);

        // Card: volume do bip
        LinearLayout card = card(root);
        card.addView(text("Volume do bip do sensor de ré", 17, TXT, true));
        levelView = text("nível atual: —", 13, DIM, false);
        levelView.setPadding(0, dp(4), 0, dp(10));
        card.addView(levelView);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 4; i++) {
            final int lvl = i;
            Button btn = new Button(this);
            btn.setText(LEVEL_NAMES[i]);
            btn.setTextSize(13);
            btn.setAllCaps(false);
            btn.setTextColor(TXT);
            btn.setBackgroundColor(BTN_BG);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            lp.setMargins(2, 0, 2, 0);
            btn.setLayoutParams(lp);
            btn.setOnClickListener(v -> applyLevel(lvl));
            row.addView(btn);
            levelBtns[i] = btn;
        }
        card.addView(row);
        TextView hint = text(
                "Controla o bip de ré gerado no MCU/DSP (não passa pelo mixer de "
                        + "áudio Android). Alavanca confirmada: nível de alarme do "
                        + "veículo — Desligado/Baixo=0 (corte máximo), Médio=1, "
                        + "Alto=2 (valor original de fábrica).",
                12, DIM, false);
        hint.setPadding(0, dp(8), 0, 0);
        card.addView(hint);

        // Card: mudo persistente
        LinearLayout card2 = card(root);
        card2.addView(text("Mudo do sensor de ré", 17, TXT, true));
        TextView muteHint = text(
                "SETTING_FUNC_PDC_MUTE_SWITCH — silenciaria o bip sem mexer no "
                        + "nível salvo, mas esta IHU rejeita a função "
                        + "(não suportada pelo car service). Botões sem efeito.",
                12, DIM, false);
        muteHint.setPadding(0, dp(4), 0, dp(8));
        card2.addView(muteHint);
        LinearLayout muteRow = new LinearLayout(this);
        muteRow.setOrientation(LinearLayout.HORIZONTAL);
        muteBtns[0] = mkBtn("Ativar mudo", v -> writeFunc(F_PDC_MUTE, 1, "mudo on"));
        muteBtns[1] = mkBtn("Desativar", v -> writeFunc(F_PDC_MUTE, 0, "mudo off"));
        muteRow.addView(muteBtns[0]);
        muteRow.addView(muteBtns[1]);
        card2.addView(muteRow);

        // Card: switch do PDC
        LinearLayout card3 = card(root);
        card3.addView(text("Sensor de estacionamento (PDC)", 17, TXT, true));
        TextView swHint = text(
                "PARKING_AUXILIARY_SWITCH (0x2140a151) — liga/desliga o sistema "
                        + "de sensores inteiro, não só o som. O MCU só aceita "
                        + "'ligar': 'Desligar' escreve o mesmo valor (limitação "
                        + "de fábrica).",
                12, DIM, false);
        swHint.setPadding(0, dp(4), 0, dp(8));
        card3.addView(swHint);
        LinearLayout swRow = new LinearLayout(this);
        swRow.setOrientation(LinearLayout.HORIZONTAL);
        swRow.addView(mkBtn("Ligar", v -> writeFunc(F_PDC_SWITCH, 1, "pdc on")));
        swRow.addView(mkBtn("Desligar", v -> writeFunc(F_PDC_SWITCH, 0, "pdc off")));
        card3.addView(swRow);

        // Card: alarm_level via Settings.Global (outra alavanca candidata)
        LinearLayout card4 = card(root);
        card4.addView(text("audio_alarm_level (Settings.Global)", 17, TXT, true));
        TextView alHint = text(
                "A setting crua por trás do nível de alarme — índice de "
                        + "Volume_Level=\"10,19,25\" em /vendor/etc/audio_config.xml. "
                        + "É por este caminho que o nível 0 entra (o setter direto "
                        + "só aceita 1..3).",
                12, DIM, false);
        alHint.setPadding(0, dp(4), 0, dp(8));
        card4.addView(alHint);
        LinearLayout alRow = new LinearLayout(this);
        alRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 1; i <= 3; i++) {
            final int n = i;
            alRow.addView(mkBtn("Nível " + i,
                    v -> runIo(() -> {
                        boolean ok = Settings.Global.putInt(getContentResolver(),
                                "audio_alarm_level", n);
                        log("audio_alarm_level=" + n + ": " + (ok ? "ok" : "falhou"));
                        refresh();
                    })));
        }
        card4.addView(alRow);

        // Card: nível de alarme direto no CarAudioManager (0 pode cortar mais)
        LinearLayout cardAlarm = card(root);
        cardAlarm.addView(text("Alarme do veículo — nível direto", 17, TXT, true));
        TextView arHint = text(
                "CarAudioManager.setVehicleAlarmLevel — a alavanca que de fato "
                        + "controla o bip (validada com ré engatada). O serviço "
                        + "aceita 1..3; o 0 é ignorado — use audio_alarm_level=0 "
                        + "acima para o corte máximo.",
                12, DIM, false);
        arHint.setPadding(0, dp(4), 0, dp(8));
        cardAlarm.addView(arHint);
        LinearLayout arRow = new LinearLayout(this);
        arRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i <= 3; i++) {
            final int n = i;
            arRow.addView(mkBtn(String.valueOf(i),
                    b -> runIo(() -> {
                        log("setVehicleAlarmLevel(" + n + "): "
                                + CarProps.setVehicleAlarmLevel(n));
                        refresh();
                    })));
        }
        cardAlarm.addView(arRow);

        // Card: props VHAL experimentais (escrita direta)
        LinearLayout card5 = card(root);
        card5.addView(text("Escrita VHAL direta (experimental)", 17, TXT, true));
        TextView vhHint = text(
                "Props crus do MCU (semântica não mapeada): PDC_VOLUME_REQUEST "
                        + "0x2140a182 / PCP_VOLUME_ADJUST 0x2140904d / "
                        + "PCP_VOLUME_MUTE_SET 0x2140904e / BODY_ALARM_VOLUME_SET "
                        + "0x214020ae. Podem não ter efeito — ou pedir um bip.",
                12, DIM, false);
        vhHint.setPadding(0, dp(4), 0, dp(8));
        card5.addView(vhHint);
        int[] props = {CarProps.PDC_VOLUME_REQUEST, CarProps.PCP_VOLUME_ADJUST,
                CarProps.PCP_VOLUME_MUTE_SET, CarProps.BODY_ALARM_VOLUME_SET};
        String[] names = {"PDC_VOLUME_REQUEST", "PCP_VOLUME_ADJUST",
                "PCP_VOLUME_MUTE_SET", "BODY_ALARM_VOL"};
        for (int p = 0; p < props.length; p++) {
            final int prop = props[p];
            TextView nm = text(names[p], 13, DIM, false);
            nm.setPadding(0, dp(6), 0, 0);
            card5.addView(nm);
            LinearLayout pr = new LinearLayout(this);
            pr.setOrientation(LinearLayout.HORIZONTAL);
            for (int v = 0; v <= 3; v++) {
                final int val = v;
                pr.addView(mkBtn(String.valueOf(v),
                        b -> runIo(() -> {
                            log("setInt(0x" + Integer.toHexString(prop) + ",0," + val
                                    + "): " + CarProps.setInt(prop, 0, val));
                            refresh();
                        })));
            }
            card5.addView(pr);
        }

        // Log de ações
        LinearLayout card6 = card(root);
        card6.addView(text("Log", 17, TXT, true));
        logView = text("", 12, DIM, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(0, dp(6), 0, 0);
        card6.addView(logView);

        // Diagnóstico
        LinearLayout card7 = card(root);
        LinearLayout dgHead = new LinearLayout(this);
        dgHead.setOrientation(LinearLayout.HORIZONTAL);
        dgHead.setGravity(Gravity.CENTER_VERTICAL);
        dgHead.addView(text("Diagnóstico", 17, TXT, true));
        View spacer = new View(this);
        dgHead.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
        Button upd = mkBtn("Atualizar", v -> refresh());
        upd.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        dgHead.addView(upd);
        card7.addView(dgHead);
        diagView = text("…", 12, DIM, false);
        diagView.setTypeface(Typeface.MONOSPACE);
        diagView.setPadding(0, dp(6), 0, 0);
        card7.addView(diagView);

        setContentView(sv);
    }

    private void connectAndRefresh() {
        runIo(() -> {
            boolean a = EcarxApi.connect(this);
            boolean v = CarProps.connect(this);
            ui.post(() -> statusView.setText(
                    "adaptapi: " + (a ? "ok" : "falhou")
                            + "   ·   vhal: " + (v ? "ok" : "falhou")));
            refresh();
        });
    }

    private void applyLevel(int lvl) {
        runIo(() -> {
            write(F_PAS_VOL, PAS_VOL_VALS[lvl], "PARK_ASSIST_SYS_VOLUME");
            write(F_PDC_WARN_VOL, PDC_WARN_VALS[lvl], "PDC_WARNING_VOLUME");
            // Alarme: direto aceita 1..3; nível 0 só entra via
            // audio_alarm_level (mesmo knob — validado no carro)
            log("setVehicleAlarmLevel(" + ALARM_LEVELS[lvl] + "): "
                    + CarProps.setVehicleAlarmLevel(ALARM_LEVELS[lvl])
                    + " | global=" + Settings.Global.putInt(getContentResolver(),
                            "audio_alarm_level", ALARM_LEVELS[lvl]));
            write(F_SOUND_WARN, SOUND_WARN_VALS[lvl], "SOUND_WARNING_VOLUME");
            ui.postDelayed(this::refresh, 400);
        });
    }

    private void writeFunc(int func, int value, String label) {
        runIo(() -> {
            write(func, value, label);
            ui.postDelayed(this::refresh, 400);
        });
    }

    private void write(int func, int value, String label) {
        int zone = zoneOf(func);
        String r = EcarxApi.setFunc(func, zone, value);
        log(label + " ← " + value + " (zone " + zone + "): " + r);
    }

    private int zoneOf(int func) {
        int[] z = EcarxApi.supportedZones(func);
        return z != null && z.length > 0 ? z[0] : 0;
    }

    private void refresh() {
        runIo(() -> {
            String diag = buildDiag();
            String lvl = currentLevel();
            boolean muteOk = "active".equals(EcarxApi.status(F_PDC_MUTE));
            ui.post(() -> {
                diagView.setText(diag);
                levelView.setText("nível atual: " + lvl);
                for (Button b : muteBtns) {
                    b.setEnabled(muteOk);
                }
            });
        });
    }

    /** Consenso das leituras para destacar o nível atual. */
    private String currentLevel() {
        StringBuilder sb = new StringBuilder();
        sb.append(levelName(getFunc(F_PAS_VOL), PAS_VOL_VALS)).append(" (PAS)");
        sb.append(" · ").append(levelName(getFunc(F_PDC_WARN_VOL), PDC_WARN_VALS)).append(" (PDC)");
        Integer alarm = getFunc(F_VEHICLE_ALARM);
        sb.append(" · ").append(alarmName(alarm)).append(" (alarme)");
        Integer rawAlarm = CarProps.getVehicleAlarmLevel();
        if (rawAlarm != null) {
            sb.append(" lvl=").append(rawAlarm);
        }
        int al = Settings.Global.getInt(getContentResolver(), "audio_alarm_level", -1);
        if (al >= 0) {
            sb.append(" · alarm_level=").append(al);
        }
        return sb.toString();
    }

    private Integer getFunc(int func) {
        return EcarxApi.getFunc(func, zoneOf(func));
    }

    private static String levelName(Integer v, int[] map) {
        if (v == null) {
            return "?";
        }
        for (int i = 0; i < map.length; i++) {
            if (map[i] == v && !(i == 0 && map[1] == v)) {
                return LEVEL_NAMES[i].toLowerCase(Locale.ROOT);
            }
        }
        return String.valueOf(v);
    }

    private static String alarmName(Integer v) {
        if (v == null) {
            return "?";
        }
        switch (v) {
            case 587531521: return "baixo";
            case 587531522: return "médio";
            case 587531523: return "alto";
            case 1: return "baixo(1)";
            case 2: return "médio(2)";
            case 3: return "alto(3)";
            default: return String.valueOf(v);
        }
    }

    private String buildDiag() {
        StringBuilder sb = new StringBuilder();
        sb.append("-- funções adaptapi --\n");
        for (int f : DIAG_FUNCS) {
            sb.append(String.format("0x%08x", f))
                    .append(" st=").append(EcarxApi.status(f))
                    .append(" z=").append(ints(EcarxApi.supportedZones(f)))
                    .append(" sup=").append(ints(EcarxApi.supportedValues(f)))
                    .append(" cur=").append(String.valueOf(getFunc(f)))
                    .append('\n');
        }
        sb.append("\n-- props VHAL --\n");
        for (int p : DIAG_PROPS) {
            sb.append(String.format("0x%08x", p))
                    .append(" = ").append(CarProps.fmt(CarProps.raw(p)))
                    .append('\n');
        }
        sb.append("\n-- settings --\n");
        sb.append("global audio_alarm_level=").append(
                Settings.Global.getInt(getContentResolver(), "audio_alarm_level", -1))
                .append('\n');
        sb.append("system volume_radar=").append(
                Settings.System.getInt(getContentResolver(), "volume_radar", -1))
                .append(" volume_radar_bus=").append(
                Settings.System.getInt(getContentResolver(), "volume_radar_bus", -1))
                .append('\n');
        sb.append("prop radar_volume_level=").append(sysProp("radar_volume_level"))
                .append(" audio.sys.radar_on=").append(sysProp("audio.sys.radar_on"))
                .append('\n');
        return sb.toString();
    }

    private static String sysProp(String key) {
        try {
            Object v = Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class).invoke(null, key);
            return String.valueOf(v);
        } catch (Throwable t) {
            return "err";
        }
    }

    private static String ints(int[] a) {
        if (a == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int x : a) {
            sb.append(sb.length() > 1 ? "," : "")
                    .append(Integer.toHexString(x));
        }
        return sb.append(']').toString();
    }

    private void log(String line) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        logBuf.insert(0, ts + "  " + line + "\n");
        if (logBuf.length() > 2000) {
            logBuf.setLength(2000);
        }
        ui.post(() -> logView.setText(logBuf.toString()));
    }

    private void runIo(Runnable r) {
        new Thread(r, "jellysettings-io").start();
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return tv;
    }

    private LinearLayout card(LinearLayout root) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundColor(CARD);
        int p = dp(14);
        c.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(14));
        c.setLayoutParams(lp);
        root.addView(c);
        return c;
    }

    private Button mkBtn(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setTextColor(TXT);
        b.setBackgroundColor(BTN_BG);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        lp.setMargins(2, 0, 2, 0);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        EcarxApi.disconnect();
        CarProps.disconnect();
    }
}
