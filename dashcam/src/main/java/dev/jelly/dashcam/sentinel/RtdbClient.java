package dev.jelly.dashcam.sentinel;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Cliente mínimo do Firebase Realtime Database via REST puro
 * (HttpURLConnection + org.json) — sem SDK, sem Play Services.
 *
 * Leituras/escritas são REST comuns; o listen() abre um stream SSE
 * (Accept: text/event-stream) que o RTDB mantém vivo e entrega eventos
 * "put"/"patch" em tempo real — é o canal de comando do sentinela.
 */
public final class RtdbClient {
    private static final String TAG = "Rtdb";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    /** Socket half-open (WiFi/NAT dropa sem RST) não gera EOF — sem timeout
     *  o SSE de comandos trava para sempre em silêncio. O RTDB manda
     *  keep-alive/tráfego o tempo todo; 90s parado = conexão morta,
     *  o readLine lança SocketTimeoutException e o caller reconecta. */
    private static final int SSE_READ_TIMEOUT_MS = 90_000;

    private final String baseUrl;

    public interface SseListener {
        /** path relativo dentro do nó ouvido; data = payload JSON cru (ou "null"). */
        void onEvent(String event, String path, String data);

        void onError(Exception e);
    }

    public RtdbClient(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    /** path lógico ("cars/x/status") -> URL REST (".../cars/x/status.json"). */
    private String url(String path) {
        return baseUrl + "/" + path + ".json";
    }

    public String get(String path) throws IOException {
        HttpURLConnection c = open(url(path), "GET");
        try {
            return readAll(requireOk(c));
        } finally {
            c.disconnect();
        }
    }

    /** PUT — substitui o conteúdo do nó. */
    public void put(String path, String json) throws IOException {
        write("PUT", path, json);
    }

    /** PATCH — atualiza campos sem apagar o resto do nó. */
    public void patch(String path, String json) throws IOException {
        // RTDB honra POST + X-HTTP-Method-Override=PATCH via query param
        // (setRequestMethod("PATCH") falha em algumas VMs).
        HttpURLConnection c = open(url(path) + "?x-http-method-override=PATCH", "POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try {
            OutputStream os = c.getOutputStream();
            os.write(json.getBytes(StandardCharsets.UTF_8));
            os.close();
            requireOk(c);
        } finally {
            c.disconnect();
        }
    }

    /** POST — push em lista (RTDB gera chave única). Retorna o corpo. */
    public String post(String path, String json) throws IOException {
        HttpURLConnection c = open(url(path), "POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try {
            OutputStream os = c.getOutputStream();
            os.write(json.getBytes(StandardCharsets.UTF_8));
            os.close();
            return readAll(requireOk(c));
        } finally {
            c.disconnect();
        }
    }

    /** DELETE — remove o nó. */
    public void delete(String path) throws IOException {
        HttpURLConnection c = open(url(path), "DELETE");
        try {
            requireOk(c).close();
        } finally {
            c.disconnect();
        }
    }

    private void write(String method, String pathAndQuery, String json) throws IOException {
        HttpURLConnection c = open(url(pathAndQuery), method);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try {
            OutputStream os = c.getOutputStream();
            os.write(json.getBytes(StandardCharsets.UTF_8));
            os.close();
            requireOk(c);
        } finally {
            c.disconnect();
        }
    }

    private HttpURLConnection open(String u, String method) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        return c;
    }

    private InputStream requireOk(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        if (code >= 200 && code < 300) {
            return c.getInputStream();
        }
        String body = "";
        InputStream es = c.getErrorStream();
        if (es != null) {
            body = readAll(es);
        }
        throw new IOException("HTTP " + code + " " + c.getURL() + " :: " + body);
    }

    private static String readAll(InputStream in) throws IOException {
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
            return sb.toString();
        } finally {
            in.close();
        }
    }

    /** Handle de um listen() — close() desbloqueia o readLine no socket. */
    public static final class Sse {
        private volatile HttpURLConnection conn;

        public void close() {
            HttpURLConnection c = conn;
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /**
     * Abre um stream SSE no path e entrega eventos até ctl.close() ou erro.
     * Chamada BLOQUEANTE — rode numa thread dedicada. Reconnect é feito
     * fora (SentinelAgent decide o backoff). interrupt() NÃO desbloqueia
     * socket read; ctl.close() sim.
     */
    public void listen(String path, SseListener listener, Sse ctl) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url(path)).openConnection();
        ctl.conn = c;
        c.setRequestMethod("GET");
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(SSE_READ_TIMEOUT_MS);
        c.setRequestProperty("Accept", "text/event-stream");
        c.setRequestProperty("Cache-Control", "no-cache");
        try {
            InputStream in = requireOk(c);
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String event = null;
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (line.isEmpty()) {
                    if (event != null && data.length() > 0
                            && dispatch(listener, event, data.toString())) {
                        return; // evento fatal (cancel/auth_revoked)
                    }
                    event = null;
                    data.setLength(0);
                    continue;
                }
                if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).trim());
                }
            }
        } finally {
            ctl.conn = null;
            c.disconnect();
        }
    }

    /** @return true se o evento é fatal e o listen deve encerrar. */
    private boolean dispatch(SseListener listener, String event, String data) {
        try {
            if ("keep-alive".equals(event)) {
                return false;
            }
            if ("cancel".equals(event) || "auth_revoked".equals(event)) {
                listener.onError(new IOException("SSE " + event + ": " + data));
                return true;
            }
            // Payload RTDB: {"path":"/sub", "data": {...}}
            org.json.JSONObject payload = new org.json.JSONObject(data);
            String p = payload.optString("path", "/");
            Object raw = payload.opt("data");
            String d = raw == null ? "null" : raw.toString();
            listener.onEvent(event, p, d);
        } catch (Exception e) {
            Log.w(TAG, "SSE parse fail: " + e.getMessage());
        }
        return false;
    }
}
