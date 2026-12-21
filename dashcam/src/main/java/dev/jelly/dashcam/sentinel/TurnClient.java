package dev.jelly.dashcam.sentinel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Gera credencial TURN de vida curta na API do Cloudflare Realtime:
 *   POST rtc.live.cloudflare.com/v1/turn/keys/{keyId}/credentials/generate
 *   Authorization: Bearer <token>   {"ttl": 86400}
 * → {"iceServers": {urls, username, credential}}
 *
 * A credencial expira no TTL pedido — quem chama (SentinelAgent) regrera
 * antes do vencimento. A key pair mora em cars/{carId}/config/turn.
 */
public final class TurnClient {
    private static final String ENDPOINT =
            "https://rtc.live.cloudflare.com/v1/turn/keys/%s/credentials/generate-ice-servers";
    private static final int TTL_SECONDS = 86_400;
    private static final int TIMEOUT_MS = 10_000;

    /** JSON cru do array iceServers: [{urls,username?,credential?}]. */
    public final String iceServersJson;

    /** Epoch ms em que a credencial expira. */
    public final long expiresAtMs;

    private TurnClient(String iceServersJson, long expiresAtMs) {
        this.iceServersJson = iceServersJson;
        this.expiresAtMs = expiresAtMs;
    }

    public static TurnClient generate(String keyId, String token) throws IOException {
        HttpURLConnection c = (HttpURLConnection)
                new URL(String.format(ENDPOINT, keyId)).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Content-Type", "application/json");
        try {
            OutputStream os = c.getOutputStream();
            os.write(("{\"ttl\":" + TTL_SECONDS + "}")
                    .getBytes(StandardCharsets.UTF_8));
            os.close();
            int code = c.getResponseCode();
            String body = readAll(code >= 200 && code < 300
                    ? c.getInputStream() : c.getErrorStream());
            if (code < 200 || code >= 300) {
                throw new IOException("TURN HTTP " + code + ": " + body);
            }
            // {"iceServers": [...]} — já é o array que config/ice espera
            org.json.JSONObject resp = new org.json.JSONObject(body);
            org.json.JSONArray ice = resp.getJSONArray("iceServers");
            return new TurnClient(ice.toString(),
                    System.currentTimeMillis() + TTL_SECONDS * 1000L);
        } catch (org.json.JSONException e) {
            throw new IOException("resposta TURN inválida", e);
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        try {
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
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
}
