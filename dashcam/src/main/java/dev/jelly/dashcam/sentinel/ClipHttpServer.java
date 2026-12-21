package dev.jelly.dashcam.sentinel;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Mini-servidor HTTP LAN para a galeria do celular baixar os clips.
 *
 * Só atende sob /c/{carId}/ — o carId funciona como bearer secret também aqui
 * (quem tem o id já lê tudo no RTDB). Rotas:
 *   GET /c/{carId}/ping          → 200 "ok" (o app usa p/ saber se a LAN alcança)
 *   GET /c/{carId}/meta          → {carId, clips, bytes}
 *   GET /c/{carId}/clip/{file}   → MP4 com suporte a Range (bytes=a-b)
 *
 * Na prática só é alcançável quando carro e celular estão no mesmo WiFi —
 * pelo 4G (CGNAT) não há rota, o que é exatamente o gate que a galeria quer.
 * Uma requisição por conexão (Connection: close).
 */
public final class ClipHttpServer {
    private static final String TAG = "ClipHttp";
    private static final Pattern CLIP_NAME = Pattern.compile("[A-Za-z0-9_]+\\.mp4");
    private static final int HEADER_TIMEOUT_MS = 30_000;
    private static final int MAX_REQ_BYTES = 8192;

    private final int port;
    private final String carId;
    private final File dir;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private volatile boolean running;
    private ServerSocket ss;
    private Thread acceptThread;

    public ClipHttpServer(int port, String carId, File dir) {
        this.port = port;
        this.carId = carId;
        this.dir = dir;
    }

    public int port() {
        return port;
    }

    public void start() throws IOException {
        ss = new ServerSocket(port);
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "ClipHttp");
        acceptThread.start();
        Log.i(TAG, "servidor de clips em :" + port);
    }

    public void stop() {
        running = false;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        if (acceptThread != null) {
            acceptThread.interrupt();
        }
        pool.shutdownNow();
    }

    /** Primeiro IPv4 não-loopback — publicado em status.localIp para o app. */
    public static String localIpv4() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (SocketException e) {
            Log.w(TAG, "localIpv4: " + e.getMessage());
        }
        return null;
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = ss.accept();
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        handle(s);
                    }
                });
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "accept: " + e.getMessage());
                }
                return;
            }
        }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(HEADER_TIMEOUT_MS);
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            String reqLine = in.readLine();
            if (reqLine == null || reqLine.length() > MAX_REQ_BYTES) {
                s.close();
                return;
            }
            // headers — só Range interessa; descarta o resto até a linha vazia
            String range = null;
            String h;
            while ((h = in.readLine()) != null && !h.isEmpty()) {
                if (h.regionMatches(true, 0, "Range:", 0, 6)) {
                    range = h.substring(6).trim();
                }
            }
            String[] parts = reqLine.split(" ");
            if (parts.length < 2 || !"GET".equals(parts[0])) {
                respond(s, 405, "text/plain", "method not allowed".getBytes(StandardCharsets.UTF_8), -1, -1);
                return;
            }
            String prefix = "/c/" + carId + "/";
            String path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) {
                path = path.substring(0, q);
            }
            if (!path.startsWith(prefix)) {
                respond(s, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), -1, -1);
                return;
            }
            String route = path.substring(prefix.length());
            if ("ping".equals(route)) {
                respond(s, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8), -1, -1);
            } else if ("meta".equals(route)) {
                File[] mp4s = dir.listFiles();
                int clips = 0;
                long bytes = 0;
                if (mp4s != null) {
                    for (File f : mp4s) {
                        if (f.getName().endsWith(".mp4")) {
                            clips++;
                            bytes += f.length();
                        }
                    }
                }
                String body = "{\"carId\":\"" + carId + "\",\"clips\":" + clips
                        + ",\"bytes\":" + bytes + "}";
                respond(s, 200, "application/json", body.getBytes(StandardCharsets.UTF_8), -1, -1);
            } else if (route.startsWith("clip/")) {
                serveClip(s, route.substring(5), range);
            } else {
                respond(s, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), -1, -1);
            }
        } catch (Exception e) {
            Log.w(TAG, "handle: " + e.getMessage());
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void serveClip(Socket s, String name, String range) throws IOException {
        if (!CLIP_NAME.matcher(name).matches()) {
            respond(s, 400, "text/plain", "bad name".getBytes(StandardCharsets.UTF_8), -1, -1);
            return;
        }
        File f = new File(dir, name);
        if (!f.exists() || !f.isFile()) {
            respond(s, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), -1, -1);
            return;
        }
        long size = f.length();
        long start = 0;
        long end = size - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            String[] ab = range.substring(6).split("-", 2);
            try {
                if (!ab[0].isEmpty()) {
                    start = Long.parseLong(ab[0]);
                    if (ab.length > 1 && !ab[1].isEmpty()) {
                        end = Math.min(Long.parseLong(ab[1]), size - 1);
                    }
                } else if (ab.length > 1 && !ab[1].isEmpty()) {
                    long tail = Long.parseLong(ab[1]);
                    start = Math.max(0, size - tail);
                }
                partial = start > 0 || end < size - 1;
            } catch (NumberFormatException e) {
                respond(s, 416, "text/plain", "bad range".getBytes(StandardCharsets.UTF_8), -1, -1);
                return;
            }
            if (start > end || start >= size) {
                respond(s, 416, "text/plain", "bad range".getBytes(StandardCharsets.UTF_8), -1, -1);
                return;
            }
        }
        long len = end - start + 1;
        OutputStream out = s.getOutputStream();
        StringBuilder head = new StringBuilder(160);
        head.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK").append("\r\n")
            .append("Content-Type: video/mp4\r\n")
            .append("Accept-Ranges: bytes\r\n")
            .append("Content-Length: ").append(len).append("\r\n")
            .append("Connection: close\r\n");
        if (partial) {
            head.append("Content-Range: bytes ").append(start).append('-').append(end)
                .append('/').append(size).append("\r\n");
        }
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        BufferedInputStream in = new BufferedInputStream(new FileInputStream(f));
        try {
            long skip = start;
            while (skip > 0) {
                long n = in.skip(skip);
                if (n <= 0) {
                    break;
                }
                skip -= n;
            }
            byte[] buf = new byte[64 * 1024];
            long left = len;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) {
                    break;
                }
                out.write(buf, 0, n);
                left -= n;
            }
            out.flush();
        } finally {
            in.close();
        }
    }

    private static void respond(Socket s, int code, String type, byte[] body,
            long rangeStart, long rangeEnd) throws IOException {
        String reason = code == 200 ? "OK" : code == 404 ? "Not Found"
                : code == 416 ? "Range Not Satisfiable" : "Error";
        OutputStream out = s.getOutputStream();
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }
}
