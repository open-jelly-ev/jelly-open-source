package dev.jelly.store;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class ApkDownloader {

    public interface Progress {
        void onProgress(long bytes, long total);
    }

    public static void download(String url, File out, String expectedSha256, Progress cb)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(30_000);
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        out.getParentFile().mkdirs();
        File tmp = new File(out.getPath() + ".part");
        try {
            if (c.getResponseCode() != 200)
                throw new IOException("HTTP " + c.getResponseCode());
            long total = c.getContentLength();
            try (InputStream in = c.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16384];
                long done = 0;
                int lastPct = -1;
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    md.update(buf, 0, n);
                    done += n;
                    int pct = total > 0 ? (int) (done * 100 / total) : 0;
                    if (cb != null && pct != lastPct) {
                        lastPct = pct;
                        cb.onProgress(done, total);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            tmp.delete();
            throw e;
        } finally {
            c.disconnect();
        }

        String sha = hex(md.digest());
        if (expectedSha256 != null && !expectedSha256.isEmpty()
                && !sha.equalsIgnoreCase(expectedSha256)) {
            tmp.delete();
            throw new IOException("sha256 não confere: " + sha);
        }
        if (!tmp.renameTo(out)) {
            tmp.delete();
            throw new IOException("falha ao renomear " + tmp.getName());
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }
}
