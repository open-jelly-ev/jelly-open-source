package dev.jelly.store;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ApkInstaller {

    private static final String TAG = "JellyStore";

    /** PackageManager.INSTALL_REQUEST_DOWNGRADE — @hide no SDK 28. */
    private static final int INSTALL_REQUEST_DOWNGRADE = 0x80;

    public interface Callback {
        void onResult(boolean ok, String detail);
    }

    /**
     * Instala `apk`. Caminho preferido: sessão do PackageInstaller silenciosa
     * (INSTALL_PACKAGES é signature-perm — vem com platform signature + uid 1000).
     * O sha256 é recomputado sobre os bytes escritos na sessão — o arquivo mora
     * em /sdcard (outros apps podem alterá-lo), então o hash do download não
     * garante o que vai ser instalado.
     *
     * Downgrade (versionCode menor que o instalado): tenta setar
     * installFlags|REQUEST_DOWNGRADE por reflexão e seguir pela sessão; se a
     * reflexão não rolar (hidden API) ou a sessão falhar, cai no
     * `pm install -r -d` via exec — pm herda uid 1000, que tem INSTALL_PACKAGES.
     */
    public static void install(Context ctx, File apk, String pkg,
                               String expectedSha256, boolean downgrade, Callback cb) {
        if (isZipBundle(apk)) {
            installBundle(ctx, apk, pkg, expectedSha256, downgrade, cb);
            return;
        }
        boolean session = !downgrade || trySetDowngradeCapable();
        if (session) {
            try {
                installSession(ctx, apk, pkg, expectedSha256, downgrade);
                cb.onResult(true, "instalação enviada");
                return;
            } catch (SecurityException e) {
                Log.w(TAG, "sem INSTALL_PACKAGES, caindo no diálogo do sistema", e);
                if (downgrade) {
                    pmInstall(apk, cb);
                } else {
                    fallbackDialog(ctx, apk, cb);
                }
                return;
            } catch (IOException | RuntimeException | NoSuchAlgorithmException e) {
                Log.e(TAG, "falha na sessão de instalação", e);
                if (downgrade) {
                    pmInstall(apk, cb);
                } else {
                    cb.onResult(false, e.getMessage());
                }
                return;
            }
        }
        pmInstall(apk, cb);
    }

    /** Sonda se installFlags é acessível por reflexão sem abrir a sessão ainda. */
    private static boolean trySetDowngradeCapable() {
        try {
            Field f = PackageInstaller.SessionParams.class.getDeclaredField("installFlags");
            f.setAccessible(true);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void installSession(Context ctx, File apk, String pkg,
                                       String expectedSha256, boolean downgrade)
            throws IOException, NoSuchAlgorithmException {
        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.Session session = null;
        try {
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(pkg);
            if (downgrade) {
                try {
                    Field f = params.getClass().getDeclaredField("installFlags");
                    f.setAccessible(true);
                    f.setInt(params, f.getInt(params) | INSTALL_REQUEST_DOWNGRADE);
                } catch (Throwable t) {
                    throw new IOException("installFlags inacessível", t);
                }
            }
            int sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);

            MessageDigest md = MessageDigest.getInstance("SHA-256");
            OutputStream out = session.openWrite("base.apk", 0, apk.length());
            InputStream in = new FileInputStream(apk);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
            }
            session.fsync(out);
            in.close();
            out.close();

            String sha = hex(md.digest());
            if (expectedSha256 != null && !expectedSha256.isEmpty()
                    && !sha.equalsIgnoreCase(expectedSha256)) {
                session.abandon();
                session = null;
                throw new IOException("sha256 divergiu ao instalar: " + sha);
            }

            Intent status = new Intent(ctx, InstallStatusReceiver.class);
            status.putExtra("pkg", pkg);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            session.commit(PendingIntent.getBroadcast(ctx, sessionId, status, flags)
                    .getIntentSender());
            session.close();
            session = null;
            Log.i(TAG, "sessão " + sessionId + " commitada p/ " + pkg
                    + (downgrade ? " (downgrade)" : ""));
        } finally {
            if (session != null) session.abandon();
        }
    }

    /**
     * Arquivo é um bundle (zip .apkm/.apks com base.apk + split_*.apk)?
     * Um APK comum TAMBÉM é zip (PK) — magic sozinho classifica todo apk
     * como bundle e a instalação morre em "bundle sem base.apk". O que
     * distingue: bundle tem entrada base.apk e NÃO tem AndroidManifest.xml
     * na raiz (que todo apk real tem).
     */
    private static boolean isZipBundle(File apk) {
        try {
            byte[] magic = new byte[4];
            try (InputStream in = new FileInputStream(apk)) {
                if (in.read(magic) != 4
                        || magic[0] != 'P' || magic[1] != 'K'
                        || magic[2] != 3 || magic[3] != 4) {
                    return false;
                }
            }
            boolean hasBase = false;
            try (ZipFile zip = new ZipFile(apk)) {
                if (zip.getEntry("AndroidManifest.xml") != null) {
                    return false; // apk de verdade, não bundle
                }
                for (Enumeration<? extends ZipEntry> e = zip.entries();
                        e.hasMoreElements();) {
                    String n = e.nextElement().getName();
                    if (n.substring(n.lastIndexOf('/') + 1).equals("base.apk")) {
                        hasBase = true;
                        break;
                    }
                }
            }
            return hasBase;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Bundle .apkm: um zip com base.apk + split_config.<nome>.apk (convenção
     * bundletool — o nome do split é o nome do arquivo sem o prefixo split_).
     * Cada entrada vira um write na sessão; fallback: pm install-create +
     * install-write por split + install-commit.
     */
    private static void installBundle(Context ctx, File bundle, String pkg,
                                      String expectedSha256, boolean downgrade,
                                      Callback cb) {
        try {
            if (expectedSha256 != null && !expectedSha256.isEmpty()) {
                String sha = sha256File(bundle);
                if (!sha.equalsIgnoreCase(expectedSha256)) {
                    cb.onResult(false, "sha256 divergiu ao instalar: " + sha);
                    return;
                }
            }
            List<String[]> parts = bundleParts(bundle);
            if (parts.isEmpty()) {
                cb.onResult(false, "bundle sem .apk");
                return;
            }
            boolean session = !downgrade || trySetDowngradeCapable();
            if (session) {
                try {
                    installBundleSession(ctx, bundle, parts, pkg, downgrade);
                    cb.onResult(true, "instalação enviada");
                    return;
                } catch (IOException | RuntimeException | NoSuchAlgorithmException e) {
                    Log.w(TAG, "sessão de bundle falhou, caindo no pm", e);
                }
            }
            pmInstallBundle(bundle, parts, cb);
        } catch (IOException | NoSuchAlgorithmException e) {
            cb.onResult(false, e.getMessage());
        }
    }

    /** Pares [entryName, splitName] — base.apk primeiro. */
    private static List<String[]> bundleParts(File bundle) throws IOException {
        List<String[]> parts = new ArrayList<>();
        try (ZipFile zip = new ZipFile(bundle)) {
            String base = null;
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements();) {
                String n = e.nextElement().getName();
                if (n.endsWith("/")) continue;
                String f = n.substring(n.lastIndexOf('/') + 1);
                if (f.equals("base.apk")) { base = n; continue; }
                if (f.startsWith("split_") && f.endsWith(".apk"))
                    parts.add(new String[]{n, f.substring(6, f.length() - 4)});
                else if (f.endsWith(".apk"))
                    parts.add(new String[]{n, f.substring(0, f.length() - 4)});
            }
            if (base == null) throw new IOException("bundle sem base.apk");
            parts.add(0, new String[]{base, "base.apk"});
        }
        return parts;
    }

    private static void installBundleSession(Context ctx, File bundle,
                                             List<String[]> parts, String pkg,
                                             boolean downgrade)
            throws IOException, NoSuchAlgorithmException {
        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.Session session = null;
        try {
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(pkg);
            if (downgrade) {
                try {
                    Field f = params.getClass().getDeclaredField("installFlags");
                    f.setAccessible(true);
                    f.setInt(params, f.getInt(params) | INSTALL_REQUEST_DOWNGRADE);
                } catch (Throwable t) {
                    throw new IOException("installFlags inacessível", t);
                }
            }
            int sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            try (ZipFile zip = new ZipFile(bundle)) {
                byte[] buf = new byte[65536];
                for (String[] p : parts) {
                    ZipEntry entry = zip.getEntry(p[0]);
                    OutputStream out = session.openWrite(p[1], 0, entry.getSize());
                    InputStream in = zip.getInputStream(entry);
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    session.fsync(out);
                    in.close();
                    out.close();
                }
            }
            Intent status = new Intent(ctx, InstallStatusReceiver.class);
            status.putExtra("pkg", pkg);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            session.commit(PendingIntent.getBroadcast(ctx, sessionId, status, flags)
                    .getIntentSender());
            session.close();
            session = null;
            Log.i(TAG, "sessão " + sessionId + " commitada p/ " + pkg
                    + " (" + parts.size() + " splits)");
        } finally {
            if (session != null) session.abandon();
        }
    }

    /** Extrai os splits pra um dir ao lado e usa pm install-create/write/commit. */
    private static void pmInstallBundle(File bundle, List<String[]> parts, Callback cb) {
        String out = pmInstallOnce(new String[]{
                "/system/bin/pm", "install-create", "-r", "-d"}, null);
        int sessionId = -1;
        if (out != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\\[(\\d+)\\]").matcher(out);
            if (m.find()) sessionId = Integer.parseInt(m.group(1));
        }
        if (sessionId < 0) {
            cb.onResult(false, "pm install-create: "
                    + (out == null ? "sem saída" : out.trim()));
            return;
        }
        File dir = new File(bundle.getParentFile(), ".splits-" + sessionId);
        String err = null;
        try {
            if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("mkdir " + dir);
            try (ZipFile zip = new ZipFile(bundle)) {
                byte[] buf = new byte[65536];
                for (String[] p : parts) {
                    ZipEntry entry = zip.getEntry(p[0]);
                    File f = new File(dir, p[1] + ".apk");
                    try (InputStream in = zip.getInputStream(entry);
                         OutputStream fos = new java.io.FileOutputStream(f)) {
                        int n;
                        while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                    }
                    out = pmInstallOnce(new String[]{"/system/bin/pm", "install-write",
                            "-S", String.valueOf(f.length()),
                            String.valueOf(sessionId), p[1], f.getAbsolutePath()}, null);
                    if (out == null || !out.contains("Success")) {
                        err = "pm install-write " + p[1] + ": "
                                + (out == null ? "sem saída" : out.trim());
                        return;
                    }
                }
            }
            out = pmInstallOnce(new String[]{"/system/bin/pm", "install-commit",
                    String.valueOf(sessionId)}, null);
            if (out != null && out.contains("Success")) {
                cb.onResult(true, "instalado via pm (bundle)");
            } else {
                err = "pm install-commit: " + (out == null ? "sem saída" : out.trim());
            }
        } catch (IOException e) {
            err = e.getMessage();
        } finally {
            pmInstallOnce(new String[]{"/system/bin/pm", "install-abandon",
                    String.valueOf(sessionId)}, null);
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) f.delete();
            dir.delete();
            if (err != null) cb.onResult(false, err);
        }
    }

    private static String sha256File(File f) throws IOException, NoSuchAlgorithmException {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        int n;
        try (InputStream in = new FileInputStream(f)) {
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    private static void pmInstall(File apk, Callback cb) {
        String out = pmInstallOnce(new String[]{
                "/system/bin/pm", "install", "-r", "-d", apk.getAbsolutePath()}, null);
        if (out != null && out.contains("Success")) {
            cb.onResult(true, "instalado via pm (downgrade)");
            return;
        }
        Log.w(TAG, "pm por path falhou (" + out + "), tentando stdin");
        out = pmInstallOnce(new String[]{
                "/system/bin/pm", "install", "-r", "-d",
                "-S", String.valueOf(apk.length()), "-"}, apk);
        if (out != null && out.contains("Success")) {
            cb.onResult(true, "instalado via pm (downgrade)");
        } else {
            cb.onResult(false, "pm: " + (out == null ? "sem saída" : out.trim()));
        }
    }

    /** stdinFile != null → faz pipe do arquivo no stdin do processo. */
    private static String pmInstallOnce(String[] args, File stdinFile) {
        try {
            Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
            if (stdinFile != null) {
                final OutputStream stdin = p.getOutputStream();
                final File f = stdinFile;
                new Thread(() -> {
                    try (InputStream in = new FileInputStream(f)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) stdin.write(buf, 0, n);
                        stdin.close();
                    } catch (IOException e) {
                        try { stdin.close(); } catch (IOException ignored) { }
                    }
                }).start();
            } else {
                p.getOutputStream().close();
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            InputStream stdout = p.getInputStream();
            while ((n = stdout.read(buf)) > 0) bos.write(buf, 0, n);
            p.waitFor();
            return bos.toString("UTF-8");
        } catch (IOException | InterruptedException e) {
            return null;
        }
    }

    private static void fallbackDialog(Context ctx, File apk, Callback cb) {
        try {
            Uri uri = ApkProvider.uriFor(apk);
            Intent i = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            cb.onResult(true, "diálogo de instalação aberto");
        } catch (RuntimeException e) {
            cb.onResult(false, e.getMessage());
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }
}
