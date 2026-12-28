package dev.jelly.dashcam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * Pipeline GL: recebe o mosaico 1920x800 das 4 câmeras do bdstar.render.engine
 * numa SurfaceTexture OES e copia (passthrough, sem dewarp) para as superfícies
 * de saída registradas — encoder MediaCodec e preview opcional.
 *
 * Roda num HandlerThread dedicado. É o mesmo papel do EvsGlPipeline do
 * DualDashcam, mas sem dewarp/intrínsecas (v1 grava o mosaico cru).
 */
public final class GlPipeline implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "GlPipeline";

    public static final int FEED_WIDTH = 1920;
    public static final int FEED_HEIGHT = 800;
    // Saída letterbox: mosaico em cima + faixa de painel de 160px embaixo
    // (fora da imagem — nada cobre as câmeras). Todos os consumers usam isso.
    public static final int PANEL_H = 160;
    public static final int OUT_WIDTH = FEED_WIDTH;
    public static final int OUT_HEIGHT = FEED_HEIGHT + PANEL_H; // 960

    private static final int MSG_FRAME = 1;
    private static final int MSG_WATCHDOG = 2;
    private static final int MSG_BUSY_CHECK = 3;
    private static final int MSG_RECOVER = 4;
    private static final long WATCHDOG_INTERVAL_MS = 2_000;
    private static final long WATCHDOG_STALE_MS = 6_000;
    // Auto-recovery: stale >60s dispara restart do evsengine (cooldown 120s)
    private static final long RECOVER_STALE_MS = 60_000;
    private static final long RECOVER_COOLDOWN_MS = 120_000;

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VSH =
            "uniform mat4 uTexMatrix;\n"
            + "attribute vec4 aPos;\n"
            + "attribute vec4 aTex;\n"
            + "varying vec2 vTex;\n"
            + "void main() {\n"
            + "  gl_Position = aPos;\n"
            + "  vTex = (uTexMatrix * aTex).xy;\n"
            + "}\n";

    private static final String FSH =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\n"
            + "varying vec2 vTex;\n"
            + "uniform samplerExternalOES sTex;\n"
            + "void main() {\n"
            + "  gl_FragColor = texture2D(sTex, vTex);\n"
            + "}\n";

    private static final String FSH_OVERLAY =
            "precision mediump float;\n"
            + "varying vec2 vTex;\n"
            + "uniform sampler2D sTex;\n"
            + "void main() {\n"
            + "  gl_FragColor = texture2D(sTex, vTex);\n"
            + "}\n";

    private static final float[] VERTICES = {
            -1f, -1f,   0f, 0f,
            -1f,  1f,   0f, 1f,
             1f, -1f,   1f, 0f,
             1f,  1f,   1f, 1f,
    };

    // Overlay cobre o viewport inteiro (o recorte da faixa é via glViewport).
    // v é espelhado em relação ao VERTICES da câmera: v=0 = topo do bitmap.
    private static final float[] VERTICES_OVERLAY = {
            -1f, -1f,   0f, 1f,
            -1f,  1f,   0f, 0f,
             1f, -1f,   1f, 1f,
             1f,  1f,   1f, 0f,
    };

    private static final int OVERLAY_W = 2048;
    private static final int OVERLAY_H = 160;
    // Texto do painel deslocado para não colidir com a seta esquerda
    private static final float TEXT_X = 170;
    // Chips telltale entre o fim do texto e a seta direita
    private static final float CHIP_TOP = 16, CHIP_BOTTOM = 144;
    private static final int AMBER = 0xFFFFBF00;
    private static final int BEAM_BLUE = 0xFF2979FF;
    private static final int OFF_STROKE = 0x55FFFFFF;
    private static final int OFF_FILL = 0x22FFFFFF;

    public interface Listener {
        void onInputState(boolean attached);
        void onFrame(long timestampNanos);
    }

    // Não-final: HandlerThread não é reiniciável — criamos um novo a cada start()
    private HandlerThread thread;
    private volatile Handler handler;
    private Listener listener;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLConfig eglConfig;
    private EGLSurface eglPbuffer = EGL14.EGL_NO_SURFACE;
    private volatile boolean eglReady;

    private int oesTextureId;
    private int program;
    private FloatBuffer quadBuffer;
    private final float[] texMatrix = new float[16];

    // Overlay de telemetria + painel queimado no vídeo (bitmap -> textura -> quad)
    private int overlayProgram;
    private int overlayTextureId;
    private FloatBuffer overlayBuffer;
    private Bitmap overlayBitmap;
    private Canvas overlayCanvas;
    private Paint overlayPaint;
    private Paint shapePaint;
    private Paint chipTextPaint;
    private volatile String[] overlayLines;
    private volatile int panelBits;
    // sticky: a prop de lâmpada já foi vista OSCILANDO (transição entre
    // samples) → pisca real existe e o bit passa a ser fonte exclusiva (OR
    // com o pisca sintético deixaria a seta acesa na fase apagada do relé)
    private boolean lampSeenL;
    private boolean lampSeenR;
    private int prevLampL = -1;
    private int prevLampR = -1;
    // true inicial: a faixa renderiza (telltales apagados) já no 1º frame,
    // sem esperar o primeiro setOverlayText (~1s) — senão ficaria lixo na tela
    private volatile boolean overlayDirty = true;

    private SurfaceTexture inputTexture;
    private Surface inputSurface;
    private volatile boolean inputAttached;
    private volatile long lastFrameNanos;
    /** Época do último attach — graça do watchdog (reattach a cada ~6s). */
    private long attachNanos;
    /** Início da janela morta: set no 1º attach sem frames, NÃO reseta nos
     *  reattachs — é ele que leva o stale real a >60s e dispara o recover. */
    private long firstDeadNanos;
    private volatile boolean running;
    private boolean framePending;
    private volatile boolean systemCamBusy;
    private int busyFreeStreak;
    private long lastEvsRecoverMs;
    // ~3.3 Hz: rápido o suficiente para as props de lâmpada de seta (~1.5 Hz)
    // aparecerem como pisca real no vídeo
    private static final long BUSY_CHECK_MS = 300;
    // Sleep guard: a cada ~7 busy-checks (~2.1 s). 3 leituras (~6 s) antes de
    // suspender, 2 (~4 s) para acordar — histerese contra flicker de prop.
    private static final int SLEEP_CHECK_EVERY = 7;
    private static final int SLEEP_STREAK = 3;
    private static final int WAKE_STREAK = 2;
    private volatile boolean suspended;
    private int sleepTick;
    private int sleepStreak;
    private int wakeStreak;
    private int lastIgn = Integer.MIN_VALUE;
    private int lastSleepSign = Integer.MIN_VALUE;
    private int lastInteractive = -1;
    private Object powerManager;

    /** Superfícies de saída ativas e seus EGLSurfaces. */
    private final Map<Surface, EGLSurface> outputs = new HashMap<Surface, EGLSurface>();
    /** Outputs requisitados — sobrevivem a um reinit EGL para reattach. */
    private final java.util.Set<Surface> requestedOutputs = new java.util.HashSet<Surface>();

    public void setListener(Listener l) {
        this.listener = l;
    }

    /** Atualiza o texto do overlay (chamado ~1 Hz pelo serviço). */
    public void setOverlayText(String line1, String line2) {
        overlayLines = new String[]{line1, line2};
        overlayDirty = true;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        framePending = false;
        thread = new HandlerThread("GlPipeline");
        thread.start();
        handler = new Handler(thread.getLooper()) {
            @Override
            public void handleMessage(Message msg) {
                switch (msg.what) {
                    case MSG_FRAME:
                        drawFrame();
                        break;
                    case MSG_WATCHDOG:
                        watchdog();
                        break;
                    case MSG_BUSY_CHECK:
                        if (running) {
                            checkSystemCamBusy();
                            pollPanel();
                            if (++sleepTick >= SLEEP_CHECK_EVERY) {
                                sleepTick = 0;
                                checkSleepState();
                            }
                            handler.sendEmptyMessageDelayed(MSG_BUSY_CHECK, BUSY_CHECK_MS);
                        }
                        break;
                    case MSG_RECOVER:
                        recoverEvs(msg.obj != null ? msg.obj.toString() : "manual");
                        break;
                }
            }
        };
        handler.post(new Runnable() {
            @Override
            public void run() {
                // Checagem de ré primeiro: se a câmera do sistema já está
                // ocupada, o primeiro attach não deve tomar o lock
                checkSystemCamBusy();
                handler.sendEmptyMessageDelayed(MSG_BUSY_CHECK, BUSY_CHECK_MS);
                CamLog.event("pipe_start", "\"evsUp\":"
                        + (EvsBinderClient.isServiceAvailable() ? 1 : 0));
                ensureStarted();
                // watchdog sempre agenda — cobre falhas de init/attach com retry
                handler.sendEmptyMessageDelayed(MSG_WATCHDOG, WATCHDOG_INTERVAL_MS);
            }
        });
    }

    public synchronized void stop() {
        running = false;
        Handler h = handler;
        if (h == null) {
            return;
        }
        final Object lock = new Object();
        synchronized (lock) {
            boolean posted = h.post(new Runnable() {
                @Override
                public void run() {
                    shutdownGl();
                    synchronized (lock) {
                        lock.notify();
                    }
                }
            });
            if (posted) {
                try {
                    lock.wait(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        thread.quitSafely();
        handler = null;
    }

    /** Registra uma superfície de saída (encoder/preview). Seguro de qualquer thread. */
    public void addOutput(final Surface surface) {
        Handler h = handler;
        if (h == null || surface == null || !surface.isValid()) {
            return;
        }
        h.post(new Runnable() {
            @Override
            public void run() {
                requestedOutputs.add(surface);
                addOutputOnGl(surface);
            }
        });
    }

    public void removeOutput(final Surface surface) {
        Handler h = handler;
        if (h == null || surface == null) {
            return;
        }
        h.post(new Runnable() {
            @Override
            public void run() {
                requestedOutputs.remove(surface);
                EGLSurface es = outputs.remove(surface);
                if (es != null && es != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, es);
                }
            }
        });
    }

    public int outputCount() {
        synchronized (outputs) {
            return outputs.size();
        }
    }

    public long lastFrameNanos() {
        return lastFrameNanos;
    }

    public boolean isInputAttached() {
        return inputAttached;
    }

    // ------------------------------------------------------------ lifecycle

    /** init EGL + objetos GL (uma vez) e anexa o input. Chamado no thread GL. */
    private void ensureStarted() {
        try {
            if (!eglReady) {
                initEgl();
                initGlObjects();
                eglReady = true;
                // Reattach de outputs registrados antes do (re)init EGL
                for (Surface s : new java.util.ArrayList<Surface>(requestedOutputs)) {
                    addOutputOnGl(s);
                }
            }
            if (!inputAttached) {
                attachInput();
            }
        } catch (Throwable t) {
            Log.e(TAG, "ensureStarted failed", t);
            // init parcial (ex.: shader falhou) vazaria EGL por retry — limpa
            shutdownGl();
            notifyInputState(false);
        }
    }

    private void watchdog() {
        if (!running) {
            return;
        }
        if (systemCamBusy || suspended) {
            // ré: feed liberado propositalmente — não reanexar nem
            // tratar como stale (evita brigar pelo mDvrCameraLock).
            // suspended: feed solto por sono do carro — idem.
            Handler h = handler;
            if (h != null) {
                h.sendEmptyMessageDelayed(MSG_WATCHDOG, WATCHDOG_INTERVAL_MS);
            }
            return;
        }
        if (!eglReady || !inputAttached) {
            ensureStarted();
        } else {
            // staleness pela chegada do frame (nanoTime), não pelo timestamp
            // do buffer — a base do getTimestamp() depende do producer.
            // Três relógios: attachAge (~6s de graça por attach antes de
            // reanexar de novo) e deadMs (tempo REAL sem frame — se o attach
            // o resetasse, deadMs >60s nunca aconteceria e o recoverEvs seria
            // código morto: era o que acontecia antes do fix). O gate exige
            // OS DOIS: sem o deadMs o watchdog reattacha feed saudável a
            // cada ~6s (churn de attach/detach no evsengine); sem o
            // attachAge ele martelaria attach a cada tick numa janela morta.
            long now = System.nanoTime();
            long attachAgeMs = (now - attachNanos) / 1_000_000;
            long deadMs = lastFrameNanos > 0
                    ? (now - lastFrameNanos) / 1_000_000
                    : firstDeadNanos > 0 ? (now - firstDeadNanos) / 1_000_000 : 0;
            if (deadMs > WATCHDOG_STALE_MS && attachAgeMs > WATCHDOG_STALE_MS) {
                if (deadMs > RECOVER_STALE_MS
                        && SystemClock.elapsedRealtime() - lastEvsRecoverMs
                                > RECOVER_COOLDOWN_MS) {
                    // Reattach não resolve: o engine congela frames para todos
                    // os consumidores (visto na 360/ré também). Única cura
                    // observada é reiniciar o serviço.
                    recoverEvs("auto: feed parado " + deadMs + "ms");
                } else {
                    Log.w(TAG, "input stale " + deadMs + "ms — reattach");
                    CamLog.event("stale", "\"deadMs\":" + deadMs);
                    attachInput();
                }
            }
        }
        Handler h = handler;
        if (h != null) {
            h.sendEmptyMessageDelayed(MSG_WATCHDOG, WATCHDOG_INTERVAL_MS);
        }
    }

    // ------------------------------------------------------------------ EGL

    private void initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new IllegalStateException("eglGetDisplay failed");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new IllegalStateException("eglInitialize failed");
        }
        int[] attribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT | EGL14.EGL_WINDOW_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
            throw new IllegalStateException("eglChooseConfig failed (recordable)");
        }
        eglConfig = configs[0];
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new IllegalStateException("eglCreateContext failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
        eglPbuffer = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig,
                new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        if (eglPbuffer == EGL14.EGL_NO_SURFACE) {
            throw new IllegalStateException("eglCreatePbufferSurface failed");
        }
        makeCurrent(eglPbuffer);
    }

    private void initGlObjects() {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, VSH);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FSH);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            throw new IllegalStateException("glLinkProgram: " + GLES20.glGetProgramInfoLog(program));
        }
        quadBuffer = ByteBuffer.allocateDirect(VERTICES.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        quadBuffer.put(VERTICES).position(0);

        // Programa + quad + canvas do overlay
        int ovs = compileShader(GLES20.GL_VERTEX_SHADER, VSH);
        int ofs = compileShader(GLES20.GL_FRAGMENT_SHADER, FSH_OVERLAY);
        overlayProgram = GLES20.glCreateProgram();
        GLES20.glAttachShader(overlayProgram, ovs);
        GLES20.glAttachShader(overlayProgram, ofs);
        GLES20.glLinkProgram(overlayProgram);
        GLES20.glGetProgramiv(overlayProgram, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            throw new IllegalStateException("overlay link: " + GLES20.glGetProgramInfoLog(overlayProgram));
        }
        overlayBuffer = ByteBuffer.allocateDirect(VERTICES_OVERLAY.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        overlayBuffer.put(VERTICES_OVERLAY).position(0);
        overlayBitmap = Bitmap.createBitmap(OVERLAY_W, OVERLAY_H, Bitmap.Config.ARGB_8888);
        overlayCanvas = new Canvas(overlayBitmap);
        overlayPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        overlayPaint.setColor(Color.WHITE);
        overlayPaint.setTextSize(56f);
        shapePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        chipTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        chipTextPaint.setTextSize(44f);
        chipTextPaint.setFakeBoldText(true);
        chipTextPaint.setTextAlign(Paint.Align.CENTER);
    }

    private int genOesTexture() {
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        return tex[0];
    }

    private static int compileShader(int type, String src) {
        int id = GLES20.glCreateShader(type);
        GLES20.glShaderSource(id, src);
        GLES20.glCompileShader(id);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(id);
            GLES20.glDeleteShader(id);
            throw new IllegalStateException("shader compile: " + log);
        }
        return id;
    }

    private void makeCurrent(EGLSurface surface) {
        if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) {
            throw new IllegalStateException("eglMakeCurrent failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
    }

    // ---------------------------------------------------------------- input

    /** Cria SurfaceTexture+Surface de entrada e anexa ao bdstar.render.engine. */
    private void attachInput() {
        if (systemCamBusy || suspended) {
            Log.d(TAG, "attach pulado — sistema ocupado ou carro dormindo");
            return;
        }
        releaseInput();
        if (!EvsBinderClient.connect()) {
            CamLog.event("attach", "\"ok\":0,\"evsUp\":0");
            notifyInputState(false);
            return;
        }
        // Nova textura OES por anexo (como o EvsGlPipeline.recreateInputSurface:
        // rebind sobre textura com EGLImage antiga pode falhar em alguns drivers)
        makeCurrent(eglPbuffer);
        if (oesTextureId != 0) {
            int[] t = {oesTextureId};
            GLES20.glDeleteTextures(1, t, 0);
        }
        oesTextureId = genOesTexture();
        inputTexture = new SurfaceTexture(oesTextureId);
        inputTexture.setDefaultBufferSize(FEED_WIDTH, FEED_HEIGHT);
        inputTexture.setOnFrameAvailableListener(this, handler);
        inputSurface = new Surface(inputTexture);
        inputAttached = EvsBinderClient.attachDvrSurface(inputSurface);
        // Época do attach NÃO vai para lastFrameNanos: o stale real (sem
        // frame há >60s) tem que sobreviver a reattachs para o recoverEvs
        // disparar. attachNanos = graça "deu tempo de produzir?"; a janela
        // morta (firstDeadNanos) começa só no 1º attach sem frames.
        long now = System.nanoTime();
        attachNanos = now;
        if (firstDeadNanos == 0) {
            firstDeadNanos = now;
        }
        Log.i(TAG, "attach input: attached=" + inputAttached);
        CamLog.event("attach", "\"ok\":" + (inputAttached ? 1 : 0)
                + ",\"evsUp\":1");
        notifyInputState(inputAttached);
    }

    /**
     * Ré ocupa as câmeras (rvc). Ao entrar em busy, releaseInput()
     * mata o IGraphicBufferProducer e o engine destrava as câmeras; ao sair,
     * reanexa — mesmo modelo do release(consumer) do DualDashcam.
     * peekSystemCamBusy é tri-state e nunca conecta: não bloqueia o GL thread.
     * Histerese de 2 leituras livres antes de reanexar: uma falha transitória
     * de prop não deve derrubar o feed de volta no meio da manobra.
     */
    private void checkSystemCamBusy() {
        Boolean busy;
        try {
            busy = CarProps.peekSystemCamBusy();
        } catch (Throwable t) {
            return;
        }
        if (busy == null) {
            return; // sem leitura: mantém o estado atual
        }
        if (busy) {
            busyFreeStreak = 0;
            if (systemCamBusy) {
                return;
            }
            systemCamBusy = true;
            Log.i(TAG, "câmera de ré do sistema ativa — liberando feed");
            CamLog.event("busy", "\"v\":1");
            releaseInput();
            lastFrameNanos = 0;
            firstDeadNanos = 0; // busy deliberado: janela morta reinicia
            notifyInputState(false);
        } else {
            if (!systemCamBusy) {
                return;
            }
            if (++busyFreeStreak < 2) {
                return;
            }
            busyFreeStreak = 0;
            systemCamBusy = false;
            Log.i(TAG, "câmera do sistema liberada — reanexando feed");
            CamLog.event("busy", "\"v\":0");
            try {
                ensureStarted(); // cobre também EGL quebrado durante o busy
            } catch (Throwable t) {
                Log.e(TAG, "reattach pós-busy falhou", t);
            }
        }
    }

    /**
     * Guarda de sono: o MAX9286/ISP latcha quando o SoC suspende com o feed
     * EVS preso (freeze da ré no wake — a falha que o reboot da central cura
     * mas o recoverEvs não). Solta o input quando o carro está indo dormir —
     * tela apagada + ignição OFF/ACC/LOCK, ou o MCU sinalizando via
     * SOC_SLEEP_SIGN — para o suspend rodar sem stream ativo. Reanexa ao
     * acordar (tela interativa ou ignição ON/START). ign ilegível não suspende
     * (fail-open: na dúvida continua gravando).
     */
    private void checkSleepState() {
        int ign, sign;
        boolean interactive;
        try {
            ign = CarProps.peekInt(CarProps.IGNITION_STATE);
            sign = CarProps.peekInt(CarProps.SOC_SLEEP_SIGN);
            interactive = isInteractive();
        } catch (Throwable t) {
            return;
        }
        int intFlag = interactive ? 1 : 0;
        if (ign != lastIgn || sign != lastSleepSign || intFlag != lastInteractive) {
            Log.i(TAG, "power: ign=" + ign + " sleepSign=" + sign
                    + " interactive=" + interactive);
            CamLog.event("pw", "\"ign\":" + ign + ",\"sign\":" + sign
                    + ",\"int\":" + intFlag);
            lastIgn = ign;
            lastSleepSign = sign;
            lastInteractive = intFlag;
        }
        boolean sleepWanted = !interactive
                && (sign > 0 || (ign >= 1 && ign <= 3));
        boolean wakeWanted = interactive || ign >= 4;
        if (sleepWanted) {
            wakeStreak = 0;
            if (suspended || ++sleepStreak < SLEEP_STREAK) {
                return;
            }
            sleepStreak = 0;
            suspended = true;
            Log.i(TAG, "carro indo dormir — liberando feed (ign=" + ign
                    + " sign=" + sign + ")");
            CamLog.event("sleep", "\"v\":1,\"ign\":" + ign
                    + ",\"sign\":" + sign);
            releaseInput();
            lastFrameNanos = 0;
            firstDeadNanos = 0; // sono deliberado: janela morta reinicia
            notifyInputState(false);
        } else if (wakeWanted) {
            sleepStreak = 0;
            if (!suspended || ++wakeStreak < WAKE_STREAK) {
                return;
            }
            wakeStreak = 0;
            suspended = false;
            Log.i(TAG, "carro acordou — reanexando feed (ign=" + ign + ")");
            CamLog.event("sleep", "\"v\":0,\"ign\":" + ign);
            try {
                ensureStarted();
            } catch (Throwable t) {
                Log.e(TAG, "reattach pós-sleep falhou", t);
            }
        } else {
            sleepStreak = 0;
            wakeStreak = 0;
        }
    }

    private android.content.Context appCtx() {
        try {
            return (android.content.Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Tela interativa (ligada). Falha de leitura → true (fail-open). */
    private boolean isInteractive() {
        try {
            android.content.Context ctx = appCtx();
            if (ctx == null) {
                return true;
            }
            Object pm = powerManager;
            if (pm == null) {
                pm = ctx.getSystemService(android.content.Context.POWER_SERVICE);
                powerManager = pm;
            }
            return pm instanceof android.os.PowerManager
                    && ((android.os.PowerManager) pm).isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * Props do painel de instrumentos (~3.3 Hz junto com o busy-check).
     * Mudança suja o overlay — a próxima drawFrame re-renderiza o bitmap.
     */
    private void pollPanel() {
        int bits;
        try {
            bits = CarProps.peekPanel();
        } catch (Throwable t) {
            return;
        }
        int lampL = (bits & CarProps.PANEL_LAMP_L) != 0 ? 1 : 0;
        int lampR = (bits & CarProps.PANEL_LAMP_R) != 0 ? 1 : 0;
        // Latch só em transição: uma prop estática ≠0 (status, não relé) não
        // pode congelar o lado no estado aceso e matar o pisca sintético
        if (prevLampL >= 0 && lampL != prevLampL) {
            lampSeenL = true;
        }
        if (prevLampR >= 0 && lampR != prevLampR) {
            lampSeenR = true;
        }
        prevLampL = lampL;
        prevLampR = lampR;
        if (bits != panelBits) {
            // calibração: valores crus de todas as props do painel no logcat
            Log.i(TAG, "panel bits=" + bits + " raw: " + CarProps.panelRawDump());
        }
        // Com o sintético ativo o bitmask é constante — sujar a cada tick
        // (~3 Hz < meio-período de 350 ms) é o que anima o pisca de verdade
        boolean synthActive = (!lampSeenL
                    && (bits & (CarProps.PANEL_TURN_L | CarProps.PANEL_HAZARD)) != 0)
                || (!lampSeenR
                    && (bits & (CarProps.PANEL_TURN_R | CarProps.PANEL_HAZARD)) != 0);
        if (bits != panelBits || synthActive) {
            panelBits = bits;
            overlayDirty = true;
        }
    }

    /**
     * Pedido de destravamento da câmera (botão na UI). Roda no GL thread.
     */
    public void recoverCamera(String reason) {
        Handler h = handler;
        if (h != null) {
            Message.obtain(h, MSG_RECOVER, reason).sendToTarget();
        }
    }

    /**
     * Destravamento de câmera: quando o evsengine congela ele para de entregar
     * frames a TODOS os consumidores (nossa tela preta E a 360/ré congeladas) —
     * reattach não adianta. A cura observada é reiniciar evsengine+evsapp;
     * uid 1000 não pode matar processo root, então tentamos ctl.restart via
     * setprop (funciona se a SELinux permitir para system_app).
     */
    private void recoverEvs(String reason) {
        lastEvsRecoverMs = SystemClock.elapsedRealtime();
        Log.w(TAG, "recuperação de câmera (" + reason + "): restart evsengine/evsapp");
        CamLog.event("recover", "\"reason\":\""
                + reason.replace("\"", "'") + "\"");
        releaseInput();
        boolean ok = true;
        StringBuilder rcs = new StringBuilder();
        for (String svc : new String[]{"vendor.evs-hal", "evsengine", "evsapp"}) {
            try {
                Process p = new ProcessBuilder("setprop", "ctl.restart", svc)
                        .redirectErrorStream(true).start();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                java.io.InputStream in = p.getInputStream();
                byte[] b = new byte[256];
                int n;
                while ((n = in.read(b)) > 0) {
                    bos.write(b, 0, n);
                }
                int rc = p.waitFor();
                Log.i(TAG, "ctl.restart " + svc + " rc=" + rc
                        + " out=" + bos.toString().trim());
                if (rcs.length() > 0) {
                    rcs.append(',');
                }
                rcs.append(rc);
                if (rc != 0) {
                    ok = false;
                }
            } catch (Throwable t) {
                Log.w(TAG, "ctl.restart " + svc + " falhou", t);
                if (rcs.length() > 0) {
                    rcs.append(',');
                }
                rcs.append('x');
                ok = false;
            }
        }
        CamLog.event("recover_rc", "\"allOk\":" + (ok ? 1 : 0)
                + ",\"rcs\":\"" + rcs + "\"");
        // Engine sobe e religa a câmera em ~2-3s; sem frames antes disso
        try {
            Thread.sleep(ok ? 4000 : 1500);
        } catch (InterruptedException ignored) { }
        try {
            ensureStarted();
        } catch (Throwable t) {
            Log.e(TAG, "reattach pós-recovery falhou", t);
        }
        // Verificação ~15s depois: frames voltaram ou não? Discrimina
        // "ctl.restart negado" de "restart ok mas feed não voltou".
        Handler h = handler;
        if (h != null) {
            h.postDelayed(new Runnable() {
                @Override public void run() {
                    long dead = lastFrameNanos > 0
                            ? (System.nanoTime() - lastFrameNanos) / 1_000_000
                            : -1;
                    CamLog.event("recover_check", "\"feedAlive\":"
                            + (dead >= 0 && dead < 15000 ? 1 : 0)
                            + ",\"deadMs\":" + dead);
                }
            }, 15000);
        }
    }

    private void releaseInput() {
        inputAttached = false;
        framePending = false;
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
        if (inputTexture != null) {
            inputTexture.setOnFrameAvailableListener(null);
            inputTexture.release();
            inputTexture = null;
        }
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        if (st != inputTexture) {
            return; // textura de um attach antigo já liberado
        }
        Handler h = handler;
        if (h != null && !framePending) {
            if (h.sendEmptyMessage(MSG_FRAME)) {
                framePending = true;
            }
        }
    }

    private void drawFrame() {
        framePending = false;
        if (!running || inputTexture == null || !inputAttached) {
            return;
        }
        try {
            inputTexture.updateTexImage();
            inputTexture.getTransformMatrix(texMatrix);
        } catch (Throwable t) {
            Log.w(TAG, "updateTexImage: " + t.getMessage());
            return;
        }
        if (firstDeadNanos != 0) {
            CamLog.event("feed_ok", "\"afterDeadMs\":"
                    + (System.nanoTime() - firstDeadNanos) / 1_000_000);
        }
        lastFrameNanos = System.nanoTime();
        firstDeadNanos = 0; // frame real — fecha a janela morta
        // timestamp do producer só para pacing do encoder
        long presentationNs = inputTexture.getTimestamp();
        if (presentationNs <= 0) {
            presentationNs = lastFrameNanos;
        }
        if (outputs.isEmpty()) {
            return;
        }
        if (overlayDirty) {
            try {
                renderOverlayTexture();
            } catch (Throwable t) {
                Log.w(TAG, "render overlay: " + t.getMessage());
            }
            overlayDirty = false;
        }
        int[] wh = new int[2];
        for (Map.Entry<Surface, EGLSurface> e : outputs.entrySet()) {
            EGLSurface out = e.getValue();
            try {
                makeCurrent(out);
                EGL14.eglQuerySurface(eglDisplay, out, EGL14.EGL_WIDTH, wh, 0);
                EGL14.eglQuerySurface(eglDisplay, out, EGL14.EGL_HEIGHT, wh, 1);
                // Letterbox: vídeo na faixa de cima, painel dedicado embaixo
                // — a faixa nunca sobrepõe a imagem das câmeras.
                int panelPx = wh[1] * PANEL_H / OUT_HEIGHT;
                GLES20.glViewport(0, panelPx, wh[0], wh[1] - panelPx);
                drawQuad();
                if (overlayTextureId != 0) {
                    GLES20.glViewport(0, 0, wh[0], panelPx);
                    drawOverlay();
                }
                EGLExt.eglPresentationTimeANDROID(eglDisplay, out, presentationNs);
                EGL14.eglSwapBuffers(eglDisplay, out);
            } catch (Throwable t) {
                Log.w(TAG, "draw output failed: " + t.getMessage());
            }
        }
        int err = GLES20.glGetError();
        if (err != GLES20.GL_NO_ERROR) {
            Log.w(TAG, "gl error 0x" + Integer.toHexString(err));
        }
        Listener l = listener;
        if (l != null) {
            l.onFrame(lastFrameNanos);
        }
    }

    private void drawQuad() {
        GLES20.glUseProgram(program);
        int aPos = GLES20.glGetAttribLocation(program, "aPos");
        int aTex = GLES20.glGetAttribLocation(program, "aTex");
        int uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        int sTex = GLES20.glGetUniformLocation(program, "sTex");
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId);
        GLES20.glUniform1i(sTex, 0);
        quadBuffer.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quadBuffer);
        GLES20.glEnableVertexAttribArray(aPos);
        quadBuffer.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quadBuffer);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
    }

    /** Re-renderiza o bitmap de telemetria + painel e sobe como textura (thread GL). */
    private void renderOverlayTexture() {
        if (overlayBitmap == null) {
            return;
        }
        makeCurrent(eglPbuffer);
        overlayBitmap.eraseColor(Color.argb(0x88, 0, 0, 0));
        String[] lines = overlayLines;
        if (lines != null) {
            overlayCanvas.save();
            overlayCanvas.clipRect(0, 0, 1440, OVERLAY_H); // texto nunca entra nos chips
            overlayCanvas.drawText(lines[0] != null ? lines[0] : "", TEXT_X, 64, overlayPaint);
            overlayCanvas.drawText(lines.length > 1 && lines[1] != null ? lines[1] : "",
                    TEXT_X, 140, overlayPaint);
            overlayCanvas.restore();
        }
        drawPanel(overlayCanvas, panelBits);
        if (overlayTextureId == 0) {
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            overlayTextureId = t[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        } else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId);
        }
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlayBitmap, 0);
    }

    /**
     * Painel de instrumentos: seta chevron em cada ponta (âmbar quando acesa)
     * e chips telltale entre o texto e a seta direita — BRAKE vermelho,
     * marcha (P/R/N/D, vermelha com EPB engatado), (A) auto-hold verde e
     * pictograma azul de farol alto. Pisca: se as props de lâmpada
     * do BCM oscilam, o bit segue o relé real; se a lâmpada não lê, um pisca
     * sintético de ~1.4 Hz dispara enquanto alavanca/hazard estiverem ativos.
     */
    private void drawPanel(Canvas c, int bits) {
        boolean synthOn = (SystemClock.elapsedRealtime() / 350) % 2 == 0;
        boolean hazard = (bits & CarProps.PANEL_HAZARD) != 0;
        // Lâmpada viva (lampSeen*) é exclusiva — segue a fase real do relé;
        // lâmpada morta cai no pisca sintético dirigido por alavanca/hazard
        boolean leftOn = lampSeenL
                ? (bits & CarProps.PANEL_LAMP_L) != 0
                : ((bits & CarProps.PANEL_TURN_L) != 0 || hazard) && synthOn;
        boolean rightOn = lampSeenR
                ? (bits & CarProps.PANEL_LAMP_R) != 0
                : ((bits & CarProps.PANEL_TURN_R) != 0 || hazard) && synthOn;
        drawArrow(c, true, leftOn);
        drawArrow(c, false, rightOn);

        float x = 1450;
        drawChip(c, x, x + 140, "BRAKE", (bits & CarProps.PANEL_BRAKE) != 0,
                0xFFD32F2F, Color.WHITE);
        x += 154;
        // Marcha: chip sempre aceso com a letra (P/R/N/D); vermelho quando
        // o EPB está engatado — inclusive (P) em D, como o cluster
        int gear = (bits & CarProps.PANEL_GEAR_MASK) >> CarProps.PANEL_GEAR_SHIFT;
        boolean epb = (bits & CarProps.PANEL_PARK) != 0;
        drawChip(c, x, x + 84, CarProps.gearLetter(gear), true,
                epb ? 0xFFD32F2F : Color.WHITE, epb ? Color.WHITE : Color.BLACK);
        x += 98;
        drawChip(c, x, x + 76, "(A)", (bits & CarProps.PANEL_AUTOHOLD) != 0,
                0xFF2E7D32, Color.WHITE);
        x += 90;
        drawBeamChip(c, x, x + 100, (bits & CarProps.PANEL_HIGHBEAM) != 0);
    }

    private void drawArrow(Canvas c, boolean left, boolean on) {
        android.graphics.Path p = new android.graphics.Path();
        float tip = left ? 16 : OVERLAY_W - 16;
        float base = left ? 150 : OVERLAY_W - 150;
        p.moveTo(tip, 80);
        p.lineTo(base, 16);
        p.lineTo(base, 144);
        p.close();
        shapePaint.setStyle(on ? Paint.Style.FILL : Paint.Style.STROKE);
        shapePaint.setColor(on ? AMBER : OFF_STROKE);
        shapePaint.setStrokeWidth(6);
        c.drawPath(p, shapePaint);
    }

    private void drawChip(Canvas c, float l, float r, String label,
            boolean on, int fill, int textColor) {
        shapePaint.setStyle(Paint.Style.FILL);
        shapePaint.setColor(on ? fill : OFF_FILL);
        android.graphics.RectF rect = new android.graphics.RectF(l, CHIP_TOP, r, CHIP_BOTTOM);
        c.drawRoundRect(rect, 18, 18, shapePaint);
        if (!on) {
            shapePaint.setStyle(Paint.Style.STROKE);
            shapePaint.setColor(OFF_STROKE);
            shapePaint.setStrokeWidth(3);
            c.drawRoundRect(rect, 18, 18, shapePaint);
        }
        chipTextPaint.setColor(on ? textColor : OFF_STROKE);
        float ty = (CHIP_TOP + CHIP_BOTTOM) / 2
                - (chipTextPaint.descent() + chipTextPaint.ascent()) / 2;
        c.drawText(label, (l + r) / 2, ty, chipTextPaint);
    }

    /** Farol alto: chip azul com o pictograma ISO — raios + meia-lente. */
    private void drawBeamChip(Canvas c, float l, float r, boolean on) {
        drawChip(c, l, r, "", on, BEAM_BLUE, Color.WHITE);
        int color = on ? Color.WHITE : OFF_STROKE;
        float midY = (CHIP_TOP + CHIP_BOTTOM) / 2;
        // lente: meio-disco com a face plana à esquerda (arco -90..+90)
        android.graphics.RectF lens = new android.graphics.RectF(
                r - 74, midY - 34, r - 6, midY + 34);
        shapePaint.setStyle(Paint.Style.FILL);
        shapePaint.setColor(color);
        c.drawArc(lens, -90, 180, true, shapePaint);
        // raios à esquerda da face plana da lente (face em x = r-40)
        shapePaint.setStrokeWidth(7);
        for (int i = -1; i <= 1; i++) {
            float y = midY + i * 24;
            c.drawLine(l + 16, y, r - 44, y, shapePaint);
        }
    }

    /** Desenha a faixa de telemetria sobre o mosaico (blend alfa). */
    private void drawOverlay() {
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(overlayProgram);
        int aPos = GLES20.glGetAttribLocation(overlayProgram, "aPos");
        int aTex = GLES20.glGetAttribLocation(overlayProgram, "aTex");
        int uTexMatrix = GLES20.glGetUniformLocation(overlayProgram, "uTexMatrix");
        int sTex = GLES20.glGetUniformLocation(overlayProgram, "sTex");
        float[] identity = new float[16];
        android.opengl.Matrix.setIdentityM(identity, 0);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, identity, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId);
        GLES20.glUniform1i(sTex, 0);
        overlayBuffer.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, overlayBuffer);
        GLES20.glEnableVertexAttribArray(aPos);
        overlayBuffer.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, overlayBuffer);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    private void addOutputOnGl(Surface surface) {
        if (!eglReady || outputs.containsKey(surface)) {
            return;
        }
        EGLSurface es = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface,
                new int[]{EGL14.EGL_NONE}, 0);
        if (es == null || es == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreateWindowSurface failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            requestedOutputs.remove(surface);
            return;
        }
        outputs.put(surface, es);
        Log.i(TAG, "output added, total=" + outputs.size());
    }

    private void notifyInputState(boolean attached) {
        Listener l = listener;
        if (l != null) {
            l.onInputState(attached);
        }
    }

    private void shutdownGl() {
        releaseInput();
        for (EGLSurface es : outputs.values()) {
            if (es != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, es);
            }
        }
        outputs.clear();
        if (program != 0) {
            GLES20.glDeleteProgram(program);
            program = 0;
        }
        if (overlayProgram != 0) {
            GLES20.glDeleteProgram(overlayProgram);
            overlayProgram = 0;
        }
        if (oesTextureId != 0) {
            int[] t = {oesTextureId};
            GLES20.glDeleteTextures(1, t, 0);
            oesTextureId = 0;
        }
        if (overlayTextureId != 0) {
            int[] t = {overlayTextureId};
            GLES20.glDeleteTextures(1, t, 0);
            overlayTextureId = 0;
        }
        overlayBitmap = null;
        overlayCanvas = null;
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglPbuffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglPbuffer);
                eglPbuffer = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
        eglReady = false;
    }
}
