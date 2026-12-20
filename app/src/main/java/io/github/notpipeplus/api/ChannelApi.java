package io.github.notpipeplus.api;

import java.io.IOException;
import java.util.List;

import io.github.notpipeplus.data.VideoInfo;

/** Created by Gleb on 14.06.2026. */

public interface ChannelApi {
    /** Get channel videos with proper sorting. */
    List<VideoInfo> getChannelVideos(String id, int sort) throws IOException;
}
