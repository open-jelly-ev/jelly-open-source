package dev.jelly.dashcam.sentinel;

import android.content.Context;
import android.util.Log;

import dev.jelly.dashcam.GlPipeline;

import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpCapabilities;
import org.webrtc.RtpParameters;
import org.webrtc.RtpSender;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Uma sessão WebRTC do lado do carro: recebe a offer do celular, devolve a
 * answer, alimenta a VideoTrack com o mosaico EVS via RtcCapturer.
 *
 * Uso: new RtcSession(...).start(offerSdp) numa thread; close() para encerrar.
 * Callbacks do WebRTC chegam nas threads internas do libjingle — o que precisa
 * de rede (signaling) é despachado para a worker da sessão.
 */
public final class RtcSession {
    private static final String TAG = "RtcSession";
    /** Teto do ICE DISCONNECTED — depois disso o peer é dado como morto. */
    private static final long ICE_DEAD_MS = 15_000;

    public interface Listener {
        /** Conexão ICE estabelecida — vídeo fluindo. */
        void onConnected();

        /** ICE falhou/desconectou de vez — encerrar a sessão. */
        void onClosed(String reason);
    }

    private final Context ctx;
    private final GlPipeline pipeline;
    private final Signaling signaling;
    private final List<PeerConnection.IceServer> iceServers;
    private final Listener listener;
    private final int maxBitrateBps;
    private final int maxFps;

    private EglBase eglBase;
    private PeerConnectionFactory factory;
    private PeerConnection pc;
    private SurfaceTextureHelper helper;
    private RtcCapturer capturer;
    private VideoSource videoSource;
    private VideoTrack videoTrack;
    private volatile boolean closed;
    private volatile boolean connected;
    /** Guard lock-free do close() — ver comentário no método. */
    private final java.util.concurrent.atomic.AtomicBoolean closeOnce =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** Watchdog de ICE: DISCONNECTED longo = peer morto sem stream_stop. */
    private final ScheduledExecutorService watchdog =
            Executors.newSingleThreadScheduledExecutor();
    private volatile ScheduledFuture<?> iceDeadline;

    public RtcSession(Context ctx, GlPipeline pipeline, Signaling signaling,
                      List<PeerConnection.IceServer> iceServers,
                      int maxBitrateBps, int maxFps, Listener listener) {
        this.ctx = ctx;
        this.pipeline = pipeline;
        this.signaling = signaling;
        this.iceServers = iceServers;
        this.maxBitrateBps = maxBitrateBps;
        this.maxFps = maxFps;
        this.listener = listener;
    }

    public boolean isConnected() {
        return connected;
    }

    /** Cria factory/capturer/PC e responde a offer. Chamar numa worker thread. */
    public synchronized void start(SessionDescription offer) {
        if (closed) {
            // close() já marcou — se o teardown já passou, objetos criados
            // aqui nunca seriam despostos (leak de factory/eglBase).
            return;
        }
        try {
            initFactory();
            createCapturerAndTrack();
            createPeerConnection();
            applyOfferAndAnswer(offer);
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
            close("start: " + t.getMessage());
        }
    }

    private void initFactory() {
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions());
        eglBase = EglBase.create();
        factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(
                        eglBase.getEglBaseContext(), true, false))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(eglBase.getEglBaseContext()))
                .createPeerConnectionFactory();
    }

    private void createCapturerAndTrack() {
        helper = SurfaceTextureHelper.create("EvsRtc", eglBase.getEglBaseContext());
        capturer = new RtcCapturer(pipeline);
        videoSource = factory.createVideoSource(false);
        capturer.initialize(helper, ctx, videoSource.getCapturerObserver());
        capturer.startCapture(GlPipeline.OUT_WIDTH, GlPipeline.OUT_HEIGHT, maxFps);
        videoTrack = factory.createVideoTrack("EVS0", videoSource);
        videoTrack.setEnabled(true);
    }

    private void createPeerConnection() {
        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(iceServers);
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        cfg.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        cfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;
        pc = factory.createPeerConnection(cfg, new PeerConnection.Observer() {
            @Override
            public void onSignalingChange(PeerConnection.SignalingState s) {
            }

            @Override
            public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
                Log.i(TAG, "ice: " + s);
                if (s == PeerConnection.IceConnectionState.CONNECTED
                        || s == PeerConnection.IceConnectionState.COMPLETED) {
                    connected = true;
                    ScheduledFuture<?> d = iceDeadline;
                    iceDeadline = null;
                    if (d != null) {
                        d.cancel(false);
                    }
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            signaling.markConnected();
                        }
                    }).start();
                    listener.onConnected();
                } else if (s == PeerConnection.IceConnectionState.DISCONNECTED) {
                    // Transitório — ICE pode recuperar sozinho. Mas sem teto
                    // uma sessão de peer morto fica zumbi para sempre.
                    connected = false;
                    if (iceDeadline == null && !closed) {
                        iceDeadline = watchdog.schedule(new Runnable() {
                            @Override
                            public void run() {
                                if (!closed && !connected) {
                                    close("ICE desconectado por "
                                            + ICE_DEAD_MS / 1000 + "s");
                                }
                            }
                        }, ICE_DEAD_MS, TimeUnit.MILLISECONDS);
                    }
                } else if (s == PeerConnection.IceConnectionState.FAILED
                        || s == PeerConnection.IceConnectionState.CLOSED) {
                    close("ice " + s);
                }
            }

            @Override
            public void onIceConnectionReceivingChange(boolean b) {
            }

            @Override
            public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
            }

            @Override
            public void onIceCandidate(IceCandidate c) {
                final IceCandidate cand = c;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        signaling.pushIce("car", cand);
                    }
                }).start();
            }

            @Override
            public void onIceCandidatesRemoved(IceCandidate[] cs) {
            }

            @Override
            public void onAddStream(MediaStream s) {
            }

            @Override
            public void onRemoveStream(MediaStream s) {
            }

            @Override
            public void onDataChannel(DataChannel dc) {
            }

            @Override
            public void onRenegotiationNeeded() {
            }

            @Override
            public void onAddTrack(org.webrtc.RtpReceiver r, MediaStream[] streams) {
            }
        });
        if (pc == null) {
            throw new IllegalStateException("createPeerConnection null");
        }
        List<String> streamIds = new ArrayList<String>();
        streamIds.add("evs");
        RtpSender sender = pc.addTrack(videoTrack, streamIds);
        tuneSender(sender);
        preferH264();
    }

    /** Cap de bitrate/fps no sender — crítico no 4G (tbox0). */
    private void tuneSender(RtpSender sender) {
        try {
            RtpParameters params = sender.getParameters();
            if (params.encodings.isEmpty()) {
                params.encodings.add(new RtpParameters.Encoding(null, true, 1.0));
            }
            for (RtpParameters.Encoding enc : params.encodings) {
                enc.maxBitrateBps = maxBitrateBps;
                enc.maxFramerate = maxFps;
            }
            sender.setParameters(params);
            Log.i(TAG, "sender cap: " + maxBitrateBps + " bps, " + maxFps + " fps");
        } catch (Throwable t) {
            Log.w(TAG, "tuneSender: " + t.getMessage());
        }
    }

    /** H.264 primeiro — encoder HW do MTK lida melhor que VP8. */
    private void preferH264() {
        try {
            RtpCapabilities caps = factory.getRtpSenderCapabilities(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO);
            List<RtpCapabilities.CodecCapability> h264 = new ArrayList<RtpCapabilities.CodecCapability>();
            List<RtpCapabilities.CodecCapability> rest = new ArrayList<RtpCapabilities.CodecCapability>();
            for (RtpCapabilities.CodecCapability c : caps.codecs) {
                if ("H264".equalsIgnoreCase(c.name)) {
                    h264.add(c);
                } else {
                    rest.add(c);
                }
            }
            h264.addAll(rest);
            for (RtpTransceiver t : pc.getTransceivers()) {
                if (t.getMediaType() == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) {
                    t.setCodecPreferences(h264);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "preferH264: " + t.getMessage());
        }
    }

    private void applyOfferAndAnswer(final SessionDescription offer) {
        pc.setRemoteDescription(new SdpAdapter("setRemote") {
            @Override
            public void onSetSuccess() {
                // Callbacks podem chegar depois do close() — pc já disposed
                if (closed) {
                    return;
                }
                // createAnswer só pode rodar depois da offer remota aplicada
                pc.createAnswer(new SdpAdapter("createAnswer") {
                    @Override
                    public void onCreateSuccess(final SessionDescription sdp) {
                        if (closed) {
                            return;
                        }
                        // Só publica a answer depois que o setLocal confirmou —
                        // uma answer que falhou localmente não vale pro remoto
                        pc.setLocalDescription(new SdpAdapter("setLocal") {
                            @Override
                            public void onSetSuccess() {
                                if (closed) {
                                    return;
                                }
                                writeAnswerAsync(sdp);
                            }

                            @Override
                            public void onSetFailure(String s) {
                                close("setLocal: " + s);
                            }
                        }, sdp);
                    }
                }, new MediaConstraints());
            }

            @Override
            public void onSetFailure(String s) {
                close("setRemote: " + s);
            }
        }, offer);
    }

    private void writeAnswerAsync(final SessionDescription sdp) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    signaling.writeAnswer(sdp);
                } catch (Exception e) {
                    Log.e(TAG, "writeAnswer: " + e.getMessage());
                    close("writeAnswer: " + e.getMessage());
                }
            }
        }).start();
    }

    /** Candidato remoto recebido do RTDB (lado "phone"). */
    public void addRemoteIce(IceCandidate c) {
        PeerConnection p = pc;
        if (p != null && !closed) {
            p.addIceCandidate(c);
        }
    }

    /**
     * Marca a sessão como fechada e faz o teardown numa thread à parte:
     * pc.close() é bloqueante e close() pode ser chamado de dentro de
     * callbacks do libjingle (onIceConnectionChange etc.) — deadlock se
     * rodasse na thread deles.
     *
     * O guard é CAS lock-free de propósito: a signaling thread do libjingle
     * NUNCA pode bloquear num monitor nosso — o teardown() é synchronized e
     * o pc.close() dentro dele espera pela signaling thread; se ela também
     * esperasse o monitor (synchronized aqui), era deadlock circular e a
     * sessão zumbificava (visto em campo: worker travado em old.close(),
     * canal de comandos morto, ICE listener vazado).
     */
    public void close(final String reason) {
        if (!closeOnce.compareAndSet(false, true)) {
            return;
        }
        closed = true;
        connected = false;
        Log.i(TAG, "close: " + reason);
        new Thread(new Runnable() {
            @Override
            public void run() {
                teardown();
                listener.onClosed(reason);
            }
        }, "RtcClose").start();
    }

    /** synchronized: espera start() sair do monitor antes de desmontar. */
    private synchronized void teardown() {
        watchdog.shutdownNow();
        try {
            if (capturer != null) {
                capturer.dispose();
            }
            if (videoTrack != null) {
                videoTrack.dispose();
            }
            if (videoSource != null) {
                videoSource.dispose();
            }
            if (pc != null) {
                pc.close();
                pc.dispose();
            }
            if (helper != null) {
                helper.dispose();
            }
            if (factory != null) {
                factory.dispose();
            }
            if (eglBase != null) {
                eglBase.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "close teardown: " + t.getMessage());
        }
    }

    /** SdpObserver que só loga — sucesso de createAnswer tem override. */
    private static class SdpAdapter implements SdpObserver {
        private final String tag;

        SdpAdapter(String tag) {
            this.tag = tag;
        }

        @Override
        public void onCreateSuccess(SessionDescription sdp) {
            Log.i(TAG, tag + " onCreateSuccess");
        }

        @Override
        public void onSetSuccess() {
        }

        @Override
        public void onCreateFailure(String s) {
            Log.e(TAG, tag + " onCreateFailure: " + s);
        }

        @Override
        public void onSetFailure(String s) {
            Log.e(TAG, tag + " onSetFailure: " + s);
        }
    }
}
