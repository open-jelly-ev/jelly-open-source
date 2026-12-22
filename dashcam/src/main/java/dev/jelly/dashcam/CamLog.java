package dev.jelly.dashcam;

import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;

/**
 * Trilha durável de saúde da câmera (camhealth.jsonl ao lado dos clips).
 * O logcat morre no reboot — e reboot é o workaround do freeze — então
 * attach/reattach/recover e transições de busy vão para arquivo.
 * Formato por linha: {"wall":ms,"up":ms,"ev":"kind",...kv}.
 */
public final class CamLog {
    private static final String TAG = "CamLog";
    private static final long MAX_BYTES = 2L * 1024 * 1024;

    private CamLog() {}

    /** kvJson: pares "k":v já formatados, sem chaves externas (pode ser ""). */
    public static synchronized void event(String kind, String kvJson) {
        File f = new File(ClipStore.baseDir(), "camhealth.jsonl");
        if (f.length() > MAX_BYTES) {
            File old = new File(ClipStore.baseDir(), "camhealth.jsonl.1");
            //noinspection ResultOfMethodCallIgnored
            old.delete();
            //noinspection ResultOfMethodCallIgnored
            f.renameTo(old);
        }
        BufferedWriter w = null;
        try {
            w = new BufferedWriter(new FileWriter(f, true));
            w.write("{\"wall\":" + System.currentTimeMillis()
                    + ",\"up\":" + SystemClock.elapsedRealtime()
                    + ",\"ev\":\"" + kind + "\""
                    + (kvJson != null && kvJson.length() > 0 ? "," + kvJson : "")
                    + "}");
            w.newLine();
        } catch (IOException e) {
            Log.w(TAG, "camhealth: " + e.getMessage());
        } finally {
            if (w != null) {
                try {
                    w.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
