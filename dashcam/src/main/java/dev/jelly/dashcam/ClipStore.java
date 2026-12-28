package dev.jelly.dashcam;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Gerencia os clips em /sdcard/Download/jellydashcam (mesmo diretório base usado
 * pelo DualDashcam). Rotação por cap de bytes: apaga o clip mais antigo (e seu
 * sidecar .jsonl) quando o total excede o limite.
 *
 * Trava: um clip travado tem um marker sidecar {base}.lock (arquivo vazio).
 * Travados NUNCA são apagados por nenhum caminho — rotação, limpeza de
 * fragmento ou qualquer futura UI/comando de delete deve checar isLocked()
 * antes. Eles continuam contando no cap: a rotação apaga os destravados mais
 * antigos primeiro; se só restarem travados, nada é apagado.
 */
public final class ClipStore {
    private static final String TAG = "ClipStore";
    private static final String DIR_NAME = "jellydashcam";

    private ClipStore() {
    }

    private static File base;

    /**
     * Diretório base dos clips. Cascata: 1) /sdcard/Download público (quando
     * o sdcardfs deixa o uid do app escrever), 2) getExternalFilesDir()
     * (per-app — não exige sdcard_rw), 3) filesDir interno. Resolvido uma vez
     * com probe-write; o público só é escolhido se realmente aceitar escrita.
     */
    public static synchronized File baseDir() {
        if (base == null) {
            base = pick();
            Log.i(TAG, "baseDir=" + base);
        }
        return base;
    }

    private static File pick() {
        File pub = new File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                DIR_NAME);
        if (writable(pub)) {
            return pub;
        }
        Context ctx = appCtx();
        if (ctx != null) {
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) {
                File dir = new File(ext, DIR_NAME);
                if (writable(dir)) {
                    return dir;
                }
            }
            File dir = new File(ctx.getFilesDir(), DIR_NAME);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            return dir;
        }
        return pub;
    }

    private static boolean writable(File dir) {
        File probe = new File(dir, ".wprobe");
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return false;
            }
            if (!probe.createNewFile()) {
                probe.delete();
                return true;
            }
            probe.delete();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static Context appCtx() {
        try {
            return (Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    public static File newClip() {
        File dir = baseDir();
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String name = "jellycam_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + ".mp4";
        File f = new File(dir, name);
        for (int i = 1; f.exists() && i < 100; i++) {
            f = new File(dir, name.replace(".mp4", "_" + i + ".mp4"));
        }
        return f;
    }

    /** Sidecar de telemetria com o mesmo basename do clip. */
    public static File telemetryFor(File clip) {
        return new File(clip.getParentFile(),
                clip.getName().replaceFirst("\\.mp4$", "") + ".jsonl");
    }

    // ------------------------------------------------------------ trava

    /** Marker de trava com o mesmo basename do clip ({base}.lock). */
    public static File lockFor(File clip) {
        return new File(clip.getParentFile(),
                clip.getName().replaceFirst("\\.mp4$", "") + ".lock");
    }

    public static boolean isLocked(File clip) {
        return lockFor(clip).exists();
    }

    public static boolean setLocked(File clip, boolean locked) {
        File mark = lockFor(clip);
        if (locked) {
            if (mark.exists()) {
                return true;
            }
            try {
                return mark.createNewFile();
            } catch (IOException e) {
                Log.w(TAG, "lock " + clip.getName() + ": " + e.getMessage());
                return false;
            }
        }
        //noinspection ResultOfMethodCallIgnored
        return !mark.exists() || mark.delete();
    }

    /** Trava/destrava pelo basename sem ".mp4" (chave RTDB). */
    public static boolean setLocked(String base, boolean locked) {
        File clip = new File(baseDir(), base + ".mp4");
        if (!clip.exists()) {
            return false;
        }
        return setLocked(clip, locked);
    }

    /**
     * Trava todo clip cujo intervalo [início (do nome), lastModified] toca a
     * janela [startMs, endMs]. No clip em gravação o mtime ≈ agora, então uma
     * janela recente pega o clip atual e o anterior se ele acabou de fechar.
     */
    public static List<File> lockWindow(long startMs, long endMs) {
        List<File> locked = new ArrayList<File>();
        File[] files = clips();
        if (files == null) {
            return locked;
        }
        for (File f : files) {
            if (parseStartTs(f) <= endMs && f.lastModified() >= startMs
                    && setLocked(f, true)) {
                locked.add(f);
            }
        }
        return locked;
    }

    /** Atalho: trava a janela [agora - min, agora]. */
    public static List<File> lockLastMinutes(int min) {
        long now = System.currentTimeMillis();
        return lockWindow(now - min * 60_000L, now);
    }

    /** Clips ordenados do mais novo ao mais antigo — histórico da UI. */
    public static List<File> clipsSortedDesc() {
        List<File> out = new ArrayList<File>();
        File[] files = clips();
        if (files != null) {
            out.addAll(Arrays.asList(files));
        }
        out.sort(new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        return out;
    }

    /** Bytes somados dos clips travados — seguem contando no cap. */
    public static long lockedBytes() {
        File[] files = clips();
        long total = 0;
        if (files != null) {
            for (File f : files) {
                if (isLocked(f)) {
                    total += f.length();
                }
            }
        }
        return total;
    }

    /** Início do clip parseado do nome jellycam_yyyyMMdd_HHmmss. */
    private static long parseStartTs(File f) {
        try {
            Date d = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .parse(f.getName().substring(9));
            return d != null ? d.getTime() : f.lastModified();
        } catch (ParseException | IndexOutOfBoundsException e) {
            return f.lastModified();
        }
    }

    public static long totalBytes() {
        File[] files = clips();
        long total = 0;
        if (files != null) {
            for (File f : files) {
                total += f.length();
            }
        }
        return total;
    }

    /**
     * Apaga clips mais antigos (e sidecars) até o total ficar <= capBytes.
     * O clip em gravação não é passado aqui — chamamos enforceCap só depois
     * que ele fecha. Clips travados contam no total mas são pulados; se só
     * restarem travados acima do cap, nada é apagado.
     */
    public static void enforceCap(long capBytes) {
        File[] files = clips();
        if (files == null) {
            return;
        }
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(a.lastModified(), b.lastModified());
            }
        });
        long total = 0;
        for (File f : files) {
            total += f.length();
        }
        for (File f : files) {
            if (total <= capBytes) {
                break;
            }
            if (isLocked(f)) {
                continue;
            }
            long size = f.length();
            if (f.delete()) {
                File side = telemetryFor(f);
                if (side.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    side.delete();
                }
                total -= size;
                Log.i(TAG, "rotacionado: " + f.getName() + " (" + size + "B)");
            }
        }
        // Limpa sidecars orfãos (.jsonl e .lock cujo .mp4 sumiu)
        File[] extras = baseDir().listFiles();
        if (extras != null) {
            for (File f : extras) {
                String name = f.getName();
                String stem = null;
                if (name.endsWith(".jsonl")) {
                    stem = name.replaceFirst("\\.jsonl$", "");
                } else if (name.endsWith(".lock")) {
                    stem = name.replaceFirst("\\.lock$", "");
                }
                if (stem != null && !new File(f.getParentFile(), stem + ".mp4").exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
    }

    private static File[] clips() {
        File[] files = baseDir().listFiles();
        if (files == null) {
            return null;
        }
        return Arrays.stream(files)
                .filter(f -> f.getName().endsWith(".mp4"))
                .toArray(File[]::new);
    }
}
