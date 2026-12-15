package io.github.gohoski.notpipe.api;

import java.io.IOException;

/** Backend capable of resolving an audio-only stream (M4A/AAC preferred for old devices). */
public interface AudioStream {
    AudioInfo getAudioInfo(String id, int timeout) throws IOException;
}
