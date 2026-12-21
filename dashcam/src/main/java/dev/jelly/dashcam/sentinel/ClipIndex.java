package dev.jelly.dashcam.sentinel;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FilenameFilter;
import java.security.MessageDigest;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import dev.jelly.dashcam.ClipStore;

/**
 * Índice local dos clips gravados: sha256, GPS do sidecar .jsonl, duração e
 * thumbnail 320px — publicados no RTDB (clips/{base}, thumbs/{base}) para a
 * galeria do celular funcionar inclusive via 4G.
 *
 * A chave RTDB é o basename sem ".mp4" (pontos são proibidos em chaves);
 * o nome completo do arquivo via no campo "file".
 *
 * O índice é cacheado em .index/clips-index.json — o sha256 (~200MB por clip)
 * só é recomputado quando o arquivo muda de tamanho.
 */
public final class ClipIndex {
    private static final String TAG = "ClipIndex";
    private static final int THUMB_WIDTH = 320;
    private static final int THUMB_QUALITY = 70;
    private static final long THUMB_AT_US = 1_000_000;
    /**
     * Clip com mtime mais recente que isso ainda está sendo gravado —
     * indexar agora publicaria hash/duração de arquivo parcial que jamais
     * seria corrigido (o sync remoto pula chaves já presentes).
     */
    private static final long STABLE_MS = 10_000;

    private final File clipsDir;
    private final File indexDir;
    private int skippedFresh;

    /** Metadados de um clip prontos para publicar em cars/{carId}/clips/{base}. */
    public static final class Entry {
        public String base;   // jellycam_yyyyMMdd_HHmmss — chave RTDB
        public String file;   // base + ".mp4" — nome real no disco/URL
        public long ts;
        public long size;
        public String sha256;
        public Double lat;
        public Double lon;
        public long durMs;
        public boolean locked;

        public String toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("file", file);
                o.put("ts", ts);
                o.put("size", size);
                o.put("sha256", sha256);
                if (lat != null) {
                    o.put("lat", lat);
                    o.put("lon", lon);
                }
                o.put("durMs", durMs);
                o.put("locked", locked);
            } catch (Exception e) {
                Log.w(TAG, "toJson: " + e.getMessage());
            }
            return o.toString();
        }
    }

    public ClipIndex(File clipsDir) {
        this.clipsDir = clipsDir;
        this.indexDir = new File(clipsDir, ".index");
    }

    /** Clips pulados por estarem frescos/demais no último sync — pede re-sync. */
    public synchronized int skippedFresh() {
        return skippedFresh;
    }

    /**
     * Varre o diretório, indexa clips novos e devolve a lista atual.
     * BLOQUEANTE e pesada (hash de centenas de MB) — rodar fora da main.
     */
    public synchronized List<Entry> sync() {
        List<Entry> out = new ArrayList<Entry>();
        File[] mp4s = clipsDir.listFiles(new FilenameFilter() {
            @Override
            public boolean accept(File d, String name) {
                return name.endsWith(".mp4");
            }
        });
        if (mp4s == null) {
            return out;
        }
        //noinspection ResultOfMethodCallIgnored
        indexDir.mkdirs();
        JSONObject cache = loadCache();
        JSONObject next = new JSONObject();
        long now = System.currentTimeMillis();
        skippedFresh = 0;
        for (File f : mp4s) {
            try {
                if (f.length() == 0) {
                    continue;
                }
                if (now - f.lastModified() < STABLE_MS) {
                    skippedFresh++; // ainda gravando — volta no re-sync
                    continue;
                }
                String base = f.getName().replaceFirst("\\.mp4$", "");
                Entry e = null;
                JSONObject c = cache.optJSONObject(base);
                if (c != null && c.optLong("size") == f.length()) {
                    e = fromCache(base, c);
                }
                if (e == null) {
                    e = index(f, base);
                }
                if (e != null) {
                    // Marker .lock é checado sempre — não entra no cache
                    // (muda sem o arquivo mudar de tamanho)
                    e.locked = ClipStore.isLocked(f);
                    out.add(e);
                    next.put(base, toCache(e));
                }
            } catch (Exception e) {
                Log.w(TAG, "index " + f.getName() + ": " + e.getMessage());
            }
        }
        saveCache(next);
        pruneThumbs(next);
        return out;
    }

    /** Thumbnail cacheado do clip (null se não gerado). */
    public File thumbFile(String base) {
        File t = new File(indexDir, "thumb_" + base + ".jpg");
        return t.exists() ? t : null;
    }

    private Entry index(File f, String base) {
        Entry e = new Entry();
        e.base = base;
        e.file = f.getName();
        e.size = f.length();
        e.ts = parseTs(base, f.lastModified());
        e.sha256 = sha256(f);
        if (e.sha256 == null) {
            return null; // arquivo sumiu no meio da leitura
        }
        double[] gps = firstFix(ClipStore.telemetryFor(f));
        if (gps != null) {
            e.lat = gps[0];
            e.lon = gps[1];
        }
        extractVideoMeta(f, e);
        Log.i(TAG, "indexado " + e.file + " (" + (e.size >> 20) + "MB, "
                + e.durMs + "ms" + (e.lat != null ? ", gps" : "") + ")");
        return e;
    }

    private void extractVideoMeta(File f, Entry e) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            String dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (dur != null) {
                e.durMs = Long.parseLong(dur);
            }
            File thumb = new File(indexDir, "thumb_" + e.base + ".jpg");
            if (!thumb.exists()) {
                Bitmap frame = mmr.getFrameAtTime(THUMB_AT_US);
                if (frame != null) {
                    writeThumb(frame, thumb);
                }
            }
        } catch (Exception ex) {
            Log.w(TAG, "meta " + e.file + ": " + ex.getMessage());
        } finally {
            try {
                mmr.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void writeThumb(Bitmap frame, File out) {
        try {
            int w = THUMB_WIDTH;
            int h = Math.max(1, frame.getHeight() * w / frame.getWidth());
            Bitmap scaled = Bitmap.createScaledBitmap(frame, w, h, true);
            FileOutputStream fos = new FileOutputStream(out);
            scaled.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, fos);
            fos.close();
            if (scaled != frame) {
                scaled.recycle();
            }
            frame.recycle();
        } catch (Exception ex) {
            Log.w(TAG, "thumb: " + ex.getMessage());
        }
    }

    private void pruneThumbs(JSONObject live) {
        File[] thumbs = indexDir.listFiles(new FilenameFilter() {
            @Override
            public boolean accept(File d, String name) {
                return name.startsWith("thumb_") && name.endsWith(".jpg");
            }
        });
        if (thumbs == null) {
            return;
        }
        for (File t : thumbs) {
            String base = t.getName().substring(6, t.getName().length() - 4);
            if (!live.has(base)) {
                //noinspection ResultOfMethodCallIgnored
                t.delete();
            }
        }
    }

    // ------------------------------------------------------------ metadata

    private static long parseTs(String base, long fallback) {
        try {
            Date d = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .parse(base.substring(9)); // "jellycam_"
            return d != null ? d.getTime() : fallback;
        } catch (ParseException | IndexOutOfBoundsException e) {
            return fallback;
        }
    }

    /** Primeiro fix de GPS do sidecar .jsonl (linhas {"lat":…,"lon":…}). */
    private static double[] firstFix(File jsonl) {
        if (!jsonl.exists()) {
            return null;
        }
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader(jsonl));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.contains("\"lat\"")) {
                    JSONObject o = new JSONObject(line);
                    return new double[]{o.getDouble("lat"), o.getDouble("lon")};
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "gps " + jsonl.getName() + ": " + e.getMessage());
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private static String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[1024 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            } finally {
                in.close();
            }
            byte[] dig = md.digest();
            StringBuilder sb = new StringBuilder(64);
            for (byte b : dig) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            Log.w(TAG, "sha256 " + f.getName() + ": " + e.getMessage());
            return null;
        }
    }

    // --------------------------------------------------------------- cache

    private JSONObject loadCache() {
        File cf = new File(indexDir, "clips-index.json");
        if (!cf.exists()) {
            return new JSONObject();
        }
        try {
            BufferedReader r = new BufferedReader(new FileReader(cf));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line);
            }
            r.close();
            return new JSONObject(sb.toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void saveCache(JSONObject cache) {
        try {
            FileOutputStream fos = new FileOutputStream(new File(indexDir, "clips-index.json"));
            fos.write(cache.toString().getBytes("UTF-8"));
            fos.close();
        } catch (Exception e) {
            Log.w(TAG, "cache save: " + e.getMessage());
        }
    }

    private static Entry fromCache(String base, JSONObject c) {
        try {
            Entry e = new Entry();
            e.base = base;
            e.file = c.getString("file");
            e.ts = c.getLong("ts");
            e.size = c.getLong("size");
            e.sha256 = c.getString("sha256");
            if (c.has("lat")) {
                e.lat = c.getDouble("lat");
                e.lon = c.getDouble("lon");
            }
            e.durMs = c.optLong("durMs");
            return e;
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject toCache(Entry e) {
        JSONObject c = new JSONObject();
        try {
            c.put("file", e.file);
            c.put("ts", e.ts);
            c.put("size", e.size);
            c.put("sha256", e.sha256);
            if (e.lat != null) {
                c.put("lat", e.lat);
                c.put("lon", e.lon);
            }
            c.put("durMs", e.durMs);
        } catch (Exception ignored) {
        }
        return c;
    }
}
