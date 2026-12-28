package com.hyarto.animit.remote;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;

final class SrClient {
    static final String DEFAULT_SR_URL = "http://192.168.124.18:18085";

    interface HealthCallback {
        void onResult(boolean ok, String summary);
    }

    static String normUrl(String raw) {
        if (raw == null) return DEFAULT_SR_URL;
        String u = raw.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.isEmpty()) return DEFAULT_SR_URL;
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        return u;
    }

    static byte[] upscale2xSync(String srBaseUrl, File srcFile) {
        if (srcFile == null || !srcFile.isFile()) return null;
        HttpURLConnection conn = null;
        try {
            byte[] srcBytes = readFileBytes(srcFile);
            if (srcBytes == null || srcBytes.length < 64) return null;
            String ep = normUrl(srBaseUrl) + "/upscale?format=png";
            conn = (HttpURLConnection) new URL(ep).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(45000);
            conn.setFixedLengthStreamingMode(srcBytes.length);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(srcBytes);
            }
            int code = conn.getResponseCode();
            if (code != 200) return null;
            byte[] outBytes = readStreamBytes(conn.getInputStream());
            if (outBytes == null || outBytes.length < 4096) return null;
            if ((outBytes[0] & 0xFF) != 0x89 || outBytes[1] != 0x50 || outBytes[2] != 0x4E || outBytes[3] != 0x47) {
                return null;
            }
            return outBytes;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static void checkHealthAsync(String srBaseUrl, HealthCallback cb) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                String ep = normUrl(srBaseUrl) + "/health";
                conn = (HttpURLConnection) new URL(ep).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(4000);
                int code = conn.getResponseCode();
                if (code == 200) {
                    byte[] b = readStreamBytes(conn.getInputStream());
                    String s = b != null ? new String(b, "UTF-8") : "";
                    String model = extractJsonStr(s, "model");
                    String temp = extractJsonNum(s, "temp_max_c");
                    String avg = extractJsonNum(s, "avg_total_ms");
                    String label = (model != null && !model.isEmpty()) ? model : "KF-SR";
                    String msg = "\u2713 " + label + " \u5728\u7ebf" + (temp != null ? (" \u00b7 " + temp + "\u00b0C") : "")
                            + (avg != null && !avg.equals("0.0") ? (" \u00b7 " + avg + "ms") : "");
                    cb.onResult(true, msg);
                } else {
                    cb.onResult(false, "HTTP " + code);
                }
            } catch (Exception e) {
                cb.onResult(false, "\u79bb\u7ebf/\u672a\u8fde\u4e0a (" + e.getClass().getSimpleName() + ")");
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private static String extractJsonStr(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return null;
        int c = json.indexOf(':', i);
        if (c < 0) return null;
        int q1 = json.indexOf('"', c + 1);
        if (q1 < 0) return null;
        int q2 = json.indexOf('"', q1 + 1);
        return q2 > q1 ? json.substring(q1 + 1, q2) : null;
    }

    private static String extractJsonNum(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return null;
        int c = json.indexOf(':', i);
        if (c < 0) return null;
        int j = c + 1;
        while (j < json.length() && (json.charAt(j) == ' ' || json.charAt(j) == '\t')) j++;
        int k = j;
        while (k < json.length() && ((json.charAt(k) >= '0' && json.charAt(k) <= '9') || json.charAt(k) == '.' || json.charAt(k) == '-')) k++;
        return k > j ? json.substring(j, k) : null;
    }

    private static byte[] readFileBytes(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readStreamBytes(in);
        }
    }

    private static byte[] readStreamBytes(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(65536);
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }
}
