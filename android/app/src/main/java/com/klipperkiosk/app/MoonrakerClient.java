package com.klipperkiosk.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Lightweight zero-dependency Moonraker HTTP REST client.
 * Works through Mainsail/Fluidd reverse proxy on port 80 or directly on port 7125.
 */
public final class MoonrakerClient {
    private static final int POLL_TIMEOUT_MS = 3500;
    private static final int CMD_READ_TIMEOUT_MS = 60000;

    public static final class PrinterStatus {
        public boolean connected = false;
        public String errorMessage = "";
        public String klippyState = "unknown";
        public String klippyMessage = "";
        public double extruderTemp = 0;
        public double extruderTarget = 0;
        public double bedTemp = 0;
        public double bedTarget = 0;
        public double posX = 0;
        public double posY = 0;
        public double posZ = 0;
        public String homedAxes = "";
        public String printState = "standby";
        public String filename = "";
        public double progress = 0;
        public double printDuration = 0;
        public double fanSpeed = 0;
    }

    public static final class GcodeFile {
        public final String path;
        public final long size;
        public final double modified;

        public GcodeFile(String path, long size, double modified) {
            this.path = path;
            this.size = size;
            this.modified = modified;
        }
    }

    private MoonrakerClient() {}

    public static String normalizeBaseUrl(String resolvedUrl) {
        if (resolvedUrl == null) return "";
        String base = resolvedUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    public static PrinterStatus fetchStatus(String baseUrl) {
        PrinterStatus s = new PrinterStatus();
        String query = "/printer/objects/query?extruder&heater_bed&toolhead&print_stats&virtual_sdcard&fan&webhooks";
        try {
            String raw = httpRequest("GET", baseUrl + query, null, POLL_TIMEOUT_MS);
            JSONObject root = new JSONObject(raw);
            JSONObject status = root.getJSONObject("result").getJSONObject("status");

            s.connected = true;

            JSONObject webhooks = status.optJSONObject("webhooks");
            if (webhooks != null) {
                s.klippyState = webhooks.optString("state", "unknown");
                s.klippyMessage = webhooks.optString("state_message", "");
            }

            JSONObject ext = status.optJSONObject("extruder");
            if (ext != null) {
                s.extruderTemp = ext.optDouble("temperature", 0);
                s.extruderTarget = ext.optDouble("target", 0);
            }

            JSONObject bed = status.optJSONObject("heater_bed");
            if (bed != null) {
                s.bedTemp = bed.optDouble("temperature", 0);
                s.bedTarget = bed.optDouble("target", 0);
            }

            JSONObject th = status.optJSONObject("toolhead");
            if (th != null) {
                s.homedAxes = th.optString("homed_axes", "");
                JSONArray pos = th.optJSONArray("position");
                if (pos != null && pos.length() >= 3) {
                    s.posX = pos.optDouble(0, 0);
                    s.posY = pos.optDouble(1, 0);
                    s.posZ = pos.optDouble(2, 0);
                }
            }

            JSONObject ps = status.optJSONObject("print_stats");
            if (ps != null) {
                s.printState = ps.optString("state", "standby");
                s.filename = ps.optString("filename", "");
                s.printDuration = ps.optDouble("print_duration", 0);
            }

            JSONObject sd = status.optJSONObject("virtual_sdcard");
            if (sd != null) {
                s.progress = sd.optDouble("progress", 0);
            }

            JSONObject fan = status.optJSONObject("fan");
            if (fan != null) {
                s.fanSpeed = fan.optDouble("speed", 0);
            }
        } catch (Exception e) {
            s.connected = false;
            s.errorMessage = e.getMessage() != null ? e.getMessage() : "Connection failed";
        }
        return s;
    }

    public static void sendGcode(String baseUrl, String script) throws Exception {
        JSONObject payload = new JSONObject();
        payload.put("script", script);
        httpRequest("POST", baseUrl + "/printer/gcode/script", payload.toString(), CMD_READ_TIMEOUT_MS);
    }

    public static void postAction(String baseUrl, String endpoint) throws Exception {
        httpRequest("POST", baseUrl + endpoint, "{}", 15000);
    }

    public static void startPrint(String baseUrl, String filename) throws Exception {
        JSONObject payload = new JSONObject();
        payload.put("filename", filename);
        httpRequest("POST", baseUrl + "/printer/print/start", payload.toString(), 15000);
    }

    public static List<GcodeFile> listGcodeFiles(String baseUrl) throws Exception {
        String raw = httpRequest("GET", baseUrl + "/server/files/list?root=gcodes", null, POLL_TIMEOUT_MS);
        JSONArray arr = new JSONObject(raw).getJSONArray("result");
        List<GcodeFile> files = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.getJSONObject(i);
            files.add(new GcodeFile(
                obj.optString("path", ""),
                obj.optLong("size", 0),
                obj.optDouble("modified", 0)
            ));
        }
        Collections.sort(files, (a, b) -> Double.compare(b.modified, a.modified));
        return files;
    }

    public static List<String> listMacros(String baseUrl) throws Exception {
        String raw = httpRequest("GET", baseUrl + "/printer/objects/list", null, POLL_TIMEOUT_MS);
        JSONArray arr = new JSONObject(raw).getJSONObject("result").getJSONArray("objects");
        List<String> macros = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            String obj = arr.getString(i);
            if (obj.startsWith("gcode_macro ")) {
                String name = obj.substring("gcode_macro ".length()).trim();
                if (!name.startsWith("_")) {
                    macros.add(name);
                }
            }
        }
        Collections.sort(macros, String.CASE_INSENSITIVE_ORDER);
        return macros;
    }

    public static List<String> fetchConsoleLines(String baseUrl, int count) throws Exception {
        String raw = httpRequest("GET", baseUrl + "/server/gcode_store?count=" + count, null, POLL_TIMEOUT_MS);
        JSONArray arr = new JSONObject(raw).getJSONObject("result").getJSONArray("gcode_store");
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject entry = arr.getJSONObject(i);
            String msg = entry.optString("message", "").trim();
            if (!msg.isEmpty()) {
                lines.add(msg);
            }
        }
        return lines;
    }

    public static String resolveSnapshotUrl(String baseUrl) {
        try {
            String raw = httpRequest("GET", baseUrl + "/server/webcams/list", null, POLL_TIMEOUT_MS);
            JSONArray webcams = new JSONObject(raw).getJSONObject("result").optJSONArray("webcams");
            if (webcams != null && webcams.length() > 0) {
                String snap = webcams.getJSONObject(0).optString("snapshot_url", "").trim();
                if (!snap.isEmpty()) {
                    if (snap.startsWith("http://") || snap.startsWith("https://")) {
                        return snap;
                    }
                    return baseUrl + (snap.startsWith("/") ? snap : "/" + snap);
                }
            }
        } catch (Exception ignored) {
        }
        return baseUrl + "/webcam/?action=snapshot";
    }

    public static Bitmap fetchSnapshot(String snapshotUrl) {
        HttpURLConnection conn = null;
        try {
            String sep = snapshotUrl.contains("?") ? "&" : "?";
            URL url = new URL(snapshotUrl + sep + "_t=" + System.currentTimeMillis());
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(POLL_TIMEOUT_MS);
            conn.setReadTimeout(POLL_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() == 200) {
                try (InputStream is = conn.getInputStream()) {
                    return BitmapFactory.decodeStream(is);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static String httpRequest(String method, String urlStr, String jsonBody, int readTimeoutMs)
        throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(POLL_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Accept", "application/json");
            if ("POST".equals(method)) {
                byte[] bodyBytes = (jsonBody != null ? jsonBody : "{}").getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bodyBytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bodyBytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }
            }
            if (code < 200 || code >= 400) {
                String detail = parseMoonrakerError(sb.toString());
                throw new IllegalStateException(detail != null ? detail : ("HTTP " + code));
            }
            return sb.toString();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String parseMoonrakerError(String raw) {
        try {
            JSONObject obj = new JSONObject(raw);
            JSONObject err = obj.optJSONObject("error");
            if (err != null && err.has("message")) {
                return err.getString("message");
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
