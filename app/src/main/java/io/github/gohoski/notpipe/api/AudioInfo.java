package io.github.gohoski.notpipe.api;

/** Resolved audio-only stream: direct URL plus the best file extension for the device. */
public class AudioInfo {
    public final String url;
    public final String extension;
    public final String mimeType;

    public AudioInfo(String url, String extension, String mimeType) {
        this.url = url;
        this.extension = (extension == null || extension.length() == 0) ? "m4a" : extension;
        this.mimeType = mimeType;
    }

    /** Picks the file extension for an audio stream from its container and MIME type. */
    public static String extensionFor(boolean mp4, String mimeType, String format, String fallback) {
        if (mp4) return "m4a";
        String mime = mimeType == null ? "" : mimeType.toLowerCase();
        String fmt = format == null ? "" : format.toLowerCase();
        if (fmt.indexOf("m4a") != -1) return "m4a";
        if (fmt.indexOf("mp3") != -1 || mime.indexOf("mpeg") != -1) return "mp3";
        if (fmt.indexOf("webm") != -1 || mime.indexOf("webm") != -1) return "webm";
        return fallback;
    }
}
