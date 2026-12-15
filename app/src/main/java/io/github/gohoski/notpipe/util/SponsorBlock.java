package io.github.gohoski.notpipe.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import cc.nnproject.json.JSON;
import cc.nnproject.json.JSONArray;
import cc.nnproject.json.JSONException;
import cc.nnproject.json.JSONObject;
import io.github.gohoski.notpipe.http.HttpClient;

/** SponsorBlock API client and segment model. */
public final class SponsorBlock {
    public static class Segment {
        public final long startMs;
        public final long endMs;
        public final String category;
        public final String actionType;

        Segment(long startMs, long endMs, String category, String actionType) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.category = category == null ? "" : category;
            this.actionType = actionType == null ? "skip" : actionType;
        }
    }

    private SponsorBlock() {}

    /**
     * Fetches segments from the official SponsorBlock API first (HTTPS, modern devices) and falls back to the
     * configured Piped instances over HTTP when direct HTTPS fails (Android 2.3 has no TLS 1.2/ECDSA support).
     * {@code pipedInstances} entries may be "apiUrl,proxyUrl" pairs from the app config.
     */
    public static List<Segment> fetchSegments(String videoId, int timeout, List<String> categories, List<String> pipedInstances) {
        List<Segment> result = new ArrayList<Segment>();
        if (videoId == null || videoId.length() == 0) return result;
        if (categories == null || categories.isEmpty()) return result;
        String encodedId;
        try {
            encodedId = URLEncoder.encode(videoId, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            encodedId = videoId;
        }
        String categoriesJson = "[\"" + joinCategories(categories) + "\"]";
        String encodedCategories;
        try {
            encodedCategories = URLEncoder.encode(categoriesJson, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            encodedCategories = "%5B%22sponsor%22%2C%22selfpromo%22%2C%22interaction%22%2C%22intro%22%2C%22outro%22%2C%22music_offtopic%22%2C%22preview%22%2C%22filler%22%5D";
        }
        String path = "/api/skipSegments?videoID=" + encodedId + "&categories=" + encodedCategories;
        String body = null;
        boolean resolved = false;
        try {
            body = fetchBody("https://sponsor.ajay.app" + path, timeout);
            if (body != null) {
                resolved = true;
            }
        } catch (Throwable ignored) {
            // ancient TLS stacks (Android 2.3) cannot reach Cloudflare; use the Piped fallback below
        }
        if (!resolved && pipedInstances != null) {
            for (int i = 0; i < pipedInstances.size(); i++) {
                String entry = pipedInstances.get(i);
                if (entry == null) continue;
                int comma = entry.indexOf(',');
                String base = (comma >= 0 ? entry.substring(0, comma) : entry).trim();
                if (base.length() == 0) continue;
                while (base.endsWith("/")) {
                    base = base.substring(0, base.length() - 1);
                }
                try {
                    String pipedBody = fetchBody(base + "/sponsors/" + encodedId + "?category=" + encodedCategories, timeout);
                    if (pipedBody == null) continue;
                    String trimmed = pipedBody.trim();
                    if (trimmed.length() == 0) continue;
                    if (trimmed.charAt(0) == '{') {
                        JSONObject obj = JSON.getObject(trimmed);
                        if (obj != null && obj.has("error")) {
                            continue;
                        }
                    }
                    body = trimmed;
                    resolved = true;
                    break;
                } catch (Throwable ignored) {
                    // try the next configured Piped instance
                }
            }
        }
        if (!resolved || body == null) {
            return result;
        }
        parseBody(body, result);
        Collections.sort(result, new Comparator<Segment>() {
            public int compare(Segment a, Segment b) {
                if (a.startMs < b.startMs) return -1;
                if (a.startMs > b.startMs) return 1;
                return 0;
            }
        });
        return mergeOverlapping(result);
    }

    /** Collapses overlapping/duplicate submissions into a single range so they are skipped once. */
    private static List<Segment> mergeOverlapping(List<Segment> sorted) {
        List<Segment> merged = new ArrayList<Segment>();
        for (int i = 0; i < sorted.size(); i++) {
            Segment current = sorted.get(i);
            if (merged.isEmpty()) {
                merged.add(current);
                continue;
            }
            Segment last = merged.get(merged.size() - 1);
            if (current.startMs <= last.endMs) {
                if (current.endMs > last.endMs) {
                    merged.set(merged.size() - 1, new Segment(last.startMs, current.endMs, last.category, last.actionType));
                }
            } else {
                merged.add(current);
            }
        }
        return merged;
    }

    private static String joinCategories(List<String> categories) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < categories.size(); i++) {
            if (i > 0) sb.append("\",\"");
            sb.append(categories.get(i));
        }
        return sb.toString();
    }

    /** Parses every response shape: official array, grouped arrays and Piped's {segments:[...]} object. */
    private static void parseBody(String body, List<Segment> out) {
        String trimmed = body.trim();
        if (trimmed.length() == 0) return;
        try {
            char first = trimmed.charAt(0);
            if (first == '[') {
                parseSegments(JSON.getArray(trimmed), out);
            } else if (first == '{') {
                JSONObject obj = JSON.getObject(trimmed);
                if (obj != null) parseSegmentObject(obj, out);
            }
        } catch (Exception ignored) {
        }
    }

    /** Parses the flat or grouped SponsorBlock response. */
    private static void parseSegments(JSONArray arr, List<Segment> out) {
        if (arr == null) return;
        for (int i = 0; i < arr.size(); i++) {
            try {
                parseSegmentObject(arr.getObject(i), out);
            } catch (JSONException ignored) {
                // skip malformed entry
            }
        }
    }

    private static void parseSegmentObject(JSONObject obj, List<Segment> out) throws JSONException {
        if (obj == null) return;
        if (obj.has("segments")) {
            parseSegments(obj.getArray("segments"), out);
            return;
        }
        if (!obj.has("segment")) return;
        String actionType = obj.getString("actionType", "skip");
        if (!"skip".equals(actionType)) return; // muting/full-video markers are not handled as skips
        JSONArray seg = obj.getArray("segment");
        if (seg == null || seg.size() < 2) return;
        long start = (long) (seg.getDouble(0) * 1000.0);
        long end = (long) (seg.getDouble(1) * 1000.0);
        if (end <= start) return;
        String category = obj.getString("category", "");
        out.add(new Segment(start, end, category, actionType));
    }

    /** GETs a JSON body following redirects manually (308 support is missing on old Android versions). */
    private static String fetchBody(String urlString, int timeout) throws IOException {
        String current = urlString;
        for (int hop = 0; hop < 4; hop++) {
            HttpURLConnection conn = null;
            InputStream in = null;
            try {
                URL url = new URL(current);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(false);
                int connectTimeout = timeout > 0 && timeout < 10000 ? timeout : 10000;
                conn.setConnectTimeout(connectTimeout);
                conn.setReadTimeout(timeout);
                conn.setRequestProperty("User-Agent", HttpClient.USER_AGENT);
                conn.setRequestProperty("Accept", "application/json");
                int status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.length() == 0) return null;
                    if (loc.startsWith("/")) {
                        loc = url.getProtocol() + "://" + url.getAuthority() + loc;
                    } else if (loc.startsWith("//")) {
                        loc = url.getProtocol() + ":" + loc;
                    }
                    current = loc;
                    continue;
                }
                if (status == 404) return ""; // no segments for this video (do not fall back)
                if (status < 200 || status >= 300) throw new IOException("SponsorBlock HTTP " + status);
                in = conn.getInputStream();
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] data = new byte[4096];
                int n;
                while ((n = in.read(data)) != -1) {
                    buffer.write(data, 0, n);
                }
                return new String(buffer.toByteArray(), "UTF-8");
            } finally {
                if (in != null) {
                    try { in.close(); } catch (IOException ignored) {}
                }
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }
}
