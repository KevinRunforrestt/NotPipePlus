notPipe+ 0.4.7

What's new:

    Added Spanish and Russian translations for playback speed
    Raised minimum supported Android version to 2.1 (API 7)

notPipe+ 0.4.6

What's new:

    App icon replaced with the new notPipe+ icon

notPipe+ 0.4.5

What's new:

    SponsorBlock auto-skip with per-category toggles in Settings (official API with Piped fallback)
    Return YouTube Dislike counts on the video screen
    Audio-only downloads with the best available quality (M4A when possible)
    Built-in player rewind/fast-forward buttons now seek ±10 seconds
    Redesigned Settings screen with clearer sections and compact controls
    1080p quality no longer shows the experimental warning
    More reliable download redirects and TLS negotiation
    Spanish and Russian translations for the new features

notPipe+ 0.4.4

What's new:

    Subtitles render YouTube-style: a near-opaque black box under the text
    (not a full-width band, square corners), white centered text,
    bottom-centered over the video
    The subtitles menu button now uses a speech-bubble icon instead of the
    incoherent pencil, tone-matched to the grey of the other menu icons
    Subtitle tracks served as TTML by some Piped proxies now parse too, so
    captions show up on those instances

notPipe+ 0.4.2.1

What's new:

    Cached videos now fall back to internal storage when no SD card is present
    New option to clear the video cache, and automatic cleanup of videos older than a day
    Faster and safer downloads: buffered writes and stricter cancellation of stale image loads
    Smoother lists: image loads are skipped when a recycled row shows the same video
    Tablet layout improvements: fixed-height grid rows and tab indicators that no longer clip
    The video screen layout was reorganized: the full-screen button sits next to the title
    Comment author and date no longer wrap awkwardly long names
    The instance list in Settings is collapsed behind a button to reduce clutter
    Full Spanish translation (English and Russian stay available)

notPipe+ 0.4.2

What's new:

    Implemented the TypeType API for metadata, all qualities and channels
    Added a video downloader with quality and instance selection, progress and download speed
    Renewed the share menu: copy link, download and share to apps
    Improved conversion: MPEG-4 270p/360p and H.263 288p profiles, no forced SD download
    Added an option to hide Shorts, with a duration threshold and separate toggles per feed
    Refined the main screen with YouTube-style tabs
    The search bar now scrolls with the content on phones
    Improved handling of YouTube blocks: automatic fallback to another instance
    Channel icons now resolve for @handles, and channels show popular videos too
    Improved memory usage: image loads are cancelled when rows recycle and avatars decode smaller
    The video box is restored after an external player and the playback position is kept while paused
    "Playing via" now updates live while instances are being tried
    Tapping a comment author now opens their channel
    Emoji are now stripped on Android <4.1 to avoid broken text
    Improved network reliability: automatic retry on dropped connections and safer downloads
