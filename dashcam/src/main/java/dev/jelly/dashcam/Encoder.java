package dev.jelly.dashcam;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Encoder H.264 -> MP4 para um clip. Surface-input: a GlPipeline desenha os
 * frames do mosaico EVS direto na input surface do codec.
 * Espelha o DirectEvsRecorder do DualDashcam (8 Mbps, 25 fps, i=1s) —
 * a saída usa OUT_HEIGHT (1920x960: mosaico + faixa de painel).
 */
public final class Encoder {
    private static final String TAG = "Encoder";

    private static final String MIME = "video/avc";
    private static final int BITRATE = 8_000_000;
    private static final int FPS = 25;
    private static final int IFRAME_S = 1;
    private static final long DRAIN_TIMEOUT_US = 10_000;

    private final File file;
    private final MediaCodec codec;
    private final MediaMuxer muxer;
    private final Surface inputSurface;
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private final Thread drainThread;

    private volatile int trackIndex = -1;
    private volatile boolean muxerStarted;
    private volatile int encodedFrames;
    private volatile boolean drainFailed;
    private volatile boolean formatError;

    private Encoder(File file) throws IOException {
        this.file = file;
        MediaFormat fmt = MediaFormat.createVideoFormat(MIME, GlPipeline.OUT_WIDTH, GlPipeline.OUT_HEIGHT);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, IFRAME_S);
        MediaCodec c = null;
        MediaMuxer m = null;
        Surface s = null;
        try {
            c = MediaCodec.createEncoderByType(MIME);
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            s = c.createInputSurface();
            m = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            c.start();
        } catch (IOException | RuntimeException e) {
            // Libera o que foi criado — senão um retry vaza instância de codec
            if (s != null) try { s.release(); } catch (Throwable ignored) { }
            if (c != null) try { c.release(); } catch (Throwable ignored) { }
            if (m != null) try { m.release(); } catch (Throwable ignored) { }
            // CodecException/MediaCodecFailure são RuntimeException — normaliza
            throw new IOException("codec init: " + e.getMessage(), e);
        }
        codec = c;
        muxer = m;
        inputSurface = s;
        drainThread = new Thread(new Runnable() {
            @Override
            public void run() {
                drainLoop();
            }
        }, "EncoderDrain");
        drainThread.start();
    }

    public static Encoder start(File file) throws IOException {
        return new Encoder(file);
    }

    public Surface getInputSurface() {
        return inputSurface;
    }

    public int encodedFrames() {
        return encodedFrames;
    }

    /** Fecha o clip: sinaliza EOS, drena, para codec+muxer. Nunca lança. */
    public void stop() {
        stopRequested.set(true);
        try {
            codec.signalEndOfInputStream();
        } catch (Throwable t) {
            Log.w(TAG, "signalEndOfInputStream: " + t.getMessage());
        }
        try {
            drainThread.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try { codec.stop(); } catch (Throwable t) { Log.w(TAG, "codec.stop: " + t.getMessage()); }
        try { codec.release(); } catch (Throwable t) { Log.w(TAG, "codec.release: " + t.getMessage()); }
        try { inputSurface.release(); } catch (Throwable t) { Log.w(TAG, "surface.release: " + t.getMessage()); }
        synchronized (this) {
            try { if (muxerStarted) muxer.stop(); } catch (Throwable t) { Log.w(TAG, "muxer.stop: " + t.getMessage()); }
        }
        try { muxer.release(); } catch (Throwable t) { Log.w(TAG, "muxer.release: " + t.getMessage()); }
        Log.i(TAG, "clip fechado: " + file.getName() + " frames=" + encodedFrames
                + (drainFailed ? " (drain falhou)" : ""));
    }

    /**
     * Loop de drain — todo corpo dentro de try/catch: uma exceção aqui (disco
     * cheio, codec resetado) não pode derrubar o processo da dashcam.
     */
    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (true) {
                int idx;
                try {
                    idx = codec.dequeueOutputBuffer(info, DRAIN_TIMEOUT_US);
                } catch (Throwable t) {
                    if (stopRequested.get()) {
                        return; // codec já foi parado pelo stop()
                    }
                    throw t;
                }
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (stopRequested.get()) {
                        continue; // espera EOS
                    }
                    continue;
                }
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized (this) {
                        if (!muxerStarted) {
                            trackIndex = muxer.addTrack(codec.getOutputFormat());
                            muxer.start();
                            muxerStarted = true;
                        } else {
                            formatError = true;
                            Log.e(TAG, "format changed twice");
                            return;
                        }
                    }
                } else if (idx >= 0) {
                    ByteBuffer buf = codec.getOutputBuffer(idx);
                    synchronized (this) {
                        if (buf != null && info.size > 0 && muxerStarted
                                && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            buf.position(info.offset);
                            buf.limit(info.offset + info.size);
                            muxer.writeSampleData(trackIndex, buf, info);
                            encodedFrames++;
                        }
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(idx, false);
                    if (eos) {
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            drainFailed = true;
            Log.e(TAG, "drain loop terminou com erro", t);
        }
    }
}
