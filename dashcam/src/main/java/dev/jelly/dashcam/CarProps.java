package dev.jelly.dashcam;

import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Acesso reflexivo ao CarPropertyManager (APIs ocultas do android.car).
 * Só leituras — nunca chama set*Property. IDs de
 * docs/vhal.md — o mapa completo sai de dumpsys car_service na unidade.
 */
public final class CarProps {
    private static final String TAG = "CarProps";

    // IDs VHAL confirmados no carro (IHU629G)
    public static final int PERF_VEHICLE_SPEED = 291504647;         // float, m/s
    public static final int PERF_VEHICLE_SPEED_DISPLAY = 291504648; // int, bruto painel
    public static final int CURRENT_GEAR = 289408001;               // int bitmask (usado pelo GearMonitor do DualDashcam)
    public static final int GEAR_SELECTION = 557875215;             // 0x2140800f, int bitmask (dump: GEAR_SELECTION)
    public static final int IGNITION_STATE = 557875211;             // 0x2140800b, int — enum AOSP: LOCK=1, OFF=2, ACC=3, ON=4, START=5
    public static final int SOC_SLEEP_SIGN = 557879312;             // 0x21409010 — sinal de sono do SoC (MCU)
    public static final int TURN_LEVER = 557883909;                 // BCM_TURN_LEVER_STATUS (0=none,1=left,2=right)
    public static final int PERF_ODOMETER = 291504644;              // float, km

    // Painel de instrumentos queimado no vídeo (peekPanel) — fontes de
    // seta/freio/ré/farol. Semântica de valor ainda não validada no carro:
    // o events.jsonl do IncidentWatch é o canal de calibração.
    public static final int TURN_SIGNAL_STATE = 289408008;          // 0x11400408 AOSP (0=none,1=left,2=right)
    public static final int HIGH_BEAM_LIGHTS_STATE = 289410561;     // 0x11400e01 AOSP
    public static final int HAZARD_LIGHTS_STATE = 289410563;        // 0x11400e03 AOSP
    public static final int BODY_TURN_LEFT_SIGNAL_STATE = 557850780;   // 0x2140209c BCM: saída da lâmpada (pisca real?)
    public static final int BODY_TURN_RIGHT_SIGNAL_STATE = 557850781;  // 0x2140209d
    public static final int HIGH_BEAM_LIGHTS_SWITCH = 557850786;    // 0x214020a2 fallback do estado
    public static final int REVERSE_SIGNAL = 557875237;             // 0x21408025
    public static final int BRAKE_PEDAL_POSITION = 557885059;       // 0x2140a683 escala a calibrar

    // Candidatos em calibração (painel) — semântica desconhecida
    public static final int BCM_HAZARD_STS = 557885234;             // 0x2140a632 BCM_HazardSts (lê null)
    public static final int VEHIC_EXT_LIGHT_OUTPUT = 557883781;     // 0x2140a185 luzes externas (lê 0 — morto?)
    public static final int BREAK_PEDAL_SWICTH_INVALID = 557884001; // 0x2140a261 flag de invalidade do switch
    public static final int HEADLIGHTS_STATE = 289410560;           // 0x11400e00 AOSP (lê 1 fixo — morto?)
    public static final int HEADLIGHTS_SWITCH = 557850787;          // 0x214020a3
    public static final int PARKING_BRAKE_ON = 557875212;           // 0x2140800c freio de mão
    public static final int VCU_STS_BRK_SWITCH1 = 557885019;        // 0x2140a85b switch do pedal (VCU)
    public static final int MMI_ESC_BRAKE_PEDAL = 557887562;        // 0x2140b04a pedal de freio (ESC)
    public static final int IPKWARN_EPB_LIGHT = 557884803;          // 0x2140a583 telltale (P) do cluster
    public static final int ESC_EPB_STS = 557884934;                // 0x2140a606 status EPB (ESC)
    public static final int AUTO_HOLD_SWITCH_STATUS = 557883745;    // 0x2140a161 auto-hold
    public static final int DRIVE_AUTO_HOLD = 557850763;            // 0x2140208b auto-hold (drive)
    public static final int AUTO_HOLD_OPERATION_REQUEST = 557883910;// 0x2140a206 pedido de hold
    public static final int MCU_HOLD_ON_NETWORK = 557864202;        // 0x2140450a hold na rede (MCU)
    public static final int ESC_HBB_STS = 557884932;                // 0x2140a604 hold hidráulico?
    public static final int ESC_CDP_ACTIVE = 557885005;             // 0x2140a84d decel. p/ parking
    public static final int IPKWARN_PARK = 557884816;               // 0x2140a590 telltale PARK cluster
    public static final int ESC_MCYLINDER_PRESSURE = 557885039;     // 0x2140a86f pressão do cilindro-mestre

    // Bits retornados por peekPanel()
    public static final int PANEL_LAMP_L = 1;    // lâmpada seta esq (pisca real)
    public static final int PANEL_LAMP_R = 2;    // lâmpada seta dir
    public static final int PANEL_TURN_L = 4;    // alavanca/estado esq (fallback)
    public static final int PANEL_TURN_R = 8;    // alavanca/estado dir
    public static final int PANEL_HAZARD = 16;
    public static final int PANEL_BRAKE = 32;
    public static final int PANEL_REVERSE = 64;
    public static final int PANEL_HIGHBEAM = 128;
    public static final int PANEL_PARK = 256;    // freio de estacionamento (EPB)
    public static final int PANEL_AUTOHOLD = 512; // auto-hold segurando
    // marcha crua vai nos bits 16..20 (P=4, R=2, N=1, D=8, D1..9 >= 16)
    public static final int PANEL_GEAR_SHIFT = 16;
    public static final int PANEL_GEAR_MASK = 0x1F << PANEL_GEAR_SHIFT;

    // Sinais de incidente (auto-lock) — semântica de valor inferida do nome;
    // o events.jsonl do IncidentWatch é o canal de calibração.
    public static final int ADAS_EMERGENCY_RECORD_REQ = 557858917;    // 0x21404065 pedido de gravação de emergência (ADAS)
    public static final int ACU_CRASHOUTPUTSTS = 557884823;           // 0x2140a597 saída de crash do airbag (ACU)
    public static final int DRIVE_RADAR_CRASH_OUTPUT_STATE = 557875217; // 0x21408011 crash do radar
    public static final int SRS_CRASH_OUTPUT_STATUS_CHECK_SUM = 557875231; // 0x2140801f checksum do crash SRS
    public static final int ESP_LAT_LONG_ACCEL = 557862916;           // 0x21405004 aceleração lat/long do ESP
    public static final int DVR_EMERGENCY_COMMAND = 557862926;        // 0x2140500e comando de emergência DVR
    public static final int BMSH_FIRE_ALARM = 557885450;              // 0x2140a80a alarme de incêndio BMS
    public static final int BCM_HOOD_STATUS = 557875230;              // 0x2140801e capô
    public static final int BODY_DOOR_LOCK_STATE = 557850812;         // 0x214020bc trava das portas
    public static final int BODY_DOOR_UNLOCK_STATE = 557850813;       // 0x214020bd destrava das portas
    public static final int BODY_DOOR_TRUNK_DOOR_POS = 557850643;     // 0x21402013 posição porta-malas
    public static final int DOOR_MOVE = 373295873;                    // 0x16400b01 movimento de porta
    public static final int TBOX_ALL_DOOR_LOCK = 557884197;           // 0x2140a325 trava total (TBOX)
    public static final int VCU_ANTITHEFT_SET_RESP = 557885574;       // 0x2140a886 resposta antifurto VCU
    public static final int IPU_ANTITHEFT_SET_RESP = 557885579;       // 0x2140a88b resposta antifurto IPU
    public static final int PEPS_WARNING_STOP_EMERGENCY = 557883704;  // 0x2140a138 warning PEPS

    private static Object car;
    // volatile: peekRaw lê sob PEEK_LOCK, sem o monitor da classe (ver peekRaw)
    private static volatile Object propMgr;
    private static volatile Method mGetProperty;
    private static volatile Method mGetValue;
    private static Context appCtx;
    private static long lastConnectTry;

    // Lock próprio do peek: o monitor da classe pode ficar ~5s em connect()
    // (retry do getCarManager) e travaria o GL thread que chama peekSystemCamBusy.
    private static final Object PEEK_LOCK = new Object();

    private CarProps() {
    }

    public static synchronized boolean connect(Context ctx) {
        if (propMgr != null) {
            return true;
        }
        if (ctx != null) {
            appCtx = ctx.getApplicationContext();
        }
        disconnect(); // libera uma instância órfã de tentativa anterior
        lastConnectTry = System.currentTimeMillis();
        try {
            Class<?> carClass = Class.forName("android.car.Car");
            car = carClass.getMethod("createCar", Context.class).invoke(null, appCtx);
            // createCar pode devolver instância já conectando/conectada
            Method isConnected = car.getClass().getMethod("isConnected");
            if (!Boolean.TRUE.equals(isConnected.invoke(car))) {
                try {
                    car.getClass().getMethod("connect").invoke(car);
                } catch (Throwable t) {
                    // IllegalStateException "already connected or connecting" é benigna
                    Log.d(TAG, "connect(): " + t.getCause());
                }
            }
            // Se ainda está conectando, getCarManager pode falhar — retry até 5s
            for (int i = 0; i < 50 && propMgr == null; i++) {
                try {
                    propMgr = car.getClass().getMethod("getCarManager", String.class)
                            .invoke(car, "property");
                } catch (Throwable t) {
                    Thread.sleep(100);
                }
            }
            if (propMgr == null) {
                throw new IllegalStateException("getCarManager(property) timeout");
            }
            Class<?> propMgrClass = propMgr.getClass();
            mGetProperty = propMgrClass.getMethod("getProperty", int.class, int.class);
            Class<?> cpv = Class.forName("android.car.hardware.CarPropertyValue");
            mGetValue = cpv.getMethod("getValue");
            Log.i(TAG, "Car property manager conectado");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "connect failed", t);
            propMgr = null;
            return false;
        }
    }

    public static synchronized void disconnect() {
        if (car != null) {
            try {
                car.getClass().getMethod("disconnect").invoke(car);
            } catch (Throwable t) {
                Log.w(TAG, "disconnect: " + t.getMessage());
            }
        }
        car = null;
        propMgr = null;
    }

    /** Retorna o valor cru da propriedade ou null se indisponível. */
    public static synchronized Object raw(int propId) {
        if (propMgr == null) {
            // Retry lazy: após BOOT_COMPLETED o Car service pode ainda não estar
            // pronto — retenta a cada ~2s em vez de ficar mudo a sessão inteira
            if (appCtx != null && System.currentTimeMillis() - lastConnectTry > 2_000) {
                connect(appCtx);
            }
            if (propMgr == null) {
                return null;
            }
        }
        try {
            Object cpv = mGetProperty.invoke(propMgr, propId, 0);
            return cpv == null ? null : mGetValue.invoke(cpv);
        } catch (Throwable t) {
            return null;
        }
    }

    public static float getFloat(int propId, float fallback) {
        Object v = raw(propId);
        if (v instanceof Number) {
            return ((Number) v).floatValue();
        }
        return fallback;
    }

    public static int getInt(int propId, int fallback) {
        Object v = raw(propId);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v instanceof int[]) {
            int[] arr = (int[]) v;
            return arr.length > 0 ? arr[0] : fallback;
        }
        return fallback;
    }

    /**
     * Velocidade em km/h real. Validado contra GNSS em teste de direção
     * (936 amostras): PERF_VEHICLE_SPEED cru bate gps com mediana 1.002 —
     * é a velocidade verdadeira, enquanto a prop de display/18 (valor do
     * painel) super-lê ~4.2% conforme exigido por norma de velocímetro.
     * Preferência: spd cru; fallback spd_disp/18 (fórmula do com.ex.auto).
     */
    public static float speedKmh() {
        float spd = getFloat(PERF_VEHICLE_SPEED, Float.NaN);
        if (!Float.isNaN(spd)) {
            return spd;
        }
        int raw = getInt(PERF_VEHICLE_SPEED_DISPLAY, -1);
        return raw >= 0 ? raw / 18.0f : Float.NaN;
    }

    /** Leitura sem connect() — para chamadores que não podem bloquear. */
    private static Object peekRaw(int propId) {
        Object mgr = propMgr;
        Method get = mGetProperty;
        Method val = mGetValue;
        if (mgr == null || get == null) {
            return null;
        }
        synchronized (PEEK_LOCK) {
            try {
                Object cpv = get.invoke(mgr, propId, 0);
                return cpv == null ? null : val.invoke(cpv);
            } catch (Throwable t) {
                return null;
            }
        }
    }

    /** Int cru sem conectar — ilegível/ausente → -1. Seguro de qualquer thread. */
    public static int peekInt(int propId) {
        Object v = peekRaw(propId);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v instanceof int[]) {
            int[] a = (int[]) v;
            return a.length > 0 ? a[0] : -1;
        }
        return -1;
    }

    /**
     * Ré ativa: a câmera de ré do sistema (rvc) precisa do
     * bdstar.render.engine — AVM/RVC/DVR compartilham as mesmas câmeras
     * físicas (mDvrCameraLock). Tri-state: TRUE/FALSE ou null quando nenhuma
     * prop responde (não acusa nem libera — mantém o estado anterior).
     * Nunca chama connect(): seguro de chamar de qualquer thread.
     *
     * Seta NÃO entra aqui: a PiP de ponto-cego no sinal era do EX Sapo e
     * está desativada — liberar o feed na seta só congelava a gravação
     * inteira (render é frame-driven) sem ninguém usar a câmera.
     */
    public static Boolean peekSystemCamBusy() {
        Object g = peekRaw(CURRENT_GEAR);
        if (!(g instanceof Number)) {
            g = peekRaw(GEAR_SELECTION);
        }
        if (!(g instanceof Number)) {
            return null; // sem leitura utilizável: não acusa nem libera
        }
        return ((Number) g).intValue() == 2 ? Boolean.TRUE : Boolean.FALSE;
    }

    private static boolean nonzero(Object v) {
        if (v instanceof Number) {
            return ((Number) v).doubleValue() != 0;
        }
        if (v instanceof int[]) {
            for (int x : (int[]) v) {
                if (x != 0) {
                    return true;
                }
            }
        }
        if (v instanceof float[]) {
            for (float x : (float[]) v) {
                if (x != 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int intOrZero(Object v) {
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    /**
     * Estado do painel de instrumentos (setas/freio/ré/farol) como bitmask
     * PANEL_*. Mesma regra do peekSystemCamBusy: só peekRaw — nunca conecta,
     * seguro de chamar do GL thread.
     *
     * Semântica calibrada no carro (events/jsonl, 2026-12-11):
     *   BODY_TURN_*_SIGNAL_STATE: 2=apagada; pisca como 2↔1 na seta e
     *     2↔17 no pisca-alerta → acesa = v ∉ {0,2}; hazard = v==17.
     *   TURN_LEVER 0/1/2 confiável; TURN_SIGNAL_STATE lê 0 sempre (morta);
     *     HAZARD_LIGHTS_STATE/HIGH_BEAM_LIGHTS_STATE leem 1 fixo (mortas).
     *   Farol alto: HIGH_BEAM_LIGHTS_SWITCH responde ao comando.
     *   Freio: BRAKE_PEDAL_POSITION lê 0.0 sempre e VCU_STS_BRK_SWITCH1 nunca
     *     transita (mortos). MMI_ESC_BRAKE_PEDAL alterna 4↔5 nos apertos —
     *     bit0=pressionado (calibrado no carro).
     */
    public static int peekPanel() {
        int bits = 0;
        int lampL = intOrZero(peekRaw(BODY_TURN_LEFT_SIGNAL_STATE));
        int lampR = intOrZero(peekRaw(BODY_TURN_RIGHT_SIGNAL_STATE));
        if (lampL != 0 && lampL != 2) {
            bits |= PANEL_LAMP_L;
        }
        if (lampR != 0 && lampR != 2) {
            bits |= PANEL_LAMP_R;
        }
        if (lampL == 17 || lampR == 17) {
            bits |= PANEL_HAZARD;
        }
        int lever = intOrZero(peekRaw(TURN_LEVER));
        if (lever == 1) {
            bits |= PANEL_TURN_L;
        }
        if (lever == 2) {
            bits |= PANEL_TURN_R;
        }
        Object bp = peekRaw(BRAKE_PEDAL_POSITION);
        if (bp instanceof Number) {
            double b = ((Number) bp).doubleValue();
            if (b > (b <= 1.0 ? 0.02 : 2.0)) {
                bits |= PANEL_BRAKE;
            }
        } else if (nonzero(bp)) {
            bits |= PANEL_BRAKE; // prop em array: qualquer elemento ≠0 = pedal
        }
        // Pedal: ESC alterna 4↔5 (bit0=pressionado); PARKING_BRAKE_ON está
        // mal rotulado nesta IHU — transita em sincronia com o pedal (3-14ms)
        if (nonzero(peekRaw(VCU_STS_BRK_SWITCH1))
                || (intOrZero(peekRaw(MMI_ESC_BRAKE_PEDAL)) & 1) != 0
                || nonzero(peekRaw(PARKING_BRAKE_ON))) {
            bits |= PANEL_BRAKE;
        }
        int gear = intOrZero(peekRaw(CURRENT_GEAR));
        if (gear == 0) {
            gear = intOrZero(peekRaw(GEAR_SELECTION));
        }
        bits |= (gear & 0x1F) << PANEL_GEAR_SHIFT;
        if (gear == 2 || nonzero(peekRaw(REVERSE_SIGNAL))) {
            bits |= PANEL_REVERSE;
        }
        if (nonzero(peekRaw(HIGH_BEAM_LIGHTS_SWITCH))) {
            bits |= PANEL_HIGHBEAM;
        }
        // EPB de verdade é ESC_EPB_STS (1=engatado; transitou no acionamento
        // manual). PARKING_BRAKE_ON é pedal — não é freio de estacionamento.
        if (intOrZero(peekRaw(ESC_EPB_STS)) != 0
                || nonzero(peekRaw(IPKWARN_EPB_LIGHT))) {
            bits |= PANEL_PARK;
        }
        // Auto-hold segurando: hold é hidráulico do ESC — nenhuma prop
        // reporta o estado direto (mcylP/hbbSts/cdpAct/aholdReq mortos).
        // DRIVE_AUTO_HOLD=true é "armado", não "segurando". Assinatura:
        // armado + em D + parado + pedal solto — nesse estado o hold é o
        // que segura o carro (senão ele andaria). Pisada leve em movimento
        // não acende — e apagar durante a frenagem é correto.
        if (gear == 8 && Boolean.TRUE.equals(peekRaw(DRIVE_AUTO_HOLD))
                && (intOrZero(peekRaw(MMI_ESC_BRAKE_PEDAL)) & 1) == 0) {
            Object spd = peekRaw(PERF_VEHICLE_SPEED);
            if (spd instanceof Number
                    && ((Number) spd).floatValue() < 0.5f) {
                bits |= PANEL_AUTOHOLD;
            }
        }
        return bits;
    }

    /** Dump dos valores crus das props do painel — calibração via logcat. */
    public static String panelRawDump() {
        StringBuilder sb = new StringBuilder(160);
        Object[] raws = {
                peekRaw(BODY_TURN_LEFT_SIGNAL_STATE),
                peekRaw(BODY_TURN_RIGHT_SIGNAL_STATE),
                peekRaw(TURN_LEVER),
                peekRaw(TURN_SIGNAL_STATE),
                peekRaw(HAZARD_LIGHTS_STATE),
                peekRaw(BRAKE_PEDAL_POSITION),
                peekRaw(REVERSE_SIGNAL),
                peekRaw(HIGH_BEAM_LIGHTS_STATE),
                peekRaw(HIGH_BEAM_LIGHTS_SWITCH),
                peekRaw(CURRENT_GEAR),
                peekRaw(GEAR_SELECTION),
                peekRaw(BCM_HAZARD_STS),
                peekRaw(VEHIC_EXT_LIGHT_OUTPUT),
                peekRaw(BREAK_PEDAL_SWICTH_INVALID),
                peekRaw(HEADLIGHTS_STATE),
                peekRaw(HEADLIGHTS_SWITCH),
                peekRaw(PARKING_BRAKE_ON),
                peekRaw(VCU_STS_BRK_SWITCH1),
                peekRaw(MMI_ESC_BRAKE_PEDAL),
                peekRaw(IPKWARN_EPB_LIGHT),
                peekRaw(ESC_EPB_STS),
                peekRaw(AUTO_HOLD_SWITCH_STATUS),
                peekRaw(DRIVE_AUTO_HOLD),
                peekRaw(AUTO_HOLD_OPERATION_REQUEST),
                peekRaw(MCU_HOLD_ON_NETWORK),
                peekRaw(ESC_HBB_STS),
                peekRaw(ESC_CDP_ACTIVE),
                peekRaw(IPKWARN_PARK),
                peekRaw(ESC_MCYLINDER_PRESSURE),
        };
        String[] names = {
                "lampL", "lampR", "lever", "tsig", "haz", "brk", "rev", "hb",
                "hbSw", "gear", "gsel", "bcmHaz", "extLight", "brkSwInv",
                "head", "headSw", "pbrake", "brkSw", "escBrk", "epbLt",
                "epbSts", "aholdSw", "ahold", "aholdReq", "mcuHold",
                "hbbSts", "cdpAct", "ipkPark", "mcylP",
        };
        for (int i = 0; i < names.length; i++) {
            sb.append(names[i]).append('=');
            Object v = raws[i];
            if (v == null) {
                sb.append("null");
            } else if (v instanceof int[]) {
                sb.append(java.util.Arrays.toString((int[]) v));
            } else if (v instanceof float[]) {
                sb.append(java.util.Arrays.toString((float[]) v));
            } else {
                sb.append(v).append('(').append(v.getClass().getSimpleName()).append(')');
            }
            sb.append(' ');
        }
        return sb.toString();
    }

    /** Valores crus para diagnóstico no jsonl. */
    public static String speedRawFields() {
        Object disp = raw(PERF_VEHICLE_SPEED_DISPLAY);
        Object spd = raw(PERF_VEHICLE_SPEED);
        StringBuilder sb = new StringBuilder(64);
        if (disp != null) {
            sb.append(",\"spd_disp\":").append(disp);
        }
        if (spd != null) {
            sb.append(",\"spd\":").append(spd);
        }
        return sb.toString();
    }

    public static String gearString() {
        int g = getInt(CURRENT_GEAR, -1);
        if (g < 0) {
            g = getInt(GEAR_SELECTION, 0);
        }
        return gearLetter(g);
    }

    /** Decodifica o enum AOSP de marcha para letra do telltale. */
    public static String gearLetter(int g) {
        switch (g) {
            case 1: return "N";
            case 2: return "R";
            case 4: return "P";
            case 8: return "D";
            default:
                return g >= 16 ? "D" + (g >> 4) : "—";
        }
    }
}
