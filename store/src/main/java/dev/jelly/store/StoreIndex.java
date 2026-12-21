package dev.jelly.store;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class StoreIndex {

    public static final String INDEX_URL = LocalConfig.STORE_INDEX_URL;

    public static final class Version {
        public String versionName;
        public int versionCode;
        public String apk;
        public long sizeBytes;
        public String sha256;
        public String publishedAt;
    }

    public static final class App {
        public String pkg;
        public String name;
        public Version latest;
        public final List<Version> versions = new ArrayList<>();
    }

    public String baseUrl;
    public final List<App> apps = new ArrayList<>();

    public static StoreIndex fetch() throws IOException, JSONException {
        HttpURLConnection c = (HttpURLConnection) new URL(INDEX_URL).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(10_000);
        c.setUseCaches(false);
        try {
            if (c.getResponseCode() != 200)
                throw new IOException("HTTP " + c.getResponseCode());
            return parse(readAll(c.getInputStream()));
        } finally {
            c.disconnect();
        }
    }

    static StoreIndex parse(String json) throws JSONException {
        StoreIndex idx = new StoreIndex();
        JSONObject root = new JSONObject(json);
        idx.baseUrl = root.optString("baseUrl");
        JSONArray apps = root.optJSONArray("apps");
        if (apps == null) return idx;
        for (int i = 0; i < apps.length(); i++) {
            JSONObject a = apps.getJSONObject(i);
            App app = new App();
            app.pkg = a.optString("package");
            app.name = a.optString("name", app.pkg);

            JSONArray versions = a.optJSONArray("versions");
            if (versions != null) {
                for (int j = 0; j < versions.length(); j++)
                    app.versions.add(parseVersion(versions.getJSONObject(j)));
            }
            // índice legado sem versions[]: latest vira a única entrada
            JSONObject latest = a.optJSONObject("latest");
            if (latest != null) app.latest = parseVersion(latest);
            if (app.versions.isEmpty() && app.latest != null)
                app.versions.add(app.latest);

            Collections.sort(app.versions, new Comparator<Version>() {
                @Override public int compare(Version x, Version y) {
                    return y.versionCode - x.versionCode;
                }
            });
            if (app.latest == null && !app.versions.isEmpty())
                app.latest = app.versions.get(0);
            if (app.latest == null) continue;
            idx.apps.add(app);
        }
        return idx;
    }

    private static Version parseVersion(JSONObject v) {
        Version ver = new Version();
        ver.versionName = v.optString("versionName");
        ver.versionCode = v.optInt("versionCode");
        ver.apk = v.optString("apk");
        ver.sizeBytes = v.optLong("sizeBytes");
        ver.sha256 = v.optString("sha256");
        ver.publishedAt = v.optString("publishedAt");
        return ver;
    }

    public String apkUrl(Version v) {
        return baseUrl + "/" + v.apk;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return bos.toString("UTF-8");
    }
}
