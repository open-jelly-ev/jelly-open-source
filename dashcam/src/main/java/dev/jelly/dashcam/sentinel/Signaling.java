package dev.jelly.dashcam.sentinel;

import android.util.Log;

import org.json.JSONObject;
import org.webrtc.IceCandidate;
import org.webrtc.SessionDescription;

import java.io.IOException;

/**
 * Troca de SDP/ICE via RTDB, no layout:
 *
 *   cars/{carId}/calls/{callId}/offer      = {type, sdp}      (escrito pelo celular)
 *   cars/{carId}/calls/{callId}/answer     = {type, sdp}      (escrito pelo carro)
 *   cars/{carId}/calls/{callId}/ice/{car,phone}/{pushId} = candidato ICE
 *
 * A convenção é o padrão dos exemplos WebRTC+Firebase: caller = celular
 * (cria a offer), callee = carro (cria a answer).
 */
public final class Signaling {
    private static final String TAG = "Signaling";

    private final RtdbClient rtdb;
    private final String carId;
    private final String callId;

    public Signaling(RtdbClient rtdb, String carId, String callId) {
        this.rtdb = rtdb;
        this.carId = carId;
        this.callId = callId;
    }

    public String callId() {
        return callId;
    }

    private String callPath() {
        return "cars/" + carId + "/calls/" + callId;
    }

    /** Lê a offer escrita pelo celular. Null se ainda não existe. */
    public SessionDescription readOffer() throws IOException {
        String raw = rtdb.get(callPath() + "/offer");
        if (raw == null || "null".equals(raw)) {
            return null;
        }
        try {
            JSONObject o = new JSONObject(raw);
            return new SessionDescription(
                    SessionDescription.Type.fromCanonicalForm(o.getString("type")),
                    o.getString("sdp"));
        } catch (Exception e) {
            throw new IOException("offer inválida: " + raw, e);
        }
    }

    public void writeAnswer(SessionDescription answer) throws IOException {
        JSONObject o = new JSONObject();
        try {
            o.put("type", answer.type.canonicalForm());
            o.put("sdp", answer.description);
            o.put("ts", System.currentTimeMillis());
        } catch (Exception e) {
            throw new IOException("json answer", e);
        }
        rtdb.put(callPath() + "/answer", o.toString());
    }

    /** Empurra um candidato local; side = "car" ou "phone". */
    public void pushIce(String side, IceCandidate c) {
        try {
            JSONObject o = new JSONObject();
            o.put("candidate", c.sdp);
            o.put("sdpMid", c.sdpMid);
            o.put("sdpMLineIndex", c.sdpMLineIndex);
            rtdb.post(callPath() + "/ice/" + side, o.toString());
        } catch (Exception e) {
            Log.w(TAG, "pushIce " + side + ": " + e.getMessage());
        }
    }

    /** Marca a chamada como ativa; usado pelo celular como "conectei". */
    public void markConnected() {
        try {
            rtdb.patch(callPath(), "{\"connected\":" + System.currentTimeMillis() + "}");
        } catch (IOException e) {
            Log.w(TAG, "markConnected: " + e.getMessage());
        }
    }

    public void destroy() {
        try {
            rtdb.delete(callPath());
        } catch (Throwable t) {
            Log.w(TAG, "destroy: " + t.getMessage());
        }
    }
}
