package dev.jelly.dashcam.sentinel;

import android.content.Context;
import android.util.Log;
import android.view.Surface;

import dev.jelly.dashcam.GlPipeline;

import org.webrtc.CapturerObserver;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

/**
 * VideoCapturer que alimenta o WebRTC com o mosaico EVS: registra a
 * SurfaceTexture do SurfaceTextureHelper como mais um output do GlPipeline
 * (render OES -> SurfaceTexture do WebRTC, zero-copy em GPU, overlay de
 * telemetria sai queimado de graça). Cada frame vira VideoFrame no
 * CapturerObserver.
 */
public final class RtcCapturer implements VideoCapturer {
    private static final String TAG = "RtcCapturer";

    private final GlPipeline pipeline;
    private SurfaceTextureHelper helper;
    private CapturerObserver observer;
    private Surface surface;
    private volatile boolean capturing;

    private final VideoSink frameSink = new VideoSink() {
        @Override
        public void onFrame(VideoFrame frame) {
            CapturerObserver o = observer;
            if (o != null && capturing) {
                // Sem retain() e SEM release() — o VideoSink não é dono
                // do frame; quem entrega (SurfaceTextureHelper) faz o
                // release depois do onFrame. Release aqui derrubava o
                // processo: refcount < 1 na thread EvsRtc.
                o.onFrameCaptured(frame);
            }
        }
    };

    public RtcCapturer(GlPipeline pipeline) {
        this.pipeline = pipeline;
    }

    @Override
    public void initialize(SurfaceTextureHelper helper, Context appContext, CapturerObserver observer) {
        this.helper = helper;
        this.observer = observer;
        helper.setTextureSize(GlPipeline.OUT_WIDTH, GlPipeline.OUT_HEIGHT);
        helper.startListening(frameSink);
    }

    @Override
    public void startCapture(int width, int height, int framerate) {
        if (helper == null) {
            return;
        }
        surface = new Surface(helper.getSurfaceTexture());
        capturing = true;
        pipeline.addOutput(surface);
        observer.onCapturerStarted(true);
        Log.i(TAG, "capture started, surface anexada ao pipeline");
    }

    @Override
    public void stopCapture() {
        capturing = false;
        Surface s = surface;
        surface = null;
        if (s != null) {
            pipeline.removeOutput(s);
            s.release();
        }
        CapturerObserver o = observer;
        if (o != null) {
            o.onCapturerStopped();
        }
        Log.i(TAG, "capture stopped");
    }

    @Override
    public void changeCaptureFormat(int width, int height, int framerate) {
        // mosaico tem formato fixo; bitrate/fps ajustam no RtpSender
    }

    @Override
    public void dispose() {
        try {
            stopCapture();
        } catch (Throwable t) {
            Log.w(TAG, "dispose stopCapture: " + t.getMessage());
        }
        if (helper != null) {
            helper.stopListening();
            helper = null;
        }
        observer = null;
    }

    @Override
    public boolean isScreencast() {
        return false;
    }
}
