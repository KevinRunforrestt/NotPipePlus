package io.github.notpipeplus.data;

import io.github.notpipeplus.Utils;

/** Created by Gleb on 04.09.2026. */

public class ChannelInfo {
    public final String id, title, thumbnail;
    public ChannelInfo(String id, String title, String thumbnail) {
        this.id = id;
        this.title = Utils.stripEmoji(title);
        this.thumbnail = thumbnail;
    }
}
