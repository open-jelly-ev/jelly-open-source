package dev.jelly.dashcam.sentinel;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import dev.jelly.dashcam.GlPipeline;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Captura sob demanda de um frame do mosaico EVS: anexa um ImageReader
 * (RGBA_8888) como mais um output do GlPipeline, pega o primeiro frame,
 * desanexa e comprime em JPEG.
 *
 * ImageReader/RGBA_8888 aceita render GL na sua Surface — é o caminho
 * padrão para ler saída de GPU sem glReadPixels manual.
 */
public final class FrameCapture {
    private static final String TAG = "FrameCapture";

    public interface Callback {
        void onFrame(byte[] jpeg);

        void onError(String reason);
    }

    private final GlPipeline pipeline;
    private HandlerThread thread;
    private Handler handler;

    public FrameCapture(GlPipeline pipeline) {
        this.pipeline = pipeline;
    }

    private void ensureThread() {
        if (thread == null) {
            thread = new HandlerThread("FrameCapture");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
    }

    public void stop() {
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            handler = null;
        }
    }

    /** Captura um frame; callback chamado na thread interna. */
    public void captureJpeg(final Callback cb) {
        ensureThread();
        final Handler h = handler;
        if (h == null) {
            cb.onError("captura parada");
            return;
        }
        final ImageReader reader = ImageReader.newInstance(
                GlPipeline.OUT_WIDTH, GlPipeline.OUT_HEIGHT, PixelFormat.RGBA_8888, 2);
        final boolean[] done = {false};

        final Runnable timeout = new Runnable() {
            @Override
            public void run() {
                finish(reader, null, done, cb, null, "timeout sem frame do feed");
            }
        };
        final ImageReader.OnImageAvailableListener imgListener = new ImageReader.OnImageAvailableListener() {
            @Override
            public void onImageAvailable(ImageReader r) {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img == null) {
                        return;
                    }
                    byte[] jpeg = toJpeg(img);
                    finish(reader, timeout, done, cb, jpeg, null);
                } catch (Throwable t) {
                    try {
                        finish(reader, timeout, done, cb, null, "toJpeg: " + t.getMessage());
                    } catch (Throwable t2) {
                        Log.w(TAG, "finish: " + t2.getMessage());
                    }
                } finally {
                    if (img != null) {
                        img.close();
                    }
                }
            }
        };
        reader.setOnImageAvailableListener(imgListener, h);
        Surface s = reader.getSurface();
        pipeline.addOutput(s);
        h.postDelayed(timeout, SentinelConfig.FRAME_TIMEOUT_MS);
        Log.i(TAG, "frame request anexado");
    }

    private void finish(ImageReader reader, Runnable timeout, boolean[] done,
                        Callback cb, byte[] jpeg, String error) {
        synchronized (done) {
            if (done[0]) {
                return;
            }
            done[0] = true;
        }
        Handler h = handler;
        if (timeout != null && h != null) {
            h.removeCallbacks(timeout);
        }
        pipeline.removeOutput(reader.getSurface());
        reader.setOnImageAvailableListener(null, null);
        reader.close();
        if (jpeg != null) {
            Log.i(TAG, "frame capturado: " + jpeg.length + " B");
            cb.onFrame(jpeg);
        } else {
            Log.w(TAG, "captura falhou: " + error);
            cb.onError(error != null ? error : "desconhecido");
        }
    }

    private static byte[] toJpeg(Image img) {
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int w = img.getWidth();
        int h = img.getHeight();
        int rowStride = plane.getRowStride();
        int pixStride = plane.getPixelStride();
        // Buffer chega como bytes R,G,B,A; Bitmap ARGB_8888 é B,G,R,A na
        // memória little-endian — copyPixelsFromBuffer trocaria R/B.
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        byte[] row = new byte[w * 4];
        int[] pixels = new int[w];
        for (int y = 0; y < h; y++) {
            buf.position(y * rowStride);
            buf.get(row, 0, Math.min(row.length, buf.remaining()));
            for (int x = 0; x < w; x++) {
                int o = x * pixStride;
                int r = row[o] & 0xFF;
                int g = row[o + 1] & 0xFF;
                int b = row[o + 2] & 0xFF;
                int a = row[o + 3] & 0xFF;
                pixels[x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
            bmp.setPixels(pixels, 0, w, 0, y, w, 1);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, SentinelConfig.JPEG_QUALITY, out);
        bmp.recycle();
        return out.toByteArray();
    }
}
