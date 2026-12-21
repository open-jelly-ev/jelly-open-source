package dev.jelly.sentinel.car

import android.content.Context
import android.content.SharedPreferences

/// Preferências do Car Companion, compartilhadas entre serviço, bridge e UI.
object CarPrefs {
    private const val FILE = "car_companion"

    const val KEY_CAR_ADDR = "car_addr"
    const val KEY_CAR_NAME = "car_name"
    const val KEY_SERVICE_ENABLED = "service_enabled"
    const val KEY_HOTSPOT_ENABLED = "hotspot_enabled"
    const val KEY_ALWAYS_ASK = "always_ask"
    const val KEY_DEFAULT_MUSIC = "default_music"
    const val KEY_TIMEOUT_S = "dialog_timeout_s"

    const val MUSIC_YTMUSIC = "com.google.android.apps.youtube.music"
    const val MUSIC_SPOTIFY = "com.spotify.music"

    val MUSIC_APPS = mapOf(
        MUSIC_YTMUSIC to "YouTube Music",
        MUSIC_SPOTIFY to "Spotify",
    )

    fun get(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun carAddr(p: SharedPreferences) = p.getString(KEY_CAR_ADDR, "") ?: ""
    fun serviceEnabled(p: SharedPreferences) = p.getBoolean(KEY_SERVICE_ENABLED, true)
    fun hotspotEnabled(p: SharedPreferences) = p.getBoolean(KEY_HOTSPOT_ENABLED, true)
    fun alwaysAsk(p: SharedPreferences) = p.getBoolean(KEY_ALWAYS_ASK, true)
    fun defaultMusic(p: SharedPreferences) = p.getString(KEY_DEFAULT_MUSIC, MUSIC_YTMUSIC) ?: MUSIC_YTMUSIC
    fun timeoutS(p: SharedPreferences) = p.getInt(KEY_TIMEOUT_S, 20)

    fun toMap(ctx: Context): Map<String, Any?> {
        val p = get(ctx)
        return mapOf(
            KEY_CAR_ADDR to carAddr(p),
            KEY_CAR_NAME to (p.getString(KEY_CAR_NAME, "") ?: ""),
            KEY_SERVICE_ENABLED to serviceEnabled(p),
            KEY_HOTSPOT_ENABLED to hotspotEnabled(p),
            KEY_ALWAYS_ASK to alwaysAsk(p),
            KEY_DEFAULT_MUSIC to defaultMusic(p),
            KEY_TIMEOUT_S to timeoutS(p),
        )
    }

    fun write(ctx: Context, map: Map<*, *>) {
        val e = get(ctx).edit()
        for ((k, v) in map) {
            when (v) {
                is Boolean -> e.putBoolean(k as String, v)
                is String -> e.putString(k as String, v)
                is Int -> e.putInt(k as String, v)
                is Long -> e.putInt(k as String, v.toInt())
            }
        }
        e.apply()
    }
}
