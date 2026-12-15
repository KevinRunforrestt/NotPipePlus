package io.github.gohoski.notpipe.util;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;

import cc.nnproject.json.JSON;
import cc.nnproject.json.JSONObject;
import io.github.gohoski.notpipe.http.HttpClient;
import io.github.gohoski.notpipe.http.HttpRequest;

/** Fetches the community dislike count from Return YouTube Dislike. */
public final class ReturnYouTubeDislike {
    private ReturnYouTubeDislike() {}

    /** Returns the dislike count, or -1 when the service is unreachable or has no data for this video. */
    public static long fetchDislikes(String videoId, int timeout) {
        if (videoId == null || videoId.length() == 0) return -1;
        String encoded;
        try {
            encoded = URLEncoder.encode(videoId, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            encoded = videoId;
        }
        // Plain http first: Gingerbread's TLS stack cannot negotiate the modern endpoints reliably.
        // The fallback to https keeps the feature working if http is ever disabled.
        String[] bases = new String[] { "http://returnyoutubedislikeapi.com", "https://returnyoutubedislikeapi.com" };
        for (int i = 0; i < bases.length; i++) {
            try {
                HttpRequest req = new HttpRequest(bases[i], "/votes?videoId=" + encoded);
                String body = HttpClient.executeToString(req, timeout);
                JSONObject json = JSON.getObject(body);
                if (json.getBoolean("deleted", false)) return -1;
                long dislikes = json.getLong("dislikes", -1);
                if (dislikes >= 0) return dislikes;
            } catch (Throwable ignored) {
                // try the next scheme
            }
        }
        return -1;
    }
}
