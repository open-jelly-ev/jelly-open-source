package dev.jelly.netprobe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Sonda de conectividade: loga em /sdcard/Download/netprobe/*.jsonl o estado
 * das redes da central (default, wifi, ethernet/tbox0, DNS por rede, ICMP).
 * Somente observacao — nenhuma acao corretiva.
 */
public final class ProbeService extends Service {
    private static final String TAG = "Jelly NetProbe";
    private static final String CHANNEL_ID = "probe";
    private static final int NOTIF_ID = 77;
    private static final long TICK_MS = 5000;
    private static final long DNS_TIMEOUT_MS = 2500;
    private static final long ICMP_TIMEOUT_MS = 3000;
    private static final long TCP_TIMEOUT_MS = 3000;
    private static final long HTTP_TIMEOUT_MS = 3500;
    private static final long LOG_CAP_BYTES = 50L * 1024 * 1024;
    private static final String DNS_HOST = "www.google.com";
    private static final String ICMP_TARGET = "8.8.8.8";
    private static final String TCP_HOST = "1.1.1.1";
    private static final int TCP_PORT = 443;
    private static final String HTTP204_URL =
            "http://connectivitycheck.gstatic.com/generate_204";
    // APN-whitelist discovery: candidate hosts probed over tbox0. The TBox
    // gateway resolves DNS but blocks generic TCP egress; captive-check and
    // carrier-whitelisted hosts (if any) are the exceptions we hunt for.
    private static final String[] SCAN_HOSTS = {
        "connectivitycheck.gstatic.com",
        "clients3.google.com",
        "www.google.com",
        "www.gstatic.com",
        "www.googleapis.com",
        "android.googleapis.com",
        "firestore.googleapis.com",
        "fcm.googleapis.com",
        "mtalk.google.com",
        "storage.googleapis.com",
        "access-app-global.geely.com",
        "m-lcmsam-us.geely.com",
        "api.ecloudus.com",
        "captcha4.geely.com",
    };
    private static final long SCAN_PERIOD_MS = 10 * 60 * 1000;

    private ConnectivityManager cm;
    private WifiManager wm;
    private HandlerThread thread;
    private Handler handler;
    private ExecutorService exec;
    private BufferedWriter out;
    private String curDay = "";
    private long t0;
    private volatile boolean running;
    private long nextScanAt = 0;
    private volatile boolean scanning = false;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try {
                sample();
            } catch (Throwable t) {
                Log.e(TAG, "sample failed", t);
            }
            if (running) {
                handler.postDelayed(this, TICK_MS);
            }
        }
    };

    private final ConnectivityManager.NetworkCallback defaultCb =
            new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) {
            logCb("def_avail", n, -1);
        }
        @Override public void onLost(Network n) {
            logCb("def_lost", n, -1);
        }
        @Override public void onLosing(Network n, int ms) {
            logCb("def_losing", n, ms);
        }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
            logCb("def_caps", n, -1);
        }
    };

    private final ConnectivityManager.NetworkCallback wifiCb =
            new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) {
            logCb("wifi_avail", n, -1);
        }
        @Override public void onLost(Network n) {
            logCb("wifi_lost", n, -1);
        }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
            logCb("wifi_caps", n, -1);
        }
    };

    private final ConnectivityManager.NetworkCallback ethCb =
            new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) {
            logCb("eth_avail", n, -1);
        }
        @Override public void onLost(Network n) {
            logCb("eth_lost", n, -1);
        }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
            logCb("eth_caps", n, -1);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        t0 = SystemClock.elapsedRealtime();
        // 5 workers: probes WAN (tcp/http/gw) rodam em paralelo e um binder
        // call travado nao pode enfileirar os demais — justamente o cenario
        // que a sonda mede.
        exec = Executors.newFixedThreadPool(5);

        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Jelly NetProbe", NotificationManager.IMPORTANCE_LOW);
        ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE))
                .createNotificationChannel(ch);
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Jelly NetProbe")
                .setContentText("registrando estado da rede")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .build();
        startForeground(NOTIF_ID, n);

        thread = new HandlerThread("netprobe");
        thread.start();
        handler = new Handler(thread.getLooper());
        running = true;

        try {
            cm.registerDefaultNetworkCallback(defaultCb);
            cm.registerNetworkCallback(
                    new NetworkRequest.Builder()
                            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                    wifiCb);
            cm.registerNetworkCallback(
                    new NetworkRequest.Builder()
                            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build(),
                    ethCb);
        } catch (Throwable t) {
            Log.e(TAG, "register callbacks failed", t);
        }
        writeLine("{\"ev\":\"start\"}");
        handler.post(tick);
        Log.i(TAG, "ProbeService up");
    }

    @Override
    public int onStartCommand(Intent i, int flags, int id) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        try {
            cm.unregisterNetworkCallback(defaultCb);
            cm.unregisterNetworkCallback(wifiCb);
            cm.unregisterNetworkCallback(ethCb);
        } catch (Throwable ignored) { }
        if (handler != null) {
            handler.removeCallbacks(tick);
        }
        if (exec != null) {
            exec.shutdownNow();
        }
        closeWriter();
        if (thread != null) {
            thread.quitSafely();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    // ---- amostra periodica ----

    private void sample() {
        Network def = cm.getActiveNetwork();
        Network wifi = null, eth = null;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c == null) {
                continue;
            }
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                wifi = n;
            } else if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                eth = n;
            }
        }

        StringBuilder sb = new StringBuilder(384);
        sb.append("{\"ev\":\"tick\",\"t\":").append(SystemClock.elapsedRealtime() - t0)
          .append(",\"wall\":").append(System.currentTimeMillis());
        sb.append(",\"def\":").append(js(def == null ? "none" : typeOf(def)));
        if (def != null) {
            NetworkCapabilities dc = cm.getNetworkCapabilities(def);
            sb.append(",\"def_val\":").append(val(dc));
        }
        sb.append(",\"wifi_en\":").append(wm.isWifiEnabled() ? 1 : 0);
        if (wifi != null) {
            NetworkCapabilities c = cm.getNetworkCapabilities(wifi);
            sb.append(",\"wifi_conn\":1,\"wifi_val\":").append(val(c));
            String ssid = ssid();
            if (ssid != null) {
                sb.append(",\"ssid\":").append(js(ssid));
            }
        } else {
            sb.append(",\"wifi_conn\":0");
        }
        if (eth != null) {
            NetworkCapabilities c = cm.getNetworkCapabilities(eth);
            sb.append(",\"eth_up\":1,\"eth_val\":").append(val(c));
            String ip = ipv4Of(eth);
            if (ip != null) {
                sb.append(",\"eth_ip\":").append(js(ip));
            }
        } else {
            sb.append(",\"eth_up\":0");
        }

        // DNS bindado por rede (default e tbox0) — revela "DNS morre mas IP vive"
        long[] r = dnsOn(def);
        if (r != null) {
            sb.append(",\"dns_def_ms\":").append(r[0]);
            if (r[0] < 0) {
                sb.append(",\"dns_def_err\":").append(js(errStr(r)));
            }
        }
        if (eth != null) {
            long[] r2 = dnsOn(eth);
            sb.append(",\"dns_tbox_ms\":").append(r2[0]);
            if (r2[0] < 0) {
                sb.append(",\"dns_tbox_err\":").append(js(errStr(r2)));
            }
        }

        // Probes WAN: so quando o default nao e wifi (medir o 4G, nao o hotspot).
        // TCP443 + generate_204 bindados por Network provam WAN real; ICMP fica
        // como referencia (operadora pode filtrar ICMP sem bloquear TCP).
        boolean defIsWifi = def != null && cm.getNetworkCapabilities(def) != null
                && cm.getNetworkCapabilities(def).hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        if (!defIsWifi) {
            Future<Long> tcpDef = tcpOn(def);
            Future<Long> tcpEth = tcpOn(eth);
            Future<Long> hDef = http204On(def);
            Future<Long> hEth = http204On(eth);
            String gw = gatewayOf(eth);
            Future<Long> gwPing = gw == null ? null : icmpAsync(gw);
            long icmp8 = icmp(ICMP_TARGET);
            sb.append(",\"icmp8_ms\":").append(icmp8);
            if (gw != null) {
                sb.append(",\"gw\":").append(js(gw))
                  .append(",\"gw_ms\":").append(await(gwPing, ICMP_TIMEOUT_MS));
            }
            sb.append(",\"tcp_def_ms\":").append(await(tcpDef, TCP_TIMEOUT_MS))
              .append(",\"tcp_tbox_ms\":").append(await(tcpEth, TCP_TIMEOUT_MS))
              .append(",\"http_def\":").append(await(hDef, HTTP_TIMEOUT_MS))
              .append(",\"http_tbox\":").append(await(hEth, HTTP_TIMEOUT_MS));
        }

        // Whitelist sweep over tbox0 — cheap enough to run whether or not
        // wifi is the default, and results upload once any WAN is up.
        if (eth != null && !scanning
                && SystemClock.elapsedRealtime() >= nextScanAt) {
            nextScanAt = SystemClock.elapsedRealtime() + SCAN_PERIOD_MS;
            runScan(eth);
        }
        sb.append('}');
        writeLine(sb.toString());
    }

    private void logCb(String kind, Network n, int extra) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"ev\":\"cb\",\"kind\":").append(js(kind))
          .append(",\"t\":").append(SystemClock.elapsedRealtime() - t0)
          .append(",\"wall\":").append(System.currentTimeMillis())
          .append(",\"net\":").append(n != null ? n.toString() : "null")
          .append(",\"type\":").append(js(n == null ? "none" : typeOf(n)));
        if (n != null) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null) {
                sb.append(",\"val\":").append(val(c));
            }
        }
        if (extra >= 0) {
            sb.append(",\"ms\":").append(extra);
        }
        sb.append('}');
        writeLine(sb.toString());
    }

    // ---- probes ----

    /** DNS via resolver daquela Network; retorna {ms, errcode?}. */
    private long[] dnsOn(final Network net) {
        if (net == null) {
            return null;
        }
        Future<long[]> f = exec.submit(new Callable<long[]>() {
            @Override public long[] call() {
                long st = System.nanoTime();
                try {
                    InetAddress[] a = net.getAllByName(DNS_HOST);
                    return new long[]{
                            (System.nanoTime() - st) / 1000000L,
                            a != null && a.length > 0 ? 1 : 0};
                } catch (Throwable t) {
                    return new long[]{-1, errCode(t)};
                }
            }
        });
        try {
            return f.get(DNS_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            f.cancel(true);
            return new long[]{-(DNS_TIMEOUT_MS), 0};
        }
    }

    /** TCP connect bindado na Network — prova de WAN real (sem DNS). */
    private Future<Long> tcpOn(final Network net) {
        if (net == null) {
            return null;
        }
        return exec.submit(new Callable<Long>() {
            @Override public Long call() {
                long st = System.nanoTime();
                Socket s = new Socket();
                try {
                    net.bindSocket(s);
                    s.connect(new InetSocketAddress(TCP_HOST, TCP_PORT),
                            (int) TCP_TIMEOUT_MS);
                    return (System.nanoTime() - st) / 1000000L;
                } catch (Throwable t) {
                    return -1L;
                } finally {
                    try {
                        s.close();
                    } catch (Throwable ignored) { }
                }
            }
        });
    }

    /** Mesmo generate_204 que o Android usa para marcar NET_CAPABILITY_VALIDATED. */
    private Future<Long> http204On(final Network net) {
        if (net == null) {
            return null;
        }
        return exec.submit(new Callable<Long>() {
            @Override public Long call() {
                long st = System.nanoTime();
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) net.openConnection(new URL(HTTP204_URL));
                    c.setConnectTimeout((int) HTTP_TIMEOUT_MS);
                    c.setReadTimeout((int) HTTP_TIMEOUT_MS);
                    c.setInstanceFollowRedirects(false);
                    c.connect();
                    int rc = c.getResponseCode();
                    long ms = (System.nanoTime() - st) / 1000000L;
                    return rc == 204 ? ms : (long) -rc; // -code: portal/redirect/etc
                } catch (Throwable t) {
                    return -1L;
                } finally {
                    if (c != null) {
                        c.disconnect();
                    }
                }
            }
        });
    }

    /** -9 = rede inexistente; -timeout = estourou. */
    private static long await(Future<Long> f, long timeoutMs) {
        if (f == null) {
            return -9;
        }
        try {
            Long r = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            return r != null ? r : -1;
        } catch (Throwable t) {
            f.cancel(true);
            return -timeoutMs;
        }
    }

    private String gatewayOf(Network n) {
        if (n == null) {
            return null;
        }
        LinkProperties lp = cm.getLinkProperties(n);
        if (lp == null) {
            return null;
        }
        for (android.net.RouteInfo r : lp.getRoutes()) {
            if (r.isDefaultRoute() && r.getGateway() != null) {
                return r.getGateway().getHostAddress();
            }
        }
        return null;
    }

    private Future<Long> icmpAsync(final String target) {
        return exec.submit(new Callable<Long>() {
            @Override public Long call() {
                return icmpSync(target);
            }
        });
    }

    private long icmp(final String target) {
        try {
            Long r = icmpAsync(target).get(ICMP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return r != null ? r : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** -1 sem resposta; -2 = EPERM (sendmsg negado, uid sem permissao na rede). */
    private long icmpSync(final String target) {
        try {
            long st = System.nanoTime();
            Process p = new ProcessBuilder("ping", "-c1", "-W2", target)
                    .redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()));
            String line, last = null;
            boolean eperm = false;
            while ((line = r.readLine()) != null) {
                last = line;
                if (line.contains("permitted")) {
                    eperm = true;
                }
            }
            int rc = p.waitFor();
            if (rc == 0 && last != null) {
                int i = last.indexOf("time=");
                if (i >= 0) {
                    int j = last.indexOf(' ', i);
                    return Long.parseLong(
                            last.substring(i + 5, j < 0 ? last.length() : j)
                                    .replace("ms", "").trim().split("\\.")[0]);
                }
                return (System.nanoTime() - st) / 1000000L;
            }
            return eperm ? -2 : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    // ---- APN whitelist scan ----

    /**
     * Sweep SCAN_HOSTS (+ the RTDB host) over the tbox0 network. Each host is
     * probed for DNS, TCP:443, HTTPS and HTTP reachability; the aggregate
     * result is logged and uploaded to RTDB when the default network has WAN.
     */
    private void runScan(final Network eth) {
        scanning = true;
        final List<Future<String>> fs = new ArrayList<>();
        for (final String host : scanHosts()) {
            fs.add(exec.submit(new Callable<String>() {
                @Override public String call() {
                    return scanHost(eth, host);
                }
            }));
        }
        exec.submit(new Callable<Void>() {
            @Override public Void call() {
                StringBuilder rows = new StringBuilder();
                for (Future<String> f : fs) {
                    try {
                        String r = f.get(20, TimeUnit.SECONDS);
                        if (r != null) {
                            if (rows.length() > 0) {
                                rows.append(',');
                            }
                            rows.append(r);
                        }
                    } catch (Throwable t) {
                        f.cancel(true);
                    }
                }
                try {
                    String body = "{\"ts\":" + System.currentTimeMillis()
                            + ",\"rows\":[" + rows + "]}";
                    writeLine("{\"ev\":\"scan\",\"wall\":"
                            + System.currentTimeMillis() + ",\"rows\":[" + rows + "]}");
                    uploadScan(body);
                } finally {
                    scanning = false;
                }
                return null;
            }
        });
    }

    private String[] scanHosts() {
        List<String> hosts = new ArrayList<>(Arrays.asList(SCAN_HOSTS));
        try {
            String h = new URL(LocalConfig.RTDB_URL).getHost();
            if (h != null && h.indexOf('.') > 0) {
                hosts.add(h);
            }
        } catch (Throwable ignored) { }
        return hosts.toArray(new String[0]);
    }

    /** Per-host probes over the given network; returns a compact JSON row. */
    private String scanHost(final Network net, final String host) {
        StringBuilder r = new StringBuilder(160);
        r.append("{\"h\":").append(js(host));
        long dns = -1;
        try {
            long st = System.nanoTime();
            InetAddress[] a = net.getAllByName(host);
            dns = (System.nanoTime() - st) / 1000000L;
            if (a == null || a.length == 0) {
                dns = -1;
            }
        } catch (Throwable t) {
            dns = -1;
        }
        r.append(",\"dns\":").append(dns)
         .append(",\"tcp\":").append(tcpConnect(net, host, 443))
         .append(",\"https\":").append(httpCode(net, "https://" + host + "/"))
         .append(",\"http\":").append(httpCode(net, "http://" + host + "/"));
        return r.append('}').toString();
    }

    /** TCP connect to host:port bound on net; ms or -1. */
    private long tcpConnect(Network net, String host, int port) {
        long st = System.nanoTime();
        Socket s = new Socket();
        try {
            net.bindSocket(s);
            s.connect(new InetSocketAddress(host, port), (int) TCP_TIMEOUT_MS);
            return (System.nanoTime() - st) / 1000000L;
        } catch (Throwable t) {
            return -1L;
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) { }
        }
    }

    /** GET url over net; response code (any = reachable) or -1. */
    private long httpCode(Network net, String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) net.openConnection(new URL(url));
            c.setConnectTimeout((int) HTTP_TIMEOUT_MS);
            c.setReadTimeout((int) HTTP_TIMEOUT_MS);
            c.setInstanceFollowRedirects(false);
            c.connect();
            return c.getResponseCode();
        } catch (Throwable t) {
            return -1L;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** PUT the scan result under cars/{carId}/netprobeScan (best effort). */
    private void uploadScan(String body) {
        String carId = carId();
        if (carId == null || LocalConfig.RTDB_URL.contains("your-project")) {
            return;
        }
        HttpURLConnection c = null;
        try {
            URL u = new URL(LocalConfig.RTDB_URL
                    + "/cars/" + carId + "/netprobeScan.json");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("PUT");
            c.setDoOutput(true);
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = body.getBytes("UTF-8");
            OutputStream os = c.getOutputStream();
            os.write(bytes);
            os.close();
            c.getResponseCode();
        } catch (Throwable t) {
            Log.w(TAG, "scan upload failed: " + t);
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** dashcam owns the carId; same sharedUserId lets us read its prefs. */
    private String carId() {
        try {
            Context dc = createPackageContext("dev.jelly.dashcam", 0);
            return dc.getSharedPreferences("sentinel", Context.MODE_PRIVATE)
                    .getString("car_id", null);
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- helpers ----

    private String typeOf(Network n) {
        NetworkCapabilities c = cm.getNetworkCapabilities(n);
        if (c == null) {
            return "other";
        }
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return "wifi";
        }
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            return "eth";
        }
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return "cell";
        }
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return "vpn";
        }
        return "other";
    }

    private int val(NetworkCapabilities c) {
        return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? 1 : 0;
    }

    private String ssid() {
        try {
            WifiInfo i = wm.getConnectionInfo();
            String s = i != null ? i.getSSID() : null;
            if (s == null || "<unknown ssid>".equals(s) || "0x".equals(s)) {
                return null;
            }
            return s.replace("\"", "");
        } catch (Throwable t) {
            return null;
        }
    }

    private String ipv4Of(Network n) {
        LinkProperties lp = cm.getLinkProperties(n);
        if (lp == null) {
            return null;
        }
        for (LinkAddress a : lp.getLinkAddresses()) {
            InetAddress ia = a.getAddress();
            if (ia != null && ia.getHostAddress() != null
                    && ia.getHostAddress().indexOf(':') < 0) {
                return lp.getInterfaceName() + "/" + ia.getHostAddress();
            }
        }
        return null;
    }

    private static int errCode(Throwable t) {
        String m = String.valueOf(t);
        if (m.contains("UnknownHost")) {
            return 1;
        }
        if (m.contains("timeout") || m.contains("Timed out")) {
            return 2;
        }
        return 3;
    }

    private static String errStr(long[] r) {
        return js("e" + r[1]);
    }

    private static String js(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    // ---- log file ----

    private synchronized void writeLine(String line) {
        try {
            String day = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
            if (!day.equals(curDay) || out == null) {
                closeWriter();
                File dir = logDir();
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File f = new File(dir, "netprobe_" + day + ".jsonl");
                out = new BufferedWriter(new FileWriter(f, true), 8192);
                curDay = day;
                trimOld(dir);
            }
            out.write(line);
            out.write('\n');
            out.flush();
        } catch (Throwable t) {
            Log.e(TAG, "write failed", t);
        }
    }

    /**
     * Onde o jsonl vai. /sdcard/Download público primeiro (sdcardfs precisa
     * deixar o uid escrever); cai para o dir privado do app (per-app — não
     * exige sdcard_rw) e por fim para filesDir. Cacheado por processo.
     */
    private File logDir;
    private File logDir() {
        if (logDir != null) {
            return logDir;
        }
        File pub = new File(
                Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), "netprobe");
        if (writable(pub)) {
            logDir = pub;
            return logDir;
        }
        File ext = getExternalFilesDir(null);
        if (ext != null) {
            File dir = new File(ext, "netprobe");
            if (writable(dir)) {
                logDir = dir;
                return logDir;
            }
        }
        logDir = new File(getFilesDir(), "netprobe");
        //noinspection ResultOfMethodCallIgnored
        logDir.mkdirs();
        return logDir;
    }

    private boolean writable(File dir) {
        File probe = new File(dir, ".wprobe");
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return false;
            }
            boolean ok = probe.createNewFile() || probe.exists();
            if (ok) {
                probe.delete();
            }
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    private synchronized void closeWriter() {
        if (out != null) {
            try {
                out.close();
            } catch (Throwable ignored) { }
            out = null;
        }
    }

    private void trimOld(File dir) {
        File[] fs = dir.listFiles();
        if (fs == null) {
            return;
        }
        long total = 0;
        for (File f : fs) {
            total += f.length();
        }
        java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
            @Override public int compare(File a, File b) {
                return Long.compare(a.lastModified(), b.lastModified());
            }
        });
        for (File f : fs) {
            if (total <= LOG_CAP_BYTES) {
                break;
            }
            total -= f.length();
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
