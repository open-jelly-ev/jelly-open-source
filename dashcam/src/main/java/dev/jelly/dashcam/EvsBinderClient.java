package dev.jelly.dashcam;

import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import android.view.Surface;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * Cliente binder direto para o serviço nativo "bdstar.render.engine" (daemon EVS
 * do fornecedor BDStar, roda como root em /system/bin/evsengine).
 *
 * Portado de br.com.central.dualdashcam.camera.EvsBinderClient (RE em
 * docs/cameras-360.md). A wire-format é:
 *   transact(1) : openCamera(cstring cameraId)
 *   transact(2) : setPreviewParam(IGraphicBufferProducer, cstring previewType, cstring cameraId)
 * Strings são cstrings NUL-terminated alinhadas em palavras de 4 bytes.
 */
public final class EvsBinderClient {
    private static final String TAG = "EvsBinderClient";
    private static final String SERVICE_NAME = "bdstar.render.engine";
    private static final String DESCRIPTOR = "bdstar.render.engine";
    private static final int TX_OPEN_CAMERA = 1;
    private static final int TX_SET_PREVIEW_PARAM = 2;
    private static final int SURFACE_PRODUCER_OFFSET = 12;

    public static final String CAMERA_ID_AVM = "avm";
    public static final String PREVIEW_TYPE_AVM = "avm";
    public static final String PREVIEW_TYPE_DVR = "dvr";
    public static final String PREVIEW_TYPE_RVC = "rvc";

    private static IBinder binder;

    private EvsBinderClient() {
    }

    public static boolean connect() {
        IBinder b = binder;
        if (b != null && b.isBinderAlive()) {
            return true;
        }
        try {
            Object svc = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class)
                    .invoke(null, SERVICE_NAME);
            binder = svc instanceof IBinder ? (IBinder) svc : null;
            if (binder != null) {
                Log.i(TAG, "Connected to bdstar.render.engine");
            } else {
                Log.e(TAG, "ServiceManager returned null for bdstar.render.engine");
            }
            return binder != null;
        } catch (Throwable t) {
            Log.e(TAG, "connect failed", t);
            return false;
        }
    }

    public static boolean isServiceAvailable() {
        IBinder b = binder;
        return b != null && b.isBinderAlive();
    }

    public static boolean openCamera(String cameraId) {
        IBinder b = binder;
        if (b == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            writeCString(data, cameraId);
            b.transact(TX_OPEN_CAMERA, data, reply, 0);
            Log.d(TAG, "openCamera(" + cameraId + ") ok, reply=" + reply.dataSize() + " bytes");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "openCamera(" + cameraId + ") failed", t);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public static boolean attachDvrSurface(Surface surface) {
        return attachSurface(surface, PREVIEW_TYPE_DVR, CAMERA_ID_AVM);
    }

    public static boolean attachSurface(Surface surface, String previewType, String cameraId) {
        IBinder b = binder;
        if (b == null) {
            return false;
        }
        IBinder igbp = extractIgbpBinder(surface);
        if (igbp == null) {
            Log.e(TAG, "attachSurface(" + previewType + "): null IGbP binder");
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeStrongBinder(igbp);
            writeCString(data, previewType);
            writeCString(data, cameraId);
            boolean ok = b.transact(TX_SET_PREVIEW_PARAM, data, reply, 0);
            Log.d(TAG, "attachSurface(" + previewType + "," + cameraId + "): ok=" + ok
                    + " reply=" + reply.dataSize() + "B");
            return ok;
        } catch (Throwable t) {
            Log.e(TAG, "attachSurface(" + previewType + ") failed", t);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /**
     * Extrai o binder IGraphicBufferProducer de um Surface. O serviço espera o
     * producer, não o Surface parcelável. Tenta (1) método oculto getBinder(),
     * (2) leitura estruturada do writeToParcel, (3) varredura de offsets.
     */
    public static IBinder extractIgbpBinder(Surface surface) {
        IBinder b = tryGetBinder(surface);
        if (b != null) {
            Log.d(TAG, "extractIgbpBinder: method=getBinder success");
            return b;
        }
        b = tryParcel(surface);
        if (b != null) {
            Log.d(TAG, "extractIgbpBinder: method=writeToParcel success");
            return b;
        }
        b = tryScan(surface);
        if (b != null) {
            Log.d(TAG, "extractIgbpBinder: method=scan success");
            return b;
        }
        Log.e(TAG, "extractIgbpBinder: all methods failed, isValid=" + surface.isValid());
        return null;
    }

    private static IBinder tryGetBinder(Surface surface) {
        try {
            Method m = Surface.class.getDeclaredMethod("getBinder");
            m.setAccessible(true);
            Object r = m.invoke(surface);
            return r instanceof IBinder ? (IBinder) r : null;
        } catch (Throwable t) {
            Log.d(TAG, "getBinder() unavailable: " + t.getMessage());
            return null;
        }
    }

    private static IBinder tryParcel(Surface surface) {
        Parcel p = Parcel.obtain();
        try {
            surface.writeToParcel(p, 0);
            p.setDataPosition(0);
            String name = p.readString();
            int typeFlag = p.readInt();
            IBinder b = typeFlag != 0 ? p.readStrongBinder() : null;
            Log.d(TAG, "tryParcel: name='" + name + "' typeFlag=" + typeFlag + " binder=" + (b != null));
            return b;
        } catch (Throwable t) {
            Log.e(TAG, "tryParcel failed", t);
            return null;
        } finally {
            p.recycle();
        }
    }

    private static IBinder tryScan(Surface surface) {
        Parcel p = Parcel.obtain();
        try {
            surface.writeToParcel(p, 0);
            IBinder b = readStrongBinderAt(p, SURFACE_PRODUCER_OFFSET);
            if (b != null) {
                Log.d(TAG, "tryScan: hit at fixed offset=" + SURFACE_PRODUCER_OFFSET);
                return b;
            }
            int size = p.dataSize();
            for (int off = 0; off < size; off += 4) {
                b = readStrongBinderAt(p, off);
                if (b != null) {
                    Log.d(TAG, "tryScan: hit at offset=" + off);
                    return b;
                }
            }
            Log.d(TAG, "tryScan: no binder in " + size + "B parcel");
            return null;
        } catch (Throwable t) {
            Log.e(TAG, "tryScan failed", t);
            return null;
        } finally {
            p.recycle();
        }
    }

    private static IBinder readStrongBinderAt(Parcel p, int offset) {
        try {
            p.setDataPosition(offset);
            return p.readStrongBinder();
        } catch (Throwable t) {
            return null;
        }
    }

    /** Escreve string como cstring: bytes + NUL, alinhado em palavras de 4 bytes. */
    private static void writeCString(Parcel p, String s) {
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        int len = ((raw.length + 1 + 3) / 4) * 4;
        byte[] buf = new byte[len];
        System.arraycopy(raw, 0, buf, 0, raw.length);
        for (int i = 0; i < len; i += 4) {
            p.writeInt((buf[i] & 0xFF)
                    | ((buf[i + 1] & 0xFF) << 8)
                    | ((buf[i + 2] & 0xFF) << 16)
                    | ((buf[i + 3] & 0xFF) << 24));
        }
    }
}
