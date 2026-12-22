package dev.jelly.cockpit;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Persistência em SharedPreferences: layout dos slots (tipo, conteúdo,
 * peso), presets nomeados e a flag "abrir ao ligar".
 */
public final class ConfigStore {

    /** Um slot do dashboard. */
    public static final class Slot {
        public int type;        // PanelHost.TYPE_*
        public String ref;      // widget id ou packageName
        public float weight;    // fração da largura

        Slot(int type, String ref, float weight) {
            this.type = type;
            this.ref = ref;
            this.weight = weight;
        }
    }

    private static final String PREFS = "cfg";
    private static final String K_LAYOUT = "layout";
    private static final String K_PRESETS = "presets";
    private static final String K_OPEN_ON_BOOT = "open_on_boot";

    private ConfigStore() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Layout salvo; default: painel do carro + música lado a lado. */
    public static List<Slot> load(Context ctx) {
        String raw = prefs(ctx).getString(K_LAYOUT, null);
        if (raw != null) {
            try {
                return fromJson(new JSONArray(raw));
            } catch (JSONException e) {
                // cai no default
            }
        }
        List<Slot> def = new ArrayList<Slot>();
        def.add(new Slot(PanelHost.TYPE_WIDGET, PanelCatalog.WIDGET_CAR, 1f));
        def.add(new Slot(PanelHost.TYPE_WIDGET, PanelCatalog.WIDGET_MUSIC, 1f));
        return def;
    }

    public static void save(Context ctx, List<Slot> slots) {
        prefs(ctx).edit().putString(K_LAYOUT, toJson(slots).toString()).apply();
    }

    public static boolean openOnBoot(Context ctx) {
        return prefs(ctx).getBoolean(K_OPEN_ON_BOOT, false);
    }

    public static void setOpenOnBoot(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(K_OPEN_ON_BOOT, on).apply();
    }

    // ------------------------------------------------------------ presets

    public static List<String> presetNames(Context ctx) {
        List<String> names = new ArrayList<String>();
        try {
            JSONObject o = new JSONObject(prefs(ctx).getString(K_PRESETS, "{}"));
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                names.add(it.next());
            }
        } catch (JSONException e) {
            // sem presets
        }
        java.util.Collections.sort(names);
        return names;
    }

    /** Salva o layout atual sob `name` (sobrescreve se já existir). */
    public static void savePreset(Context ctx, String name, List<Slot> slots) {
        try {
            JSONObject o = new JSONObject(prefs(ctx).getString(K_PRESETS, "{}"));
            o.put(name, toJson(slots));
            prefs(ctx).edit().putString(K_PRESETS, o.toString()).apply();
        } catch (JSONException e) {
            // ignora
        }
    }

    public static List<Slot> loadPreset(Context ctx, String name) {
        try {
            JSONObject o = new JSONObject(prefs(ctx).getString(K_PRESETS, "{}"));
            return fromJson(o.getJSONArray(name));
        } catch (JSONException e) {
            return null;
        }
    }

    // ------------------------------------------------------------ json

    private static JSONArray toJson(List<Slot> slots) {
        JSONArray arr = new JSONArray();
        for (Slot s : slots) {
            try {
                JSONObject o = new JSONObject();
                o.put("t", s.type);
                o.put("r", s.ref == null ? JSONObject.NULL : s.ref);
                o.put("w", (double) s.weight);
                arr.put(o);
            } catch (JSONException e) {
                // pula slot corrompido
            }
        }
        return arr;
    }

    private static List<Slot> fromJson(JSONArray arr) throws JSONException {
        List<Slot> out = new ArrayList<Slot>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            String ref = o.isNull("r") ? null : o.optString("r", null);
            out.add(new Slot(o.optInt("t", PanelHost.TYPE_EMPTY),
                    ref, (float) o.optDouble("w", 1.0)));
        }
        if (out.isEmpty()) {
            out.add(new Slot(PanelHost.TYPE_EMPTY, null, 1f));
        }
        return out;
    }
}
