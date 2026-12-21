package dev.jelly.dashcam.sentinel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.util.Log;

/**
 * Classifica a rede default do sistema: "wifi", "tbox" (Ethernet do TBox 4G)
 * ou "offline". Na IHU629G o 4G do carro chega como TRANSPORT_ETHERNET
 * (tbox0, ver docs/rede-tbox.md) — então WiFi vs Ethernet é exatamente
 * a distinção que a UI do celular precisa.
 */
public final class NetMonitor {
    private static final String TAG = "NetMonitor";

    public interface Listener {
        void onNet(String state); // "wifi" | "tbox" | "offline"
    }

    private final ConnectivityManager cm;
    private final Listener listener;
    private ConnectivityManager.NetworkCallback callback;
    private volatile String last = "offline";

    public NetMonitor(Context ctx, Listener listener) {
        this.cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.listener = listener;
    }

    public String current() {
        return last;
    }

    public void start() {
        callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                reclassify();
            }

            @Override
            public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                reclassify();
            }

            @Override
            public void onLost(Network n) {
                reclassify();
            }
        };
        cm.registerDefaultNetworkCallback(callback);
        reclassify();
    }

    public void stop() {
        if (callback != null) {
            try {
                cm.unregisterNetworkCallback(callback);
            } catch (Throwable t) {
                Log.w(TAG, "unregister: " + t.getMessage());
            }
            callback = null;
        }
    }

    private void reclassify() {
        String state = "offline";
        try {
            Network active = cm.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        state = "wifi";
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        state = "tbox";
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        state = "cellular"; // sem uso hoje (4G é do TBox), mas cobre o caso
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "reclassify: " + t.getMessage());
        }
        if (!state.equals(last)) {
            last = state;
            Log.i(TAG, "net: " + state);
            listener.onNet(state);
        }
    }
}
