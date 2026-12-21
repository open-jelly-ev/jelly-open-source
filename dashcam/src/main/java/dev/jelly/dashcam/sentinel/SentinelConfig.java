package dev.jelly.dashcam.sentinel;

/**
 * Config do sentinela: endereços Firebase e tuning de captura/stream.
 *
 * Sem Firebase Auth no MVP: o projeto é Spark e a API de provisionamento do
 * Identity Platform exige billing. A segurança é por bearer secret — o carId
 * (128 bits aleatórios) é o único segredo, gerado no pareamento e guardado
 * em SharedPreferences. As rules do RTDB bloqueiam listagem de `cars/` e só
 * liberam R/W dentro de `cars/{carId}`.
 */
public final class SentinelConfig {
    private SentinelConfig() {
    }

    public static final String RTDB_URL = dev.jelly.dashcam.LocalConfig.RTDB_URL;

    /** Intervalo do heartbeat escrito em cars/{carId}/status. */
    public static final long HEARTBEAT_MS = 30_000;

    /** Tempo sem frame até considerar o feed EVS morto (mesmo critério do watchdog). */
    public static final long FEED_STALE_MS = 6_000;

    public static final int JPEG_QUALITY = 72;
    public static final int FRAME_TIMEOUT_MS = 4_000;

    /** Cap de bitrate/fps aplicado no RtpSender por tipo de rede. */
    public static final int BITRATE_WIFI = 2_500_000;
    public static final int BITRATE_CELL = 900_000;
    public static final int STREAM_MAX_FPS = 15;

    /** SSE: reconexão com backoff até este teto. */
    public static final long SSE_RETRY_MIN_MS = 2_000;
    public static final long SSE_RETRY_MAX_MS = 60_000;

    /** Porta do ClipHttpServer (galeria, só alcançável em LAN/WiFi). */
    public static final int CLIP_HTTP_PORT = 8765;
}
