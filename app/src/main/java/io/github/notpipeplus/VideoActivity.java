package io.github.notpipeplus;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TabHost;
import android.widget.TabWidget;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.io.File;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.text.DateFormat;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import io.github.notpipeplus.api.AudioInfo;
import io.github.notpipeplus.api.AudioStream;
import io.github.notpipeplus.api.CommentsPage;
import io.github.notpipeplus.api.Codec;
import io.github.notpipeplus.api.Conversion;
import io.github.notpipeplus.api.Manager;
import io.github.notpipeplus.api.Metadata;
import io.github.notpipeplus.api.VideoStream;
import io.github.notpipeplus.config.Config;
import io.github.notpipeplus.config.ConfigManager;
import io.github.notpipeplus.data.Comment;
import io.github.notpipeplus.data.SubtitleTrack;
import io.github.notpipeplus.data.Video;
import io.github.notpipeplus.data.VideoInfo;
import io.github.notpipeplus.api.ContentUnavailableException;
import io.github.notpipeplus.http.HttpClient;
import io.github.notpipeplus.http.HttpRequest;
import io.github.notpipeplus.ui.AdapterLinearLayout;
import io.github.notpipeplus.ui.AspectRatioVideoView;
import io.github.notpipeplus.ui.ChannelIconRefreshable;
import io.github.notpipeplus.ui.CommentAdapter;
import io.github.notpipeplus.ui.VideoAdapter;
import io.github.notpipeplus.util.ChannelIconResolver;
import io.github.notpipeplus.util.ConnectivityMonitor;
import io.github.notpipeplus.util.ImageLoader;
import io.github.notpipeplus.util.ReturnYouTubeDislike;
import io.github.notpipeplus.util.SponsorBlock;
import io.github.notpipeplus.util.VttSubtitles;

public class VideoActivity extends Activity implements ConnectivityMonitor.Listener {
    String videoId;
    LinearLayout videoLayout;
    FrameLayout videoFrame;
    Context context;
    ImageView thumbnail, channelThumbnail, play;
    VideoView videoView;
    View relatedList, commentsList;
    ProgressBar relatedLoading, commentsLoading;
    ScrollView scrollView;
    View tabsScrollView;

    Video video;
    List<VideoInfo> relatedVideos = new ArrayList<VideoInfo>();
    List<Comment> comments = new ArrayList<Comment>();
    VideoAdapter relatedAdapter;
    CommentAdapter commentsAdapter;

    Metadata api;
    VideoStream videoStream;
    Config config;

    boolean relatedLoaded = false;
    boolean commentsLoaded = false;
    /** True while the tablet-only dummy tab exists (SDK 11+ tablets). */
    private boolean hasDummyTab = false;
    protected boolean isOpencore = NotPipe.SDK < 8; // OpenCORE (Android <2.2) playback bugs need workarounds

    // Comments pagination (NewPipe loads every page as you scroll).
    /** Absolute URL of the next comments page, or null when exhausted. */
    private String commentsMoreUrl = null;
    /** Backend tag of the instance that produced the current comments. */
    private int commentsBackend = Comment.BACKEND_INVIDIOUS;
    /** Single-flight guard of the next-page loader. */
    private boolean commentsMoreLoading = false;
    /** Tab tapped before the video data arrived; loaded once it does. */
    private String pendingTab = null;

    private LoadVideoTask loadVideoTask;
    private ResolveStreamTask resolveStreamTask;
    private DownloadVideoTask downloadVideoTask;
    private UserDownloadTask userDownloadTask;

    private static final int MAX_STREAM_RETRIES = 3;
    private int streamRetryCount = 0;
    private LoadCommentsTask loadCommentsTask;
    private LoadRelatedTask loadRelatedTask;
    private LoadMoreCommentsTask loadMoreCommentsTask;
    private LoadExtrasTask loadExtrasTask;
    private LoadSubtitlesTask loadSubtitlesTask;
    private LoadVttTask loadVttTask;
    private LoadRepliesTask loadRepliesTask;
    private boolean destroyed = false;

    // --- Player controls and SponsorBlock auto-skip ---
    private PlayerMediaController mediaController;
    private static final int SPONSOR_TICK_MS = 250;
    private static final int SPONSOR_SEEK_OFFSET_MS = 350;
    private List<SponsorBlock.Segment> sponsorSegments = new ArrayList<SponsorBlock.Segment>();
    private Handler sponsorHandler = new Handler();
    private long sponsorSuppressStart = -1;
    private long sponsorSuppressEnd = -1;
    private final Runnable sponsorTick = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            try {
                if (videoPrepared && videoView != null && playerIsPlaying()
                        && sponsorSegments != null && !sponsorSegments.isEmpty()) {
                    checkSponsorSkip(playerPosition());
                }
            } catch (Exception ignored) {
            }
            sponsorHandler.postDelayed(this, SPONSOR_TICK_MS);
        }
    };

    /** Platform MediaController that clears the SponsorBlock skip guard when the user touches its controls. */
    private class PlayerMediaController extends MediaController {
        PlayerMediaController(Context context) {
            super(context, true);
        }

        @Override
        public void show(int timeout) {
            super.show(timeout);
            // Gingerbread leaves unfocused buttons stale when the panel window is re-added; repaint the controls.
            invalidateAll(this);
            postDelayed(new Runnable() {
                @Override
                public void run() {
                    invalidateAll(PlayerMediaController.this);
                }
            }, 100);
        }

        private void invalidateAll(View v) {
            v.invalidate();
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    invalidateAll(g.getChildAt(i));
                }
            }
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                clearSponsorSuppression();
            }
            return super.dispatchTouchEvent(ev);
        }
    }

    // Retry Handler and Runnable to manage automated recovery on I/O errors (1, -1004)
    private Handler retryHandler = new Handler();
    private Runnable retryRunnable = null;

    // Restores the video box after handing playback to an external player,
    // since there is no internal onPrepared callback to bring it back
    private static final long EXTERNAL_PLAYER_RESTORE_DELAY = 3000;
    private Handler externalPlayerHandler = new Handler();
    private Runnable externalPlayerRestoreRunnable = new Runnable() {
        @Override
        public void run() {
            restoreVideoUI();
        }
    };

    private int videoPosition = 0;
    private boolean videoPlaying = false;
    private boolean videoPrepared = false;
    private String videoUrl = null;
    private boolean isUsingMetadataUrl = false;
    private boolean isTabletFullscreen = false;
    private boolean isFullscreenMode = false; // full-screen state active
    private boolean isVideoViewNeedsReload = true; // surface lost: reload on resume
    private String resolvedQuality = null;
    private boolean isActivityStopped = false;

    private int videoBufferTimeout = 60000;

    // --- Subtitles (WebVTT overlay on the VideoView) ---
    private VttSubtitles subtitles;
    private List<SubtitleTrack> subtitleTracks;
    private SubtitleTrack activeSubtitleTrack;
    private TextView subtitleView;
    private String lastSubtitleText;
    private Handler subtitleHandler = new Handler();
    private boolean subtitlesTaskRunning = false;
    private final Runnable subtitleTick = new Runnable() {
        @Override
        public void run() {
            if (subtitles == null || isActivityStopped) return;
            try {
                if (videoView != null && videoView.getVisibility() == View.VISIBLE && videoPlaying) {
                    String text = subtitles.getTextAt(playerPosition());
                    if (text == null && lastSubtitleText == null) {
                        // Nothing showing and nothing to hide: cheapest path.
                    } else if (text == null) {
                        lastSubtitleText = null;
                        if (subtitleView != null) subtitleView.setVisibility(View.GONE);
                    } else if (!text.equals(lastSubtitleText)) {
                        lastSubtitleText = text;
                        ensureSubtitleView();
                        subtitleView.setText(text);
                        subtitleView.setVisibility(View.VISIBLE);
                    }
                } else if (lastSubtitleText != null) {
                    lastSubtitleText = null;
                    if (subtitleView != null) subtitleView.setVisibility(View.GONE);
                }
            } catch (Throwable ignored) {
                // the player can be mid-release during a rotation
            }
            subtitleHandler.postDelayed(this, 300);
        }
    };

    private Handler systemUiHandler = new Handler();
    private Runnable hideSystemUiRunnable = new Runnable() {
        @Override
        public void run() {
            if (isTabletFullscreen || isFullscreenMode) {
                hideSystemUI();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_video);

        api = Manager.getInstance().getMetadata();
        config = ConfigManager.getInstance().getConfig();
        context = this;

        Intent intent = getIntent();
        Uri uri = intent.getData();
        if (uri == null) {
            videoId = intent.getStringExtra("ID");
        } else {
            videoId = uri.getHost().contains("youtube.com") ? uri.getQueryParameter("v") : uri.getLastPathSegment();
        }

        relatedAdapter = new VideoAdapter(this, R.layout.item_video, relatedVideos);
        // One shared fallback listener (notPipe 0.4 pattern): when a channel icon resolves in the background.
        relatedAdapter.setChannelIconResolveListener(iconRefreshListenerShared());

        commentsAdapter = new CommentAdapter(this, R.layout.item_comment, comments);
        commentsAdapter.setChannelIconResolveListener(iconRefreshListenerShared());
        commentsAdapter.setOnChannelClickListener(commentChannelClick());
        // NewPipe-style inline replies (see toggleCommentReplies)
        commentsAdapter.setOnRepliesToggleListener(new CommentAdapter.OnRepliesToggleListener() {
            public void onToggleReplies(Comment comment) {
                toggleCommentReplies(comment);
            }
        });

        setupViewReferences();
        setupAdapters();
        setupTabHost();
        // Hide the tabs panel until the main video loads
        View tabHost = findViewById(android.R.id.tabhost);
        if (tabHost != null) {
            tabHost.setVisibility(View.GONE);
        }

        // Apply orientation configuration
        if (isTablet()) {
            applyTabletLayout(getResources().getConfiguration().orientation);
        } else {
            View fsButton = findViewById(R.id.full_screen);
            if (fsButton != null) fsButton.setVisibility(View.GONE);
        }

        videoView.setVisibility(View.GONE);
        applyOpenCoreLayoutFix();
        setupClickListeners();
        setupScrollHandler();

        if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE && !isTablet()) {
            enterFullscreenMode();
        }

        if (VideoCache.hasValidMetadata(videoId)) {
            api = VideoCache.getMetadataInstance();
            onVideoDataLoaded(VideoCache.getVideo());
        } else {
            loadVideoTask = new LoadVideoTask();
            loadVideoTask.execute(videoId);
        }
    }

    private void handleVideoClick(int position) {
        Intent intent = new Intent(context, VideoActivity.class);
        intent.putExtra("ID", relatedVideos.get(position).id);
        context.startActivity(intent);
    }

    private int lastScrollY = -1;
    private int lastTabsScrollY = -1;
    private int lastListHeight = -1;
    private Handler scrollHandler = new Handler();
    private Runnable scrollCheckRunnable = new Runnable() {
        @Override
        public void run() {
            boolean shouldCheck = false;
            if (scrollView != null) {
                int currentScrollY = scrollView.getScrollY();
                if (currentScrollY != lastScrollY || lastScrollY == -1) {
                    lastScrollY = currentScrollY;
                    shouldCheck = true;
                }
            }
            if (tabsScrollView != null) {
                int currentTabsScrollY = tabsScrollView.getScrollY();
                if (currentTabsScrollY != lastTabsScrollY || lastTabsScrollY == -1) {
                    lastTabsScrollY = currentTabsScrollY;
                    shouldCheck = true;
                }
            }
            int currentListHeight = 0;
            TabHost tabHost = (TabHost) findViewById(android.R.id.tabhost);
            if (tabHost != null) {
                String currentTab = tabHost.getCurrentTabTag();
                View activeView = null;
                if ("related".equals(currentTab) && relatedLoaded) {
                    activeView = relatedList;
                } else if ("comments".equals(currentTab) && commentsLoaded) {
                    activeView = commentsList;
                }
                if (activeView != null) currentListHeight = activeView.getHeight();
            }
            if (currentListHeight != lastListHeight || lastListHeight == -1) {
                lastListHeight = currentListHeight;
                shouldCheck = true;
            }
            if (shouldCheck) checkVisibleItems();
            scrollHandler.postDelayed(this, 100);
        }
    };

    /** Loads the images of the rows currently on screen. */
    private void checkVisibleItems() {
        TabHost tabHost = (TabHost) findViewById(android.R.id.tabhost);
        if (tabHost == null) return;

        String currentTab = tabHost.getCurrentTabTag();
        View activeView = null;

        if ("related".equals(currentTab) && relatedLoaded) {
            activeView = relatedList;
        } else if ("comments".equals(currentTab) && commentsLoaded) {
            activeView = commentsList;
        }

        if (activeView instanceof AdapterLinearLayout) {
            AdapterLinearLayout activeList = (AdapterLinearLayout) activeView;
            if (activeList.getChildCount() == 0) return;

            // Outermost ScrollView ancestor: scroll_view in portrait, tabs_scroll_view in landscape.
            ScrollView activeScrollView = null;
            ViewParent parent = activeList.getParent();
            while (parent != null) {
                if (parent instanceof ScrollView) {
                    activeScrollView = (ScrollView) parent;
                }
                parent = parent.getParent();
            }

            if (activeScrollView == null || activeScrollView.getHeight() == 0) return;

            int visibleTop = activeScrollView.getScrollY();
            int visibleBottom = visibleTop + activeScrollView.getHeight();

            for (int i = 0; i < activeList.getChildCount(); i++) {
                View child = activeList.getChildAt(i);
                // Skip not-yet-laid-out children
                if (child == null || child.getHeight() == 0) continue;

                // child top relative to the active ScrollView
                int childTop = 0;
                View curr = child;
                while (curr != null && curr != activeScrollView) {
                    childTop += curr.getTop();
                    ViewParent currParent = curr.getParent();
                    if (currParent instanceof View) {
                        curr = (View) currParent;
                    } else {
                        curr = null;
                    }
                }

                int childBottom = childTop + child.getHeight();

                if (childBottom > visibleTop && childTop < visibleBottom) {
                    if ("related".equals(currentTab)) {
                        relatedAdapter.loadImagesForView(child);
                    } else {
                        commentsAdapter.loadImagesForView(child);
                        // The last row scrolled in: the next comments page loads (NewPipe's infinite comments).
                        if (i == activeList.getChildCount() - 1 && commentsLoaded
                                && commentsMoreUrl != null && !commentsMoreLoading) {
                            loadMoreComments();
                        }
                    }
                } else {
                    // Free native memory when items scroll off-screen
                    if ("related".equals(currentTab)) {
                        relatedAdapter.resetImageView(child);
                    } else {
                        commentsAdapter.resetImageView(child);
                    }
                }
            }
        }
    }

    private static final int POSITION_TRACK_INTERVAL = 5000;
    private Handler positionTrackHandler = new Handler();
    private Runnable positionTrackRunnable = new Runnable() {
        @Override
        public void run() {
            if (videoView != null && videoPrepared) {
                try {
                    int pos = playerPosition();
                    if (pos > 0) {
                        videoPosition = pos;
                    }
                } catch (Exception ignored) {}
            }
            positionTrackHandler.postDelayed(this, POSITION_TRACK_INTERVAL);
        }
    };

    private void startPositionTracking() {
        positionTrackHandler.removeCallbacks(positionTrackRunnable);
        positionTrackHandler.postDelayed(positionTrackRunnable, POSITION_TRACK_INTERVAL);
    }

    private void stopPositionTracking() {
        positionTrackHandler.removeCallbacks(positionTrackRunnable);
    }

    /** Buffer timeout matching the requested quality and video length. */
    private int getTimeoutForQuality(String quality) {
        if (video == null || "360".equals(quality)) {
            return 60000;
        } else {
            if (video.length < 1800) { // Shorter than 30 minutes
                return 180000;
            } else { // 30 minutes to 60 minutes
                return 360000;
            }
        }
    }
    private String determineQuality() {
        String quality = config.getPreferredQuality();
        if (quality == null) quality = "360";

        if (video == null) {
            videoBufferTimeout = 60000;
            return quality;
        }

        if (!"360".equals(quality)) {
            if (video.length > 3600) {
                quality = "360";
                Toast.makeText(context, R.string.long_360, Toast.LENGTH_LONG).show();
            }
        }

        videoBufferTimeout = getTimeoutForQuality(quality);
        return quality;
    }

    /** Shows the "Processing %sp..." label when playback starts. */
    private void updateProgressMessage(String quality) {
        TextView progressView = (TextView) findViewById(R.id.video_progress);
        if (progressView != null) {
            if (quality == null) quality = "360";
            if (config.isConvertVideos()) {
                progressView.setText(R.string.conv_long);
                progressView.setVisibility(View.VISIBLE);
            } else if (!"360".equals(quality)) {
                progressView.setText(getString(R.string.hq_long, quality));
                progressView.setVisibility(View.VISIBLE);
            } else {
                progressView.setVisibility(View.GONE);
            }
        }
    }

    private void resetVideo() {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cancelVideoTimeout();
        stopPositionTracking();
        stopSponsorTicker();
        releaseSpeedPlayer();
        currentPlayer = null;
        if (videoView != null) {
            videoView.stopPlayback();
            videoView.setVideoURI(null);
            videoView.setMediaController(null);
        }
        mediaController = null;
        clearSponsorSuppression();
        videoPlaying = false;
        videoPrepared = false;
        videoUrl = null;
    }

    /** Stores the current playback position so a restart can resume there. */
    private void rememberPosition() {
        if (videoView == null) return;
        try {
            if (videoPrepared) {
                int pos = playerPosition();
                if (pos > 0) videoPosition = pos;
            }
        } catch (Exception ignored) {}
    }

    /** Declares the source dead (except local files) and retries the stream. */
    private void handleStreamFailure(boolean keepInstance, String giveUpMessage) {
        resetVideo();
        boolean isOffline = !Utils.hasConnection(context);
        if (!keepInstance) {
            Object dead = isUsingMetadataUrl ? api : videoStream;
            if (dead != null && !isOffline) {
                Manager.getInstance().removeDeadInstance(dead);
            }
        }
        isUsingMetadataUrl = false;
        if (isOffline || streamRetryCount < MAX_STREAM_RETRIES) {
            if (!isOffline) streamRetryCount++;
            showVideoLoadingUI();
            resolveStreamTask = new ResolveStreamTask(null);
            resolveStreamTask.execute(videoId);
        } else {
            restoreVideoUI();
            Toast.makeText(context, giveUpMessage, Toast.LENGTH_SHORT).show();
        }
    }

    private void restoreVideoUI() {
        LinearLayout loading = (LinearLayout) findViewById(R.id.video_loading);
        if (loading != null) loading.setVisibility(View.GONE);
        if (play != null) play.setVisibility(View.VISIBLE);
        if (thumbnail != null) thumbnail.setVisibility(View.VISIBLE);
        TextView progressView = (TextView) findViewById(R.id.video_progress);
        if (progressView != null) progressView.setVisibility(View.GONE);
    }

    private void showVideoLoadingUI() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        View loading = findViewById(R.id.video_loading);
        if (loading != null) loading.setVisibility(View.VISIBLE);
        if (play != null) play.setVisibility(View.GONE);
        if (thumbnail != null) thumbnail.setVisibility(View.INVISIBLE); // INVISIBLE keeps the bounding box
    }

    private VideoStream selectVideoStream(String quality) {
        List<VideoStream> targetList = "360".equals(quality)
                ? Manager.getInstance().getVideoInstances()
                : Manager.getInstance().getHqInstances();

        // Reuse the Metadata instance as the stream source whenever possible,
        // since it already served this video and can avoid a redundant request
        VideoStream metadataStream = Manager.getInstance().resolveVideoStream(api);
        if (metadataStream != null && targetList.contains(metadataStream)) {
            return metadataStream;
        }

        if (config.isConvertVideos()) {
            List<Conversion> conversions = Manager.getInstance().getConversion();
            List<VideoStream> convInstances = new ArrayList<VideoStream>();
            for (int i = 0; i < targetList.size(); i++) {
                VideoStream vs = targetList.get(i);
                if (vs instanceof Conversion && conversions.contains(vs)) {
                    convInstances.add(vs);
                }
            }
            if (!convInstances.isEmpty()) {
                targetList = convInstances;
            }
        }

        if (!targetList.isEmpty()) {
            return targetList.get(new Random().nextInt(targetList.size()));
        }
        return null;
    }

    /** Only HQ-list instances (yt2009/YtApiLegacy) can serve 480p+; Piped/Invidious ignore the quality argument. */
    private boolean instanceServesQuality(VideoStream instance, String quality) {
        if (instance == null) return false;
        if (quality == null || "360".equals(quality)) return true;
        return Manager.getInstance().getHqInstances().contains(instance);
    }

    /** Re-picks the instance from the right pool when it cannot serve the quality. */
    private void ensureInstanceForQuality(String quality) {
        if (quality == null) quality = "360";
        if (instanceServesQuality(videoStream, quality)) return;
        videoStream = selectVideoStream(quality);
    }

    private void playVideo() {
        if (video == null) return;
        streamRetryCount = 0;
        showVideoLoadingUI();
        new Handler().post(new Runnable() {
            @Override
            public void run() {
                final String runQuality = resolvedQuality != null ? resolvedQuality : "360";
                updateProgressMessage(runQuality);
                if (VideoCache.hasValidStream(videoId, runQuality)) {
                    videoUrl = VideoCache.getStreamUrl();
                    videoStream = VideoCache.getVideoStreamInstance();
                    proceedPlay(videoUrl);
                    return;
                }
                if (config.isConvertVideos() || !"360".equals(runQuality) || video.videoUrl == null || video.videoUrl.length() == 0) {
                    isUsingMetadataUrl = false;
                    ensureInstanceForQuality(runQuality);
                    resolveStreamTask = new ResolveStreamTask(videoStream, runQuality);
                    resolveStreamTask.execute(videoId, runQuality);
                } else {
                    isUsingMetadataUrl = true;
                    videoUrl = video.videoUrl;
                    VideoCache.putStream(videoId, videoUrl, "360", null);
                    proceedPlay(videoUrl);
                }
            }
        });
    }

    private boolean hasSoftwareKeys() {
        if (NotPipe.SDK < 14) return false;
        try {
            // Physical Menu/Back keys mean no on-screen nav bar (Samsung tablet black-bar glitch fix).
            android.view.ViewConfiguration viewConfig = android.view.ViewConfiguration.get(this);
            boolean hasMenuKey = ((Boolean) viewConfig.getClass().getMethod("hasPermanentMenuKey").invoke(viewConfig)).booleanValue();
            boolean hasBackKey = android.view.KeyCharacterMap.deviceHasKey(android.view.KeyEvent.KEYCODE_BACK);
            return !hasMenuKey && !hasBackKey;
        } catch (Exception e) {
            return true;
        }
    }

    private void hideSystemUI() {
        try {
            View decorView = getWindow().getDecorView();
            if (NotPipe.SDK >= 14) {
                int flags = 1 | 4; // SYSTEM_UI_FLAG_LOW_PROFILE | SYSTEM_UI_FLAG_FULLSCREEN
                if (hasSoftwareKeys()) {
                    flags |= 2; // SYSTEM_UI_FLAG_HIDE_NAVIGATION
                }
                if (NotPipe.SDK >= 19) {
                    flags |= 4096; // SYSTEM_UI_FLAG_IMMERSIVE_STICKY (Better than standard IMMERSIVE)
                }
                decorView.getClass().getMethod("setSystemUiVisibility", int.class).invoke(decorView, flags);
            } else if (NotPipe.SDK >= 11) {
                decorView.getClass().getMethod("setSystemUiVisibility", int.class).invoke(decorView, 1);
            }
        } catch (Exception ignored) {}
    }

    private void showSystemUI() {
        try {
            View decorView = getWindow().getDecorView();
            if (NotPipe.SDK >= 11) {
                decorView.getClass().getMethod("setSystemUiVisibility", int.class).invoke(decorView, 0);
            }
        } catch (Exception ignored) {}
    }

    private void hideDummyTab() {
        // The dummy tab is only added on tablets running Android 3.0+ (see setupTabHost); elsewhere the first tab is a real one
        if (!isTablet() || NotPipe.SDK < 11) return;
        final TabHost tabHost = (TabHost) findViewById(android.R.id.tabhost);
        if (tabHost != null && tabHost.getTabWidget() != null && tabHost.getTabWidget().getChildCount() > 0) {
            tabHost.getTabWidget().post(new Runnable() {
                @Override
                public void run() {
                    View dummyTab = tabHost.getTabWidget().getChildAt(0);
                    dummyTab.setVisibility(View.GONE);
                    ViewGroup.LayoutParams params = dummyTab.getLayoutParams();
                    if (params != null) {
                        params.width = 0;
                        params.height = 0;
                        dummyTab.setLayoutParams(params);
                    }
                }
            });
        }
    }

    private void applyOpenCoreLayoutFix() {
        if (isOpencore && videoView != null) {
            videoView.setVisibility(View.VISIBLE);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.FILL_PARENT,
                    ViewGroup.LayoutParams.FILL_PARENT
            );
            params.gravity = android.view.Gravity.CENTER;
            videoView.setLayoutParams(params);
            videoView.requestLayout();
        }
    }

    private File getCachedVideoFile(String vId) {
        return VideoStorage.getVideoFile(this, vId);
    }

    private void updatePlaybackViaText(String host) {
        TextView playbackInfo = (TextView) findViewById(R.id.playback_info);
        if (playbackInfo != null) playbackInfo.setText(getString(R.string.playback_via, host));
    }

    private void attachVideoListeners() {
        videoView.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override
            public void onPrepared(final MediaPlayer mp) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        cancelVideoTimeout();
                        streamRetryCount = 0;
                        restoreVideoUI();
                        thumbnail.setVisibility(View.INVISIBLE);
                        play.setVisibility(View.GONE);

                        videoPrepared = true;
                        currentPlayer = mp; // handled by MediaPlayer.setPlaybackParams (API 23+)
                        if (sponsorSegments != null && !sponsorSegments.isEmpty()) {
                            startSponsorTicker();
                        }
                        if (videoPosition > 0) {
                            videoView.seekTo(videoPosition);
                        }

                        AspectRatioVideoView arvv = (AspectRatioVideoView) videoView;
                        arvv.setVideoDimensions(mp.getVideoWidth(), mp.getVideoHeight());

                        // Switch to SpeedPlayer since MediaPlayer cant handle speed
                        if (playbackSpeed != 1.0f && needsSpeedEngine()) {
                            final boolean startPlaying = videoPlaying;
                            final int startAt = videoPosition;
                            videoView.post(new Runnable() {
                                @Override
                                public void run() {
                                    enterSpeedEngine(startAt, startPlaying);
                                }
                            });
                            return;
                        }

                        mediaController = new PlayerMediaController(context);
                        videoView.setMediaController(mediaController);
                        // VideoView.setMediaController() re-anchors and inflates the platform buttons, so bind after it.
                        bindMediaControllerButtons(mediaController);

                        if (isOpencore) {
                            videoView.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    ((AspectRatioVideoView) videoView).forceLayoutUpdate();
                                    videoView.postDelayed(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (videoPlaying) {
                                                mp.start(); startPositionTracking();
                                            }
                                        }
                                    }, 200);
                                }
                            }, 100);
                        } else {
                            if (videoPlaying) {
                                mp.start(); startPositionTracking();
                            }
                        }
                        // Android 6.0+: native pitch-corrected speed
                        if (playbackSpeed != 1.0f && hasNativeSpeed()) {
                            applyPlaybackSpeed();
                        }
                    }
                });
            }
        });

        videoView.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mp) {
                cancelVideoTimeout();
                videoPlaying = false;
                videoPosition = 0;
                stopSponsorTicker();
                stopPositionTracking();
                if (mediaController != null && mediaController.isShowing()) {
                    mediaController.hide();
                }
                // Let the screen turn off again once playback has finished.
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        });

        videoView.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer mp, final int what, final int extra) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        cancelVideoTimeout();
                        if (what == 43 || what == -11) return; // Ignore certain framework bugs

                        // Error code indicates unsupported format
                        if (what == 1 && extra == -2147483648) {
                            resetVideo(); restoreVideoUI();
                            Toast.makeText(context, R.string.unsupported_format, Toast.LENGTH_LONG).show();
                            return;
                        }

                        // Local cached file?
                        boolean isLocalFile = false;
                        if (videoUrl != null && VideoStorage.isCachedVideoPath(context, videoUrl)) {
                            isLocalFile = true;
                        }

                        if (isLocalFile) {
                            // Corrupted download or aborted conversion: delete and retry.
                            try {
                                File cachedFile = getCachedVideoFile(videoId);
                                if (cachedFile.exists()) {
                                    cachedFile.delete();
                                }
                            } catch (Exception e) {
                                e.printStackTrace();
                            }
                            VideoCache.clearAll(); // forget the corrupted path
                            resetVideo();

                            showVideoLoadingUI();
                            resolveStreamTask = new ResolveStreamTask(null);
                            resolveStreamTask.execute(videoId);
                            return;
                        }

                        // Buffer drop on the network stream (MEDIA_ERROR_IO)
                        if (what == 1 && extra == -1004) {
                            final String savedUrl = videoUrl;
                            if (videoView != null) {
                                try {
                                    int pos = playerPosition();
                                    if (pos > 0) {
                                        videoPosition = pos;
                                    }
                                } catch (Exception e) { e.printStackTrace(); }
                            }
                            resetVideo();
                            videoUrl = savedUrl; // resetVideo() clears it

                            showVideoLoadingUI();

                            if (retryRunnable != null) {
                                retryHandler.removeCallbacks(retryRunnable);
                            }

                            retryRunnable = new Runnable() {
                                @Override
                                public void run() {
                                    if (isActivityStopped) {
                                        isVideoViewNeedsReload = true;
                                        return;
                                    }
                                    if (videoUrl != null) {
                                        applyOpenCoreLayoutFix();
                                        videoView.setVisibility(View.VISIBLE);
                                        attachVideoListeners();
                                        videoPlaying = true;
                                        loadVideoUri(videoUrl);
                                    } else {
                                        resolveStreamTask = new ResolveStreamTask(null);
                                        resolveStreamTask.execute(videoId);
                                    }
                                }
                            };
                            retryHandler.postDelayed(retryRunnable, 2999);
                            return;
                        }

                        handleStreamFailure(isLocalFile, getString(R.string.stream_failed_retries));
                    }
                });
                return true;
            }
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("videoId", videoId);

        // Save position and playing state
        if (videoView != null && videoPrepared) {
            try {
                rememberPosition();
                if (playerIsPlaying()) {
                    videoPlaying = true;
                }
            } catch (Exception ignored) {}
        }

        outState.putInt("videoPosition", videoPosition);
        outState.putBoolean("videoPlaying", videoPlaying);
        outState.putBoolean("videoPrepared", videoPrepared);
        outState.putBoolean("isUsingMetadataUrl", isUsingMetadataUrl);
        outState.putBoolean("isTabletFullscreen", isTabletFullscreen);
        outState.putBoolean("isFullscreenMode", isFullscreenMode);
        if (video != null) {
            outState.putString("videoUrl", videoUrl);
            outState.putString("title", video.title);
            outState.putString("channel", video.channel);
            outState.putString("channelThumbnail", video.channelThumbnail);
            outState.putString("thumbnail", video.thumbnail);
        }
    }

    /** Fetches Return YouTube Dislike and, when enabled, SponsorBlock segments for this video. */
    private void loadVideoExtras() {
        if (videoId == null || videoId.length() == 0) return;
        if (loadExtrasTask != null) loadExtrasTask.cancel(true);
        loadExtrasTask = new LoadExtrasTask();
        loadExtrasTask.execute(videoId);
    }

    private static class Extras {
        long dislikes = -1;
        List<SponsorBlock.Segment> segments = new ArrayList<SponsorBlock.Segment>();
        String videoId;
    }

    private class LoadExtrasTask extends AsyncTask<String, Void, Extras> {
        @Override
        protected Extras doInBackground(String... params) {
            Extras extras = new Extras();
            extras.videoId = params[0];
            if (isCancelled()) return extras;
            extras.dislikes = ReturnYouTubeDislike.fetchDislikes(params[0], 8000);
            if (isCancelled()) return extras;
            if (config.isSponsorBlockEnabled()) {
                extras.segments = SponsorBlock.fetchSegments(params[0], 8000, config.getSponsorBlockCategories(), config.getPipedInstances());
            }
            return extras;
        }

        @Override
        protected void onPostExecute(Extras extras) {
            if (extras == null || destroyed || isFinishing()) return;
            if (videoId == null || !videoId.equals(extras.videoId)) return;
            if (extras.dislikes >= 0) {
                Button dislikeButton = (Button) findViewById(R.id.dislike);
                if (dislikeButton != null) {
                    dislikeButton.setText(Utils.formatNumber(context, extras.dislikes));
                }
            }
            sponsorSegments = extras.segments != null
                    ? extras.segments : new ArrayList<SponsorBlock.Segment>();
            clearSponsorSuppression();
            if (!sponsorSegments.isEmpty() && videoPrepared && videoPlaying) {
                startSponsorTicker();
                try {
                    if (videoView != null) {
                        checkSponsorSkip(playerPosition());
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    @Override
    protected void onRestoreInstanceState(Bundle savedInstanceState) {
        super.onRestoreInstanceState(savedInstanceState);
        videoId = savedInstanceState.getString("videoId");
        videoPosition = savedInstanceState.getInt("videoPosition");
        videoPlaying = savedInstanceState.getBoolean("videoPlaying");
        videoPrepared = savedInstanceState.getBoolean("videoPrepared");
        isUsingMetadataUrl = savedInstanceState.getBoolean("isUsingMetadataUrl", false);
        videoUrl = savedInstanceState.getString("videoUrl");
        isTabletFullscreen = savedInstanceState.getBoolean("isTabletFullscreen", false);
        isFullscreenMode = savedInstanceState.getBoolean("isFullscreenMode", false);

        if (isFullscreenMode) {
            enterFullscreenMode();
        } else if (isTabletFullscreen && isTablet()) {
            enterFullscreenMode();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.getRepeatCount() == 0) {
            if (isFullscreenMode) {
                if (isTablet()) {
                    exitFullscreenMode();
                    return true;
                } else {
                    // Phone logic
                    int currentOrientation = getResources().getConfiguration().orientation;
                    if (currentOrientation == Configuration.ORIENTATION_LANDSCAPE) {
                        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                        return true;
                    } else {
                        exitFullscreenMode();
                        return true;
                    }
                }
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        super.onDestroy();
        systemUiHandler.removeCallbacks(hideSystemUiRunnable);
        scrollHandler.removeCallbacks(scrollCheckRunnable);
        subtitleHandler.removeCallbacks(subtitleTick);
        stopSponsorTicker();
        if (retryRunnable != null) {
            retryHandler.removeCallbacks(retryRunnable);
        }
        cancelVideoTimeout();
        stopPositionTracking();
        externalPlayerHandler.removeCallbacks(externalPlayerRestoreRunnable);
        releaseSpeedPlayer();
        releaseImageViews();

        // Cancel in-flight tasks
        if (loadVideoTask != null) loadVideoTask.cancel(true);
        if (resolveStreamTask != null) resolveStreamTask.cancel(true);
        if (downloadVideoTask != null) downloadVideoTask.cancel(true);
        if (userDownloadTask != null) userDownloadTask.cancel(true);
        if (loadCommentsTask != null) loadCommentsTask.cancel(true);
        if (loadRelatedTask != null) loadRelatedTask.cancel(true);
        if (loadMoreCommentsTask != null) loadMoreCommentsTask.cancel(true);
        if (loadExtrasTask != null) loadExtrasTask.cancel(true);
        if (loadSubtitlesTask != null) loadSubtitlesTask.cancel(true);
        if (loadVttTask != null) loadVttTask.cancel(true);
        if (loadRepliesTask != null) loadRepliesTask.cancel(true);
    }

    /** Detaches image views and cancels their pending loads so this activity can be collected after navigation. */
    private void releaseImageViews() {
        ImageLoader.releaseView(thumbnail);
        ImageLoader.releaseView(channelThumbnail);
        if (relatedList instanceof ViewGroup) {
            ViewGroup relatedViewGroup = (ViewGroup) relatedList;
            for (int i = 0; i < relatedViewGroup.getChildCount(); i++) {
                relatedAdapter.resetImageView(relatedViewGroup.getChildAt(i));
            }
        }
        if (commentsList instanceof ViewGroup) {
            ViewGroup commentsViewGroup = (ViewGroup) commentsList;
            for (int i = 0; i < commentsViewGroup.getChildCount(); i++) {
                commentsAdapter.resetImageView(commentsViewGroup.getChildAt(i));
            }
        }
    }

    /** Creates a shared fallback listener that reloads channel icons of visible rows in the currently active tab once. */
    private ChannelIconResolver.OnIconResolvedListener createChannelIconRefreshListener() {
        return new ChannelIconResolver.OnIconResolvedListener() {
            @Override
            public void onIconResolved(final String channelId, final String url) {
                if (url == null || url.length() == 0) return;
                // persist: heals the feed and subscriptions too
                Subscriptions.setAvatar(channelId, url);
                TabHost tabHost = (TabHost) findViewById(android.R.id.tabhost);
                if (tabHost == null) return;
                String currentTab = tabHost.getCurrentTabTag();
                if ("related".equals(currentTab)) {
                    refreshChannelIcons(relatedAdapter, relatedList, relatedLoaded, channelId);
                } else if ("comments".equals(currentTab)) {
                    refreshChannelIcons(commentsAdapter, commentsList, commentsLoaded, channelId);
                }
            }
        };
    }

    /** Reloads channel icons of all children of the given list that belong to the resolved channel. */
    private void refreshChannelIcons(ChannelIconRefreshable adapter, View listView, boolean loaded, String channelId) {
        if (!loaded || !(listView instanceof ViewGroup)) return;
        ViewGroup vg = (ViewGroup) listView;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View child = vg.getChildAt(i);
            if (child != null) {
                adapter.updateChannelIconForView(child, channelId);
            }
        }
    }

    /** ConnectivityMonitor: the network was down and is back. */
    public void onConnectionRestored() {
        if (isActivityStopped || isFinishing()) return;
        if (video != null) return; // metadata already on screen
        if (loadVideoTask != null
                && loadVideoTask.getStatus() != AsyncTask.Status.FINISHED) {
            return; // still running or queued: let it finish
        }
        View loading = findViewById(R.id.loading);
        if (loading != null) loading.setVisibility(View.VISIBLE);
        loadVideoTask = new LoadVideoTask();
        loadVideoTask.execute(videoId);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ConnectivityMonitor.unregister(this);
        stopPositionTracking();
        stopSponsorTicker();
        // No subtitle ticks while not in the foreground.
        stopSubtitleTicker();
        try {
            if (videoView != null && videoPrepared) {
                rememberPosition();
                if (playerIsPlaying()) {
                    videoPlaying = true;
                    playerPause();
                }
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onStart() {
        super.onStart();
        isActivityStopped = false;
    }

    @Override
    protected void onStop() {
        super.onStop();
        isActivityStopped = true;
        cancelVideoTimeout(); // no timeouts in the background
        stopSponsorTicker();
        // SpeedPlayer is rebuilt on resume
        releaseSpeedPlayer();
        currentPlayer = null;

        if (videoView != null && videoUrl != null) {
            videoView.stopPlayback();
            videoView.setVisibility(View.GONE);
            isVideoViewNeedsReload = true;
            videoPrepared = false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Reconnect watcher: retries a failed metadata load once the network is back while this screen is the visible one.
        ConnectivityMonitor.register(this);
        // Resume the subtitle ticker stopped in onPause.
        if (subtitles != null) {
            startSubtitleTicker();
        }
        if (videoUrl != null && !config.isUseExternalPlayer()) {
            if (config.isStreamPlayback() || VideoStorage.isCachedVideoPath(this, videoUrl)) {
                if (isVideoViewNeedsReload) {
                    showVideoLoadingUI();

                    updateProgressMessage(resolvedQuality);
                    applyOpenCoreLayoutFix();
                    videoView.setVisibility(View.VISIBLE);
                    attachVideoListeners();
                    loadVideoUri(videoUrl);
                    isVideoViewNeedsReload = false;
                }
            }
        }
        if (videoPrepared && videoPlaying && videoView != null
                && sponsorSegments != null && !sponsorSegments.isEmpty()) {
            startSponsorTicker();
        }
        if (relatedLoaded) {
            ViewGroup relatedViewGroup = (ViewGroup) relatedList;
            for (int i = 0; i < relatedViewGroup.getChildCount(); i++) {
                relatedAdapter.resetImageView(relatedViewGroup.getChildAt(i));
            }
            checkVisibleItems();
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        ImageLoader.clearCache();
        VideoCache.clearAll();
    }

    private boolean isTablet() {
        return getResources().getBoolean(R.bool.is_tablet);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);

        // Release the sensor lock back in portrait
        if (newConfig.orientation == Configuration.ORIENTATION_PORTRAIT && !isFullscreenMode) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        }

        if (isTablet()) {
            applyTabletLayout(newConfig.orientation);

            // Tablets stay in fullscreen on rotation if manually toggled
            if (isFullscreenMode) {
                enterFullscreenMode();
            } else {
                if (videoView != null) {
                    videoView.requestLayout();
                    videoView.invalidate();
                    ((AspectRatioVideoView) videoView).forceLayoutUpdate();
                }
            }
        } else {
            // For phones:
            if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                enterFullscreenMode();
            } else {
                // Stay fullscreen if it was toggled without forced landscape
                if (isFullscreenMode && !config.isFullscreenRotateLandscape()) {
                    enterFullscreenMode();
                } else {
                    exitFullscreenMode();
                }
            }
        }
    }

    private void applyTabletLayout(int orientation) {
        LinearLayout mainContentLayout = (LinearLayout) findViewById(R.id.main_content_layout);
        View videoLayout = findViewById(R.id.video_layout);
        ViewGroup portraitTabContainer = (ViewGroup) findViewById(R.id.portrait_tab_container);
        ViewGroup landscapeTabContainer = (ViewGroup) findViewById(R.id.landscape_tab_container);
        TabHost tabHost = (TabHost) findViewById(android.R.id.tabhost);
        View tabsScrollView = findViewById(R.id.tabs_scroll_view);
        View fsButton = findViewById(R.id.full_screen);

        if (mainContentLayout == null || videoLayout == null || portraitTabContainer == null
                || landscapeTabContainer == null || tabHost == null) {
            return;
        }

        if (fsButton != null) {
            // Tablet landscape only, hidden while fullscreen
            if (orientation == Configuration.ORIENTATION_LANDSCAPE && !isFullscreenMode) {
                fsButton.setVisibility(View.VISIBLE);
            } else {
                fsButton.setVisibility(View.GONE);
            }
        }

        // Detach the TabHost from its current parent
        ViewGroup currentParent = (ViewGroup) tabHost.getParent();
        if (currentParent != null) {
            currentParent.removeView(tabHost);
        }

        if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            mainContentLayout.setOrientation(LinearLayout.HORIZONTAL);

            LinearLayout.LayoutParams videoParams = new LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.FILL_PARENT,
                    6.0f
            );
            videoLayout.setLayoutParams(videoParams);

            LinearLayout.LayoutParams tabParams = new LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.FILL_PARENT,
                    3.5f
            );
            landscapeTabContainer.setLayoutParams(tabParams);

            landscapeTabContainer.setVisibility(isFullscreenMode ? View.GONE : View.VISIBLE);
            portraitTabContainer.setVisibility(View.GONE);

            // The video column keeps the classic arrangement: video on top, channel info + like/share buttons below it.
            landscapeTabContainer.addView(tabHost, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.FILL_PARENT,
                    ViewGroup.LayoutParams.FILL_PARENT
            ));

            if (tabsScrollView != null) {
                tabsScrollView.getLayoutParams().height = ViewGroup.LayoutParams.FILL_PARENT;
                tabsScrollView.requestLayout();
            }
        } else {
            mainContentLayout.setOrientation(LinearLayout.VERTICAL);

            LinearLayout.LayoutParams videoParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.FILL_PARENT,
                    ViewGroup.LayoutParams.FILL_PARENT,
                    1.0f
            );
            videoLayout.setLayoutParams(videoParams);

            landscapeTabContainer.setVisibility(View.GONE);
            portraitTabContainer.setVisibility(isFullscreenMode ? View.GONE : View.VISIBLE);

            portraitTabContainer.addView(tabHost, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.FILL_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            if (tabsScrollView != null) {
                tabsScrollView.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                tabsScrollView.requestLayout();
            }
        }

        hideDummyTabIfNeeded();
        triggerLayoutFix(tabHost);
    }

    /** Hides the dummy tab, but only when it exists (tablets below Android 3.0 add none). */
    private void hideDummyTabIfNeeded() {
        if (hasDummyTab) hideDummyTab();
    }

    private void toggleActionBar(boolean show) {
        if (NotPipe.SDK >= 11) {
            try {
                Object actionBar = Activity.class.getMethod("getActionBar").invoke(this);
                if (actionBar != null) {
                    actionBar.getClass().getMethod(show ? "show" : "hide").invoke(actionBar);
                }
            } catch (Exception ignored) {}
        }
        try {
            View titleView = getWindow().findViewById(android.R.id.title);
            if (titleView != null) {
                titleView.setVisibility(show ? View.VISIBLE : View.GONE);
                if (titleView.getParent() instanceof View) {
                    ((View) titleView.getParent()).setVisibility(show ? View.VISIBLE : View.GONE);
                }
            }
        } catch (Exception ignored) {}
    }

    private void enterFullscreenMode() {
        isFullscreenMode = true;
        isTabletFullscreen = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN);
        toggleActionBar(false);

        hideSystemUI();
        systemUiHandler.removeCallbacks(hideSystemUiRunnable);
        systemUiHandler.postDelayed(hideSystemUiRunnable, 5000);

        if (scrollView != null) scrollView.setVisibility(View.GONE);
        if (videoFrame != null) videoFrame.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.FILL_PARENT, 1.0f));

        View tabHost = findViewById(android.R.id.tabhost);
        if (tabHost != null && tabHost.getParent() instanceof View) {
            ((View) tabHost.getParent()).setVisibility(View.GONE);
        }

        // (TabHost's parent is the tablet side container, so the parent hide above collapses it too.)
        FrameLayout.LayoutParams videoParams = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.FILL_PARENT);
        videoParams.gravity = android.view.Gravity.CENTER;
        videoView.setLayoutParams(videoParams);
        ((AspectRatioVideoView) videoView).setFullscreen(true);

        // After the action bar hides, snap the layout to the new bounds.
        if (NotPipe.SDK >= 11) {
            videoView.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (videoLayout != null) {
                        videoLayout.requestLayout();
                        videoLayout.invalidate();
                    }
                    if (videoFrame != null) {
                        videoFrame.requestLayout();
                        videoFrame.invalidate();
                    }
                    videoView.requestLayout();
                    videoView.invalidate();
                    ((AspectRatioVideoView) videoView).forceLayoutUpdate();
                }
            }, 300);
        }
    }

    private void exitFullscreenMode() {
        isFullscreenMode = false;
        isTabletFullscreen = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN);
        toggleActionBar(true);
        showSystemUI();
        systemUiHandler.removeCallbacks(hideSystemUiRunnable);
        if (scrollView != null) scrollView.setVisibility(View.VISIBLE);
        if (videoFrame != null) videoFrame.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View tabHost = findViewById(android.R.id.tabhost);
        if (tabHost != null && tabHost.getParent() instanceof View) {
            ((View) tabHost.getParent()).setVisibility(View.VISIBLE);
        }
        if (isTablet()) {
            applyTabletLayout(getResources().getConfiguration().orientation);
        }
        FrameLayout.LayoutParams videoParams = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.FILL_PARENT);
        videoParams.gravity = android.view.Gravity.CENTER;
        videoView.setLayoutParams(videoParams);
        Runnable updateLayout = new Runnable() {
            @Override
            public void run() {
                if (videoLayout != null) {
                    videoLayout.requestLayout();
                    videoLayout.invalidate();
                }
                videoView.requestLayout();
                videoView.invalidate();
                ((AspectRatioVideoView) videoView).forceLayoutUpdate();
            }
        };
        if (isOpencore) {
            videoView.post(updateLayout);
        } else {
            // Snap the bounds after the action bar expands.
            videoView.postDelayed(updateLayout, 300);
        }
        ((AspectRatioVideoView) videoView).setFullscreen(false);
        videoView.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isActivityStopped) setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            }
        }, 350);
    }

    private void setupViewReferences() {
        videoView = (VideoView) findViewById(R.id.video);
        videoLayout = (LinearLayout) findViewById(R.id.video_layout);
        videoFrame = (FrameLayout) findViewById(R.id.video_frame);
        thumbnail = (ImageView) findViewById(R.id.thumbnail);
        channelThumbnail = (ImageView) findViewById(R.id.channel_thumbnail);
        play = (ImageView) findViewById(R.id.play);
        relatedList = findViewById(R.id.related_list);
        commentsList = findViewById(R.id.comments_list);
        relatedLoading = (ProgressBar) findViewById(R.id.related_loading);
        commentsLoading = (ProgressBar) findViewById(R.id.comments_loading);
        scrollView = (ScrollView) findViewById(R.id.scroll_view);
        tabsScrollView = findViewById(R.id.tabs_scroll_view);
    }

    /** Makes the platform rewind/fast-forward buttons seek by 10 seconds instead of the system defaults. */
    private void bindMediaControllerButtons(MediaController controller) {
        int rewId = getResources().getIdentifier("rew", "id", "android");
        int ffwdId = getResources().getIdentifier("ffwd", "id", "android");
        View rew = rewId != 0 ? controller.findViewById(rewId) : null;
        View ffwd = ffwdId != 0 ? controller.findViewById(ffwdId) : null;
        if (rew != null) {
            rew.setVisibility(View.VISIBLE);
            rew.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    seekRelative(-10000);
                }
            });
        }
        if (ffwd != null) {
            ffwd.setVisibility(View.VISIBLE);
            ffwd.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    seekRelative(10000);
                }
            });
        }
    }

    /** Seeks the internal player by a relative amount (clamped to the video bounds). */
    private void seekRelative(int deltaMs) {
        if (videoView == null || !videoPrepared) return;
        try {
            int pos = playerPosition() + deltaMs;
            if (pos < 0) pos = 0;
            int duration = 0;
            try {
                duration = playerDuration();
            } catch (Exception ignored) {
            }
            if (duration > 0 && pos > duration) pos = duration;
            // A manual seek invalidates the last skipped range so rewinding into it skips again.
            clearSponsorSuppression();
            playerSeek(pos);
            videoPosition = pos;
            if (mediaController != null && mediaController.isShowing()) {
                mediaController.show(3000);
            }
        } catch (Exception ignored) {
        }
    }

    private void clearSponsorSuppression() {
        sponsorSuppressStart = -1;
        sponsorSuppressEnd = -1;
    }

    private void startSponsorTicker() {
        sponsorHandler.removeCallbacks(sponsorTick);
        sponsorHandler.postDelayed(sponsorTick, SPONSOR_TICK_MS);
    }

    private void stopSponsorTicker() {
        sponsorHandler.removeCallbacks(sponsorTick);
    }

    /** Skips the SponsorBlock segment containing the current playback position, once per crossing. */
    private void checkSponsorSkip(int pos) {
        if (sponsorSuppressEnd >= 0) {
            // Stale positions reported while MediaPlayer is still seeking into the skipped range
            // must not trigger a second seek of the same segment.
            if (pos >= sponsorSuppressStart - 1000 && pos <= sponsorSuppressEnd + 100) {
                return;
            }
            sponsorSuppressStart = -1;
            sponsorSuppressEnd = -1;
        }
        for (int i = 0; i < sponsorSegments.size(); i++) {
            SponsorBlock.Segment seg = sponsorSegments.get(i);
            if (pos < seg.startMs) break;
            if (pos < seg.endMs) {
                // Skip overlapping/adjacent selected segments in one jump so the player never
                // re-enters the tail of the segment or lands in the middle of a neighbouring one.
                long skipEnd = seg.endMs;
                for (int j = i + 1; j < sponsorSegments.size(); j++) {
                    SponsorBlock.Segment next = sponsorSegments.get(j);
                    if (next.startMs <= skipEnd + SPONSOR_SEEK_OFFSET_MS) {
                        if (next.endMs > skipEnd) skipEnd = next.endMs;
                    } else {
                        break;
                    }
                }
                long targetLong = skipEnd + SPONSOR_SEEK_OFFSET_MS;
                int duration = 0;
                try {
                    duration = playerDuration();
                } catch (Exception ignored) {
                }
                if (duration > 0 && targetLong > duration) targetLong = duration;
                int target = targetLong > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) targetLong;
                sponsorSuppressStart = seg.startMs;
                sponsorSuppressEnd = skipEnd;
                try {
                    playerSeek(target);
                    videoPosition = target;
                    Toast.makeText(context, R.string.skipping_segment, Toast.LENGTH_SHORT).show();
                } catch (Exception ignored) {
                }
                return;
            }
        }
    }

    /*
        Playback speed
            API 23+ : MediaPlayer.setPlaybackParams (platform supports it)
            API 16-22 : SpeedPlayer fallback (MediaCodec + AudioTrack + WSOLA)
            API < 16 : not available (no MediaCodec)(
    */

    private static final float[] SPEEDS = {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f};
    private float playbackSpeed = 1.0f;
    /** MediaPlayer inside the VideoView */
    private MediaPlayer currentPlayer;
    private SpeedPlayer speedPlayer;
    /** True while SpeedPlayer, not the VideoView's MediaPlayer, is playing. */
    private boolean speedEngineActive = false;

    private boolean hasNativeSpeed() {
        return NotPipe.SDK >= 23;
    }

    private boolean needsSpeedEngine() {
        return NotPipe.SDK >= 16 && NotPipe.SDK < 23 && !config.isUseExternalPlayer();
    }

    // Position of whichever engine is playing.
    private int playerPosition() {
        SpeedPlayer sp = speedPlayer;
        if (speedEngineActive && sp != null) return sp.getCurrentPosition();
        return videoView.getCurrentPosition();
    }

    private int playerDuration() {
        SpeedPlayer sp = speedPlayer;
        if (speedEngineActive && sp != null) return sp.getDuration();
        return videoView.getDuration();
    }

    private boolean playerIsPlaying() {
        SpeedPlayer sp = speedPlayer;
        if (speedEngineActive && sp != null) return sp.isPlaying();
        return videoView.isPlaying();
    }

    private void playerSeek(int ms) {
        SpeedPlayer sp = speedPlayer;
        if (speedEngineActive && sp != null) sp.seekTo(ms);
        else videoView.seekTo(ms);
    }

    private void playerPause() {
        SpeedPlayer sp = speedPlayer;
        if (speedEngineActive && sp != null) sp.pause();
        else videoView.pause();
    }

    /** Android 6.0+: pitch corrected speed through reflection. */
    private void applyPlaybackSpeed() {
        if (!hasNativeSpeed() || currentPlayer == null || !videoPrepared) return;
        boolean wasPlaying = false;
        try {
            wasPlaying = currentPlayer.isPlaying();
        } catch (Exception ignored) {
        }
        try {
            Class<?> c = Class.forName("android.media.PlaybackParams");
            Object params = c.newInstance();
            c.getMethod("allowDefaults").invoke(params);
            c.getMethod("setSpeed", float.class).invoke(params, playbackSpeed);
            c.getMethod("setPitch", float.class).invoke(params, 1.0f); // 1.0 = pitch preserved
            MediaPlayer.class.getMethod("setPlaybackParams", c).invoke(currentPlayer, params);
        } catch (Exception e) {
            // The device/codec rejects this speed
            playbackSpeed = 1.0f;
            Toast.makeText(context, R.string.speed_unsupported, Toast.LENGTH_SHORT).show();
            return;
        }

        if (!wasPlaying) {
            try {
                currentPlayer.pause();
            } catch (Exception ignored) {
            }
        }
    }

    private void showSpeedDialog() {
        final String[] labels = new String[SPEEDS.length];
        int checked = 2;
        for (int i = 0; i < SPEEDS.length; i++) {
            labels[i] = SPEEDS[i] == 1.0f ? getString(R.string.speed_normal) : SPEEDS[i] + "x";
            if (SPEEDS[i] == playbackSpeed) checked = i;
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.playback_speed)
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        playbackSpeed = SPEEDS[which];
                        applySpeedChange();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Applies playbackSpeed to the running playback */
    private void applySpeedChange() {
        if (hasNativeSpeed()) {
            applyPlaybackSpeed();
            return;
        }
        if (!needsSpeedEngine()) return;
        if (speedEngineActive) {
            if (playbackSpeed == 1.0f) {
                leaveSpeedEngine();
            } else if (speedPlayer != null) {
                speedPlayer.setSpeed(playbackSpeed);
            }
        } else if (playbackSpeed != 1.0f && videoPrepared && videoUrl != null) {
            enterSpeedEngine(playerPosition(), playerIsPlaying());
        }
    }

    private final View.OnTouchListener speedTouchListener = new View.OnTouchListener() {
        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            // VideoView only toggles its own controller
            if (ev.getAction() == MotionEvent.ACTION_DOWN && mediaController != null) {
                if (mediaController.isShowing()) mediaController.hide();
                else mediaController.show(3000);
            }
            return false;
        }
    };

    /** The platform MediaController drives SpeedPlayer through this. */
    private final MediaController.MediaPlayerControl speedControl = new MediaController.MediaPlayerControl() {
        public void start() {
            SpeedPlayer sp = speedPlayer;
            if (sp == null) return;
            sp.resume();
            videoPlaying = true;
            startPositionTracking();
            if (sponsorSegments != null && !sponsorSegments.isEmpty()) startSponsorTicker();
        }

        public void pause() {
            SpeedPlayer sp = speedPlayer;
            if (sp != null) sp.pause();
        }

        public int getDuration() {
            SpeedPlayer sp = speedPlayer;
            return sp != null ? sp.getDuration() : 0;
        }

        public int getCurrentPosition() {
            SpeedPlayer sp = speedPlayer;
            return sp != null ? sp.getCurrentPosition() : 0;
        }

        public void seekTo(int pos) {
            SpeedPlayer sp = speedPlayer;
            if (sp != null) {
                clearSponsorSuppression();
                sp.seekTo(pos);
            }
        }

        public boolean isPlaying() {
            SpeedPlayer sp = speedPlayer;
            return sp != null && sp.isPlaying();
        }

        public int getBufferPercentage() {
            return 0;
        }

        public boolean canPause() {
            return true;
        }

        public boolean canSeekBackward() {
            return true;
        }

        public boolean canSeekForward() {
            return true;
        }

        // Part of the interface on newer API levels (no @Override so it compiles on every level)
        public int getAudioSessionId() {
            return 0;
        }
    };

    private final SpeedPlayer.Listener speedListener = new SpeedPlayer.Listener() {
        @Override
        public void onPrepared(final int w, final int h) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !speedEngineActive) return;
                    try {
                        if (w > 0 && h > 0) ((AspectRatioVideoView) videoView).setVideoDimensions(w, h);
                        videoView.requestLayout();
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        @Override
        public void onCompleted() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !speedEngineActive) return;
                    cancelVideoTimeout();
                    videoPlaying = false;
                    videoPosition = 0;
                    stopSponsorTicker();
                    stopPositionTracking();
                    if (mediaController != null && mediaController.isShowing()) {
                        mediaController.hide();
                    }
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }

        @Override
        public void onError(final String message) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !speedEngineActive) return;
                    // Device cannot do it: drop back to normal playback at 1x from the same position.
                    Toast.makeText(context, R.string.speed_unsupported, Toast.LENGTH_LONG).show();
                    playbackSpeed = 1.0f;
                    leaveSpeedEngine();
                }
            });
        }
    };

    /*
        - Stops the VideoView's MediaPlayer and lets SpeedPlayer render into the VideoView's surface.
        - The platform MediaController is rebuilt on top of SpeedPlayer.
    */
    private void enterSpeedEngine(int startMs, boolean startPlaying) {
        if (destroyed || isFinishing() || isActivityStopped || speedEngineActive) return;
        if (videoUrl == null || videoView == null) return;
        android.view.Surface surface = videoView.getHolder().getSurface();
        if (surface == null) return;

        videoPosition = startMs;
        videoPlaying = startPlaying;
        try {
            videoView.stopPlayback(); // frees the MediaPlayer so MediaCodec can use the surface
        } catch (Throwable ignored) {
        }
        currentPlayer = null;
        videoView.setMediaController(null);
        if (mediaController != null && mediaController.isShowing()) mediaController.hide();

        videoPrepared = true;
        speedEngineActive = true;
        speedPlayer = new SpeedPlayer(context, surface, speedListener);
        speedPlayer.setSpeed(playbackSpeed);

        mediaController = new PlayerMediaController(context);
        mediaController.setMediaPlayer(speedControl);
        mediaController.setAnchorView(videoFrame);
        bindMediaControllerButtons(mediaController);
        videoView.setOnTouchListener(speedTouchListener);

        speedPlayer.start(videoUrl, startMs, startPlaying);
        if (startPlaying) {
            startPositionTracking();
            if (sponsorSegments != null && !sponsorSegments.isEmpty()) startSponsorTicker();
        }
    }

    /** Back to regular player if device fails */
    private void leaveSpeedEngine() {
        SpeedPlayer sp = speedPlayer;
        boolean wasPlaying = sp != null && sp.isPlaying();
        int pos = sp != null ? sp.getCurrentPosition() : videoPosition;
        releaseSpeedPlayer();
        videoPrepared = false;
        if (pos > 0) videoPosition = pos;
        videoPlaying = wasPlaying;
        if (videoUrl == null || isActivityStopped || destroyed) {
            isVideoViewNeedsReload = true;
            return;
        }
        showVideoLoadingUI();
        applyOpenCoreLayoutFix();
        videoView.setVisibility(View.VISIBLE);
        attachVideoListeners();
        loadVideoUri(videoUrl); // onPrepared restores the position and the normal controller
    }

    private void releaseSpeedPlayer() {
        SpeedPlayer sp = speedPlayer;
        boolean wasActive = speedEngineActive;
        speedPlayer = null;
        speedEngineActive = false;
        if (sp != null) sp.release();
        if (wasActive) {
            if (videoView != null) videoView.setOnTouchListener(null);
            if (mediaController != null) {
                try {
                    if (mediaController.isShowing()) mediaController.hide();
                } catch (Exception ignored) {
                }
                mediaController = null;
            }
        }
    }

    private void setupAdapters() {
        if (relatedList instanceof android.widget.ListView) {
            android.widget.ListView lv = (android.widget.ListView) relatedList;
            lv.setAdapter(relatedAdapter);
            lv.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                    handleVideoClick(position);
                }
            });
        } else if (relatedList instanceof AdapterLinearLayout) {
            AdapterLinearLayout all = (AdapterLinearLayout) relatedList;
            all.setAdapter(relatedAdapter);
            all.setOnItemClickListener(new AdapterLinearLayout.OnItemClickListener() {
                @Override
                public void onItemClick(AdapterLinearLayout parent, View view, int position, long id) {
                    handleVideoClick(position);
                }
            });
        }

        if (commentsList instanceof android.widget.ListView) {
            ((android.widget.ListView) commentsList).setAdapter(commentsAdapter);
        } else if (commentsList instanceof AdapterLinearLayout) {
            ((AdapterLinearLayout) commentsList).setAdapter(commentsAdapter);
        }

    }

    /** Field holding the one shared icon-refresh listener. */
    private ChannelIconResolver.OnIconResolvedListener sharedIconListener;

    private ChannelIconResolver.OnIconResolvedListener iconRefreshListenerShared() {
        if (sharedIconListener == null) {
            sharedIconListener = createChannelIconRefreshListener();
        }
        return sharedIconListener;
    }

    private void openChannel(String channelId) {
        if (channelId == null || channelId.length() == 0) return;
        Intent intent = new Intent(VideoActivity.this, ChannelActivity.class);
        intent.putExtra("ID", channelId);
        startActivity(intent);
    }

    private io.github.notpipeplus.ui.CommentAdapter.OnChannelClickListener commentChannelClick() {
        return new io.github.notpipeplus.ui.CommentAdapter.OnChannelClickListener() {
            @Override
            public void onChannelClick(String channelId) {
                openChannel(channelId);
            }
        };
    }

    private void setupClickListeners() {
        findViewById(R.id.share).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                showShareMenuDialog();
            }
        });

        TextView playbackInfo = (TextView) findViewById(R.id.playback_info);
        playbackInfo.setText(getString(R.string.playback_via, getString(R.string.loading_)));
        playbackInfo.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                List<Manager.InstanceInfo> instances = Manager.getInstance().videoInstancesInfo();
                if (instances.isEmpty()) return;
                final List<Object> dialogItems = new ArrayList<Object>();
                String preferredQuality = config.getPreferredQuality();
                String currentApiType = "";
                for (int i = 0; i < instances.size(); i++) {
                    Manager.InstanceInfo info = instances.get(i);
                    if (!info.name.equals(currentApiType)) {
                        currentApiType = info.name;
                        if (!info.supportsAllQualities && !"360".equals(preferredQuality)) {
                            dialogItems.add(currentApiType + " (360p)");
                        } else {
                            dialogItems.add(currentApiType);
                        }
                    }
                    dialogItems.add(info);
                }

                BaseAdapter adapter = new BaseAdapter() {
                    private int pad = -1;

                    @Override
                    public int getCount() {
                        return dialogItems.size();
                    }

                    @Override
                    public Object getItem(int position) {
                        return dialogItems.get(position);
                    }

                    @Override
                    public long getItemId(int position) {
                        return position;
                    }

                    @Override
                    public boolean isEnabled(int position) {
                        return !(dialogItems.get(position) instanceof String);
                    }

                    @Override
                    public View getView(int position, View convertView, ViewGroup parent) {
                        Object item = dialogItems.get(position);
                        if (pad < 0) {
                            pad = (int) TypedValue.applyDimension(
                                    TypedValue.COMPLEX_UNIT_DIP, 12, getResources().getDisplayMetrics());
                        }
                        // Reuse the recycled row: allocating a fresh TextView per scroll frame made this dialog stutter horribly.
                        TextView textView = convertView instanceof TextView
                                ? (TextView) convertView : new TextView(context);
                        if (item instanceof String) {
                            textView.setText((String) item);
                            textView.setPadding(pad, pad, pad, pad / 2);
                            textView.setTypeface(null, Typeface.BOLD);
                            textView.setTextColor(Color.WHITE);
                            textView.setBackgroundColor(Color.DKGRAY);
                            textView.setTextSize(12);
                        } else {
                            Manager.InstanceInfo info = (Manager.InstanceInfo) item;
                            textView.setText(info.host);
                            textView.setPadding(pad * 2, pad, pad, pad);
                            textView.setTypeface(null, Typeface.NORMAL);
                            textView.setTextSize(16);
                            textView.setBackgroundDrawable(null);
                            if (NotPipe.SDK < 11) textView.setTextColor(Color.BLACK);
                        }
                        return textView;
                    }
                };

                new AlertDialog.Builder(context)
                        .setTitle(R.string.select_ins)
                        .setAdapter(adapter, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                Object selected = dialogItems.get(which);
                                if (selected instanceof Manager.InstanceInfo) {
                                    Manager.InstanceInfo info = (Manager.InstanceInfo) selected;
                                    videoStream = info.instance;
                                    updatePlaybackViaText(info.host);

                                    if (!config.isUseExternalPlayer()) {
                                        thumbnail.setVisibility(View.INVISIBLE);
                                        play.setVisibility(View.GONE);
                                    }
                                    findViewById(R.id.video_loading).setVisibility(View.VISIBLE);

                                    if (videoView != null && videoPlaying && !config.isUseExternalPlayer()) {
                                        resetVideo();
                                    }
                                    findViewById(R.id.video_loading).setVisibility(View.VISIBLE);
                                    resolveStreamTask = new ResolveStreamTask(info.instance);
                                    resolveStreamTask.execute(videoId);
                                }
                            }
                        }).show();
            }
        });

        findViewById(R.id.video_meta).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (video == null) return;
                LinearLayout layout = new LinearLayout(context);
                layout.setOrientation(LinearLayout.VERTICAL);
                layout.setPadding(15, 15, 15, 15);

                TextView viewsAndDate = new TextView(context);
                viewsAndDate.setText(getString(R.string.views, NumberFormat.getNumberInstance().format(video.views))
                        + "   " + DateFormat.getDateInstance(DateFormat.LONG, Locale.getDefault()).format(video.publishedAt));
                viewsAndDate.setTypeface(null, Typeface.BOLD);
                viewsAndDate.setPadding(0, 0, 0, 10);
                layout.addView(viewsAndDate);

                TextView desc = new TextView(context);
                desc.setText(video.description);
                desc.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                layout.addView(desc);

                ScrollView scroll = new ScrollView(context);
                scroll.addView(layout);

                new AlertDialog.Builder(context).setTitle(R.string.desc).setView(scroll).show();
            }
        });

        findViewById(R.id.channel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (video == null || video.channelId == null || video.channelId.length() == 0) return;
                Intent intent = new Intent(VideoActivity.this, ChannelActivity.class);
                intent.putExtra("ID", video.channelId);
                startActivity(intent);
            }
        });

        View.OnClickListener playVideoListener = new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                playVideo();
            }
        };
        if (thumbnail != null) thumbnail.setOnClickListener(playVideoListener);
        if (play != null) play.setOnClickListener(playVideoListener);

        View fullScreenBtn = findViewById(R.id.full_screen);
        if (fullScreenBtn != null) {
            fullScreenBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    enterFullscreenByConfig();
                }
            });
        }

        if (videoFrame != null) {
            videoFrame.setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View v, android.view.MotionEvent event) {
                    if (isFullscreenMode && event.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                        showSystemUI();
                        systemUiHandler.removeCallbacks(hideSystemUiRunnable);
                        systemUiHandler.postDelayed(hideSystemUiRunnable, 5000);
                    }
                    return false;
                }
            });
        }
    }

    private void setupTabHost() {
        final TabHost tabHost = (TabHost) findViewById(android.R.id.tabhost);
        if (tabHost == null) return;
        if (tabHost.getTabWidget() != null && tabHost.getTabWidget().getChildCount() > 0) {
            tabHost.clearAllTabs();
        }
        tabHost.setup();
        // Holo randomly drops the first tab in tablet landscape: a hidden dummy tab absorbs the bug.
        boolean hasDummy = false;
        if (isTablet() && NotPipe.SDK >= 11) {
            tabHost.addTab(tabHost.newTabSpec("dummy").setIndicator("").setContent(new TabHost.TabContentFactory() {
                public View createTabContent(String tag) {
                    return new View(VideoActivity.this);
                }
            }));
            hasDummy = true;
        }
        hasDummyTab = hasDummy;
        tabHost.addTab(tabHost.newTabSpec("related").setIndicator(getString(R.string.related)).setContent(R.id.related));
        tabHost.addTab(tabHost.newTabSpec("comments").setIndicator(getString(R.string.comments)).setContent(R.id.comments));

        TabWidget widget = tabHost.getTabWidget();
        if (widget != null) {
            if (isTablet() && NotPipe.SDK >= 11) {
                hideDummyTabIfNeeded();
            } else if (NotPipe.SDK < 11) {
                int height = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 33f, getResources().getDisplayMetrics());
                for (int i = 0; i < widget.getChildCount(); i++) {
                    View child = widget.getChildAt(i);
                    if (child != null && child.getLayoutParams() != null) {
                        child.getLayoutParams().height = height;
                    }
                }
            }
        }
        tabHost.setOnTabChangedListener(new TabHost.OnTabChangeListener() {
            public void onTabChanged(final String tabId) {
                tabHost.post(new Runnable() {
                    @Override
                    public void run() {
                        if ("related".equals(tabId)) loadRelatedVideos();
                        else loadComments();
                    }
                });

                Runnable layoutFix = new Runnable() {
                    @Override
                    public void run() {
                        if (scrollView != null) {
                            scrollView.requestLayout();
                            scrollView.invalidate();
                        }
                        if (tabsScrollView != null) {
                            tabsScrollView.requestLayout();
                            tabsScrollView.invalidate();
                        }
                        checkVisibleItems();
                    }
                };
                if (tabsScrollView != null) {
                    tabsScrollView.post(layoutFix);
                } else if (scrollView != null) {
                    scrollView.post(layoutFix);
                }
            }
        });

        // With a dummy tab at 0, "related" is index 1
        if (hasDummy) tabHost.setCurrentTab(1);
    }

    private void setupScrollHandler() {
        scrollHandler.post(scrollCheckRunnable);
    }

    private android.os.Handler videoTimeoutHandler = new android.os.Handler();
    private Runnable videoTimeoutRunnable = null;

    private void setupVideoTimeout() {
        cancelVideoTimeout();
        videoTimeoutRunnable = new Runnable() {
            @Override
            public void run() {
                // runs on the UI thread
                handleStreamFailure(false, getString(R.string.stream_timeout_retries));
            }
        };
        videoTimeoutHandler.postDelayed(videoTimeoutRunnable, videoBufferTimeout);
    }

    private void cancelVideoTimeout() {
        if (videoTimeoutRunnable != null) {
            videoTimeoutHandler.removeCallbacks(videoTimeoutRunnable);
            videoTimeoutRunnable = null;
        }
    }

    private void loadRelatedVideos() {
        if (video == null) {
            // Video data still loading: run this as soon as it lands.
            pendingTab = "related";
            return;
        }
        if (relatedLoaded) return;
        TextView noRelatedView = (TextView) findViewById(R.id.no_related);
        if (video.related != null && !video.related.isEmpty()) {
            relatedVideos.clear();
            relatedVideos.addAll(video.related);
            relatedAdapter.notifyDataSetChanged();
            relatedLoading.setVisibility(View.GONE);
            relatedLoaded = true;
            if (noRelatedView != null) noRelatedView.setVisibility(View.GONE);
            triggerLayoutFix(relatedList);
        } else {
            if (loadRelatedTask != null && loadRelatedTask.getStatus() != AsyncTask.Status.FINISHED) return;
            relatedLoading.setVisibility(View.VISIBLE);
            if (noRelatedView != null) noRelatedView.setVisibility(View.GONE);
            triggerLayoutFix(relatedLoading);
            loadRelatedTask = new LoadRelatedTask();
            loadRelatedTask.execute(videoId);
        }
    }

    private void loadComments() {
        if (video == null) {
            // Video data still loading: run this as soon as it lands, so a tap on the tab is never lost (it used to do nothing).
            pendingTab = "comments";
            commentsLoading.setVisibility(View.VISIBLE);
            return;
        }
        if (commentsLoaded) return;
        if (video.comments != null && !video.comments.isEmpty()) {
            comments.clear();
            comments.addAll(video.comments);
            sortPinnedFirst(comments);
            commentsAdapter.notifyDataSetChanged();
            commentsLoading.setVisibility(View.GONE);
            commentsLoaded = true;
            triggerLayoutFix(commentsList);
        } else {
            if (loadCommentsTask != null && loadCommentsTask.getStatus() != AsyncTask.Status.FINISHED) return;
            commentsLoading.setVisibility(View.VISIBLE);
            triggerLayoutFix(commentsLoading);
            loadCommentsTask = new LoadCommentsTask();
            loadCommentsTask.execute(videoId);
        }
    }

    /** Creator-pinned comments stay at the top (NewPipe behavior). */
    private void sortPinnedFirst(List<Comment> list) {
        boolean hasPinned = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).pinned) { hasPinned = true; break; }
        }
        if (!hasPinned) return;
        List<Comment> pinned = new ArrayList<Comment>();
        List<Comment> rest = new ArrayList<Comment>();
        for (int i = 0; i < list.size(); i++) {
            Comment c = list.get(i);
            if (c.pinned) pinned.add(c); else rest.add(c);
        }
        list.clear();
        list.addAll(pinned);
        list.addAll(rest);
    }

    /** Appends the next comments page (fired when the last row scrolls in). */
    private void loadMoreComments() {
        if (commentsMoreLoading || commentsMoreUrl == null || commentsMoreUrl.length() == 0) return;
        commentsMoreLoading = true;
        loadMoreCommentsTask = new LoadMoreCommentsTask();
        loadMoreCommentsTask.execute(commentsMoreUrl);
    }

    /** Android 4.0-4.3 fix: setVideoURI off the UI thread (async player init setting) */
    private void executeAsyncSetVideoUri(final String targetUrl) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean needsFallback = false;
                try {
                    videoView.setVideoURI(Uri.parse(targetUrl));
                } catch (RuntimeException e) {
                    if (!e.getClass().getSimpleName().contains("CalledFromWrongThreadException")) {
                        needsFallback = true;
                    }
                } catch (Exception e) {
                    needsFallback = true;
                }

                if (needsFallback) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                videoView.setVideoURI(Uri.parse(targetUrl));
                            } catch (Exception e) { e.printStackTrace(); }
                            videoView.requestFocus(0);
                            setupVideoTimeout();
                            videoView.requestLayout();
                            videoView.invalidate();
                        }
                    });
                } else {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            videoView.requestFocus(0);
                            setupVideoTimeout();
                            videoView.requestLayout();
                            videoView.invalidate();
                        }
                    });
                }
            }
        }).start();
    }

    private void loadVideoUri(final String targetUrl) {
        if (config.isAsyncSetVideoUri()) {
            boolean surfaceReady = false;
            try {
                android.view.Surface surface = videoView.getHolder().getSurface();
                if (surface != null) {
                    if (NotPipe.SDK >= 9) {
                        surfaceReady = (Boolean) surface.getClass().getMethod("isValid").invoke(surface);
                    } else {
                        // no isValid() below API 9: non-null = ready
                        surfaceReady = true;
                    }
                }
            } catch (Exception ignored) {}

            if (surfaceReady) {
                executeAsyncSetVideoUri(targetUrl);
            } else {
                // Wait for surfaceCreated instead
                videoView.getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
                    @Override
                    public void surfaceCreated(android.view.SurfaceHolder holder) {
                        videoView.getHolder().removeCallback(this);
                        // Let VideoView's own surfaceCreated run first
                        videoView.post(new Runnable() {
                            @Override
                            public void run() {
                                executeAsyncSetVideoUri(targetUrl);
                            }
                        });
                    }

                    @Override
                    public void surfaceChanged(android.view.SurfaceHolder holder, int format, int width, int height) {}

                    @Override
                    public void surfaceDestroyed(android.view.SurfaceHolder holder) {}
                });
            }
        } else {
            videoView.setVideoURI(Uri.parse(targetUrl));
            videoView.requestFocus(0);
            setupVideoTimeout();
            videoView.requestLayout();
            videoView.invalidate();
        }
    }

    /** Android 4.1/TouchWiz fix: a playing video can make the tab contents disappear unless the layout is invalidated. */
    private void triggerLayoutFix(final View targetView) {
        if (targetView == null) return;
        targetView.post(new Runnable() {
            @Override
            public void run() {
                targetView.requestLayout();
                targetView.invalidate();

                // Tablets skip the scroll nudge: it stutters their side-by-side layout.
                if (!isTablet()) {
                    // 1-pixel scroll nudge to force a re-render
                    if (scrollView != null) {
                        scrollView.requestLayout();
                        scrollView.invalidate();
                        scrollView.scrollBy(0, 1);
                        scrollView.scrollBy(0, -1);
                    }
                    if (tabsScrollView != null) {
                        tabsScrollView.requestLayout();
                        tabsScrollView.invalidate();
                        tabsScrollView.scrollBy(0, 1);
                        tabsScrollView.scrollBy(0, -1);
                    }

                    // Re-evaluate the whole window root
                    if (getWindow() != null && getWindow().getDecorView() != null) {
                        getWindow().getDecorView().requestLayout();
                        getWindow().getDecorView().invalidate();
                    }
                }

                checkVisibleItems();
            }
        });
    }

    private void onVideoDataLoaded(final Video fetchedVideo) {
        video = fetchedVideo;

        if (video.channelId != null && video.channelThumbnail != null && video.channelThumbnail.length() > 0)
            ChannelIconResolver.setResolved(video.channelId, video.channelThumbnail);
        findViewById(R.id.loading).setVisibility(View.GONE);
        videoLayout.setVisibility(View.VISIBLE);

        ((TextView) findViewById(R.id.title)).setText(video.title);
        ((TextView) findViewById(R.id.channel_title)).setText(video.channel);
        ((TextView) findViewById(R.id.subscribers)).setText(Utils.formatNumber(context, video.subscribers));
        if (video.likes > 0)
            ((Button) findViewById(R.id.like)).setText(Utils.formatNumber(context, video.likes));
        Button dislikeButton = (Button) findViewById(R.id.dislike);
        if (dislikeButton != null) dislikeButton.setText("");
        ((TextView) findViewById(R.id.views)).setText(getString(R.string.views, Utils.formatNumber(context, video.views)) +
                "   " + Utils.formatTimeAgo(context, video.publishedAt));

        loadVideoExtras();

        resolvedQuality = determineQuality();
        final String quality = resolvedQuality;
        if (!VideoCache.hasValidStream(videoId, quality)) {
            if (config.isConvertVideos() || !"360".equals(quality) || video.videoUrl == null || video.videoUrl.length() == 0) {
                isUsingMetadataUrl = false;
                ensureInstanceForQuality(quality);
                if (videoStream != null) {
                    updatePlaybackViaText(videoStream.getHost());
                }
            } else {
                isUsingMetadataUrl = true;
                updatePlaybackViaText(api.getHost());
            }
        } else {
            videoStream = VideoCache.getVideoStreamInstance();
            isUsingMetadataUrl = (videoStream == null);
            if (videoStream != null) {
                updatePlaybackViaText(videoStream.getHost());
            } else {
                updatePlaybackViaText(api.getHost());
            }
        }

        ImageLoader.loadImage(video.thumbnail, thumbnail, true, null);
        ImageLoader.loadImage(video.channelThumbnail, channelThumbnail, true, null);

        View tabHostView = findViewById(android.R.id.tabhost);
        if (tabHostView != null) {
            tabHostView.setVisibility(View.VISIBLE);
        }

        loadRelatedVideos();

        // A tab tapped while the video was still loading now loads at once (the first tap used to be silently lost).
        if ("comments".equals(pendingTab)) {
            pendingTab = null;
            TabHost pendingHost = (TabHost) findViewById(android.R.id.tabhost);
            if (pendingHost != null && !"comments".equals(pendingHost.getCurrentTabTag())) {
                pendingHost.setCurrentTabByTag("comments"); // fires loadComments()
            } else {
                loadComments();
            }
        } else {
            pendingTab = null;
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_video, menu);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        MenuItem qualityItem = menu.findItem(R.id.action_video_quality);
        if (qualityItem != null) {
            qualityItem.setVisible(!config.isConvertVideos());
        }

        MenuItem fullscreenItem = menu.findItem(R.id.action_full_screen);
        if (fullscreenItem != null) {
            boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
            fullscreenItem.setVisible(isPortrait && !isFullscreenMode);
        }
        // The overlay needs the internal VideoView: hidden when an external player does the playback.
        MenuItem subtitlesItem = menu.findItem(R.id.action_subtitles);
        if (subtitlesItem != null) {
            subtitlesItem.setVisible(!config.isUseExternalPlayer());
        }
        // Speed needs MediaPlayer.setPlaybackParams (API 23+) or SpeedPlayer (API 16+)
        MenuItem speedItem = menu.findItem(R.id.action_speed);
        if (speedItem != null) {
            speedItem.setVisible(NotPipe.SDK >= 16 && !config.isUseExternalPlayer());
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int itemId = item.getItemId();

        if (itemId == R.id.action_video_quality) {
            showQualityDialog();
            return true;
        } else if (itemId == R.id.action_subtitles) {
            showSubtitlesDialog();
            return true;
        } else if (itemId == R.id.action_speed) {
            showSpeedDialog();
            return true;
        } else if (itemId == R.id.action_full_screen) {
            enterFullscreenByConfig();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void enterFullscreenByConfig() {
        isFullscreenMode = true;
        isTabletFullscreen = true;
        if (config.isFullscreenRotateLandscape()) {
            // Lock landscape to block the sensor
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
            if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE) {
                // already landscape
                enterFullscreenMode();
            }
            // Portrait: onConfigurationChanged finishes the job.
        } else {
            enterFullscreenMode();
        }
    }

    /** Share/actions menu: copy link, download video, download audio or share in apps. */
    private void showShareMenuDialog() {
        final String[] options = new String[] {
                getString(R.string.copy_link),
                getString(R.string.download),
                getString(R.string.download_audio),
                getString(R.string.share)
        };

        new AlertDialog.Builder(context)
                .setTitle(R.string.share_menu_title)
                .setItems(options, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        switch (which) {
                            case 0: // Copy link
                                copyVideoLink();
                                break;
                            case 1: // Download video
                                showDownloadOptionsDialog(false);
                                break;
                            case 2: // Download audio
                                showDownloadOptionsDialog(true);
                                break;
                            case 3: // Share in apps
                                shareVideoIntent();
                                break;
                        }
                    }
                })
                .show();
    }

    @SuppressWarnings("deprecation")
    private void copyVideoLink() {
        String url = "https://youtu.be/" + videoId;
        // android.text.ClipboardManager is compatible from Android 1.5 to modern Android
        android.text.ClipboardManager clipboard = (android.text.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setText(url);
            Toast.makeText(context, R.string.link_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private void shareVideoIntent() {
        try {
            startActivity(Intent.createChooser(
                    new Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, "https://youtu.be/" + videoId)
                            .putExtra(Intent.EXTRA_SUBJECT, video != null ? video.title : ""),
                    getString(R.string.share)));
        } catch (android.content.ActivityNotFoundException ignored) {}
    }

    /** Renders the download dialog: folder path, quality (video only), instance and audio mode. */
    private void showDownloadOptionsDialog(final boolean audioOnly) {
        if (video == null) {
            Toast.makeText(context, R.string.wait_for_load, Toast.LENGTH_SHORT).show();
            return;
        }

        int pad = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 16, getResources().getDisplayMetrics());

        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad / 2, pad, 0);

        TextView folderLabel = new TextView(context);
        folderLabel.setText(R.string.download_folder);
        folderLabel.setTypeface(null, Typeface.BOLD);
        folderLabel.setPadding(0, pad / 2, 0, 0);
        layout.addView(folderLabel);

        String savedFolder = config.getDownloadFolder();
        if (savedFolder == null || savedFolder.trim().length() == 0) {
            savedFolder = Config.DEFAULT_DOWNLOAD_FOLDER;
        }
        final EditText folderEdit = new EditText(context);
        folderEdit.setSingleLine(true);
        folderEdit.setText(savedFolder);
        folderEdit.setSelection(savedFolder.length());
        layout.addView(folderEdit);

        final String[] displayQualities = getResources().getStringArray(R.array.qualities);
        final String[] qualities = new String[displayQualities.length];
        for (int i = 0; i < displayQualities.length; i++) {
            qualities[i] = displayQualities[i].replace("p", "");
        }

        final Spinner qualitySpinner;
        if (audioOnly) {
            qualitySpinner = null;
            TextView audioInfo = new TextView(context);
            audioInfo.setText(R.string.audio_best);
            audioInfo.setPadding(0, pad / 2, 0, 0);
            layout.addView(audioInfo);
        } else {
            LinearLayout qualityRow = new LinearLayout(context);
            qualityRow.setOrientation(LinearLayout.HORIZONTAL);
            qualityRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            TextView qualityLabel = new TextView(context);
            qualityLabel.setText(R.string.video_quality);
            qualityLabel.setTypeface(null, Typeface.BOLD);
            qualityLabel.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
            qualityRow.addView(qualityLabel);
            qualitySpinner = new Spinner(context);
            ArrayAdapter<CharSequence> qualityAdapter = ArrayAdapter.createFromResource(context,
                    R.array.qualities, android.R.layout.simple_spinner_item);
            qualityAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            qualitySpinner.setAdapter(qualityAdapter);
            setSpinnerSelection(qualitySpinner, config.getPreferredQuality() + "p");
            qualityRow.addView(qualitySpinner, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            layout.addView(qualityRow);
        }

        final List<Manager.InstanceInfo> instances = audioOnly
                ? Manager.getInstance().audioInstancesInfo()
                : Manager.getInstance().videoInstancesInfo();
        if (audioOnly && instances.isEmpty()) {
            Toast.makeText(context, R.string.no_audio_instances, Toast.LENGTH_SHORT).show();
            return;
        }
        final List<Object> instanceItems = new ArrayList<Object>();
        Manager.InstanceInfo autoEntry = new Manager.InstanceInfo();
        autoEntry.host = getString(R.string.auto);
        instanceItems.add(autoEntry);
        String currentApiType = "";
        for (int i = 0; i < instances.size(); i++) {
            Manager.InstanceInfo info = instances.get(i);
            if (!info.name.equals(currentApiType)) {
                currentApiType = info.name;
                instanceItems.add(currentApiType);
            }
            instanceItems.add(info);
        }

        int initialPos = resolvePinnedInstancePosition(instanceItems);
        final Manager.InstanceInfo[] selectedInstance = new Manager.InstanceInfo[] {
                (Manager.InstanceInfo) instanceItems.get(initialPos)
        };

        LinearLayout instanceRow = new LinearLayout(context);
        instanceRow.setOrientation(LinearLayout.HORIZONTAL);
        instanceRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView instanceLabel = new TextView(context);
        instanceLabel.setText(R.string.instance);
        instanceLabel.setTypeface(null, Typeface.BOLD);
        instanceLabel.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        instanceRow.addView(instanceLabel);

        final Button instanceButton = new Button(context);
        instanceButton.setText(selectedInstance[0].host);
        instanceButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                BaseAdapter instanceAdapter = new BaseAdapter() {
                    @Override
                    public int getCount() {
                        return instanceItems.size();
                    }

                    @Override
                    public Object getItem(int position) {
                        return instanceItems.get(position);
                    }

                    @Override
                    public long getItemId(int position) {
                        return position;
                    }

                    @Override
                    public boolean isEnabled(int position) {
                        return instanceItems.get(position) instanceof Manager.InstanceInfo;
                    }

                    @Override
                    public View getView(int position, View convertView, ViewGroup parent) {
                        Object item = instanceItems.get(position);
                        TextView textView = new TextView(context);
                        int padding = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12, getResources().getDisplayMetrics());
                        if (item instanceof String) {
                            textView.setText((String) item);
                            textView.setPadding(padding, padding, padding, padding / 2);
                            textView.setTypeface(null, Typeface.BOLD);
                            textView.setTextColor(android.graphics.Color.WHITE);
                            textView.setBackgroundColor(android.graphics.Color.DKGRAY);
                            textView.setTextSize(12);
                        } else {
                            Manager.InstanceInfo info = (Manager.InstanceInfo) item;
                            textView.setText(info.host);
                            textView.setPadding(padding * 2, padding, padding, padding);
                            textView.setTextSize(16);
                            if (NotPipe.SDK < 11) textView.setTextColor(android.graphics.Color.BLACK);
                        }
                        return textView;
                    }
                };

                new AlertDialog.Builder(context)
                        .setTitle(R.string.select_ins)
                        .setAdapter(instanceAdapter, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                Object selected = instanceItems.get(which);
                                if (selected instanceof Manager.InstanceInfo) {
                                    selectedInstance[0] = (Manager.InstanceInfo) selected;
                                    instanceButton.setText(selectedInstance[0].host);
                                }
                            }
                        })
                        .show();
            }
        });
        instanceRow.addView(instanceButton, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        layout.addView(instanceRow);

        ScrollView scroll = new ScrollView(context);
        scroll.addView(layout);

        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle(audioOnly ? R.string.download_audio : R.string.download)
                .setView(scroll)
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialogInterface, int i) {}
                })
                .setNegativeButton(android.R.string.cancel, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialogInterface, int i) {}
                });
        final AlertDialog dialog = builder.create();
        dialog.show();

        // Override positive button to validate the folder path before dismissing
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String path = folderEdit.getText().toString().trim();
                if (path.length() == 0 || !path.startsWith("/")) {
                    Toast.makeText(context, R.string.invalid_path, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!path.equals(config.getDownloadFolder())) {
                    config.setDownloadFolder(path);
                    ConfigManager.getInstance().saveConfig(config);
                    config = ConfigManager.getInstance().getConfig();
                }
                String selectedQuality = audioOnly
                        ? null : qualities[qualitySpinner.getSelectedItemPosition()];
                Manager.InstanceInfo selected = selectedInstance[0];
                VideoStream pinnedInstance = (!audioOnly && selected != null) ? selected.instance : null;
                AudioStream pinnedAudioInstance = (audioOnly && selected != null) ? selected.audioInstance : null;
                dialog.dismiss();
                if (audioOnly) {
                    startAudioDownload(pinnedAudioInstance);
                } else {
                    startVideoDownload(selectedQuality, pinnedInstance);
                }
            }
        });
    }

    /** Finds the dropdown index of the stream instance currently serving this video. */
    private int resolvePinnedInstancePosition(List<Object> items) {
        String currentHost = videoStream != null ? videoStream.getHost() : null;
        if (currentHost != null) {
            for (int i = 0; i < items.size(); i++) {
                Object item = items.get(i);
                if (item instanceof Manager.InstanceInfo && currentHost.equals(((Manager.InstanceInfo) item).host)) {
                    return i;
                }
            }
        }
        return 0; // Auto
    }

    private void setSpinnerSelection(Spinner spinner, String value) {
        for (int i = 0; i < spinner.getCount(); i++) {
            if (spinner.getItemAtPosition(i).toString().equals(value)) {
                spinner.setSelection(i);
                return;
            }
        }
    }

    private void startVideoDownload(String quality, VideoStream pinnedInstance) {
        if (!VideoStorage.hasWritableStorage(context)) {
            Toast.makeText(context, R.string.storage_unavailable, Toast.LENGTH_LONG).show();
            return;
        }
        userDownloadTask = new UserDownloadTask(quality, pinnedInstance, false, null);
        userDownloadTask.execute(videoId);
    }

    private void startAudioDownload(AudioStream pinnedAudioInstance) {
        if (!VideoStorage.hasWritableStorage(context)) {
            Toast.makeText(context, R.string.storage_unavailable, Toast.LENGTH_LONG).show();
            return;
        }
        userDownloadTask = new UserDownloadTask(null, null, true, pinnedAudioInstance);
        userDownloadTask.execute(videoId);
    }

    private class UserDownloadTask extends AsyncTask<String, Integer, File> {
        private final String quality;
        private final VideoStream pinnedInstance;
        private final boolean audioOnly;
        private final AudioStream pinnedAudioInstance;
        private String resolvedExtension = "m4a";
        private android.app.ProgressDialog progressDialog;
        private String errorMessage = null;
        private boolean isNoSpaceError = false;

        UserDownloadTask(String quality, VideoStream pinnedInstance, boolean audioOnly, AudioStream pinnedAudioInstance) {
            this.quality = quality;
            this.pinnedInstance = pinnedInstance;
            this.audioOnly = audioOnly;
            this.pinnedAudioInstance = pinnedAudioInstance;
        }

        @Override
        protected void onPreExecute() {
            progressDialog = new android.app.ProgressDialog(context);
            progressDialog.setTitle(getString(audioOnly ? R.string.download_audio : R.string.download));
            progressDialog.setMessage(getString(R.string.resolving_stream));
            progressDialog.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
            progressDialog.setMax(100);
            progressDialog.setIndeterminate(true);
            progressDialog.setCancelable(true);
            progressDialog.setButton(DialogInterface.BUTTON_NEGATIVE, context.getString(android.R.string.cancel), new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    cancel(true);
                }
            });
            progressDialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
                @Override
                public void onCancel(DialogInterface dialog) {
                    cancel(true);
                }
            });
            progressDialog.show();
        }

        @Override
        protected File doInBackground(String... params) {
            String targetVideoId = params[0];
            String streamUrl = null;
            int timeout = audioOnly ? 30000 : getTimeoutForQuality(quality);

            try {
                Utils.waitForConnection(context);

                // 1. Resolve the stream URL
                if (audioOnly) {
                    AudioInfo audioInfo = Manager.getInstance().getAudioInfo(targetVideoId, timeout, pinnedAudioInstance, null, null);
                    if (audioInfo != null) {
                        streamUrl = audioInfo.url;
                        if (audioInfo.extension != null && audioInfo.extension.length() > 0) {
                            resolvedExtension = audioInfo.extension;
                        }
                    }
                } else if (pinnedInstance != null) {
                    try {
                        streamUrl = pinnedInstance.getVideoUrl(targetVideoId, quality, timeout);
                    } catch (io.github.notpipeplus.api.ContentUnavailableException e) {
                        e.printStackTrace();
                        errorMessage = e.getMessage();
                        return null;
                    } catch (Exception e) {
                        e.printStackTrace();
                        errorMessage = context.getString(R.string.download_instance_failed, pinnedInstance.getHost());
                        return null;
                    }
                } else if ("360".equals(quality)) {
                    if (video != null && video.videoUrl != null && video.videoUrl.length() > 0) {
                        streamUrl = video.videoUrl;
                    } else {
                        VideoStream stream = Manager.getInstance().resolveVideoStream(api);
                        if (stream != null) {
                            try {
                                streamUrl = stream.getVideoUrl(targetVideoId, "360", timeout);
                            } catch (Exception ignored) {}
                        }
                        if (streamUrl == null) {
                            streamUrl = Manager.getInstance().getVideoUrl(targetVideoId, "360", timeout, null, null);
                        }
                    }
                } else {
                    streamUrl = Manager.getInstance().getVideoUrl(targetVideoId, quality, timeout, null, null);
                }

                if (isCancelled() || streamUrl == null) return null;

                // 2. Destination directory & filename
                String folderPath = config.getDownloadFolder();
                if (folderPath == null || folderPath.trim().length() == 0 || !folderPath.startsWith("/")) {
                    folderPath = Config.DEFAULT_DOWNLOAD_FOLDER;
                }
                File downloadDir = new File(folderPath.trim());
                if (!downloadDir.exists()) downloadDir.mkdirs();

                android.os.StatFs stat = new android.os.StatFs(downloadDir.getPath());
                long availableSpace = (long) stat.getBlockSize() * (long) stat.getAvailableBlocks();
                if (availableSpace < VideoStorage.MIN_FREE_BYTES) {
                    isNoSpaceError = true;
                    return null;
                }

                String sanitizedTitle = (video != null && video.title != null)
                        ? video.title.replaceAll("[\\/:*?\"<>|]", "_").trim()
                        : targetVideoId;
                if (sanitizedTitle.length() == 0) sanitizedTitle = targetVideoId;

                File destinationFile = audioOnly
                        ? new File(downloadDir, sanitizedTitle + "." + resolvedExtension)
                        : new File(downloadDir, sanitizedTitle + "_" + quality + "p.mp4");

                // 3. Download with progress + speed reporting
                HttpClient.downloadToFile(streamUrl, destinationFile.getAbsolutePath(), timeout, new HttpClient.DownloadProgressListener() {
                    private long lastUpdateTime = 0;
                    private long lastUpdateBytes = 0;

                    @Override
                    public boolean onProgress(long bytesDownloaded, long totalBytes) {
                        if (isCancelled()) return false;
                        long currentTime = System.currentTimeMillis();
                        if (lastUpdateTime == 0) {
                            lastUpdateTime = currentTime;
                            lastUpdateBytes = bytesDownloaded;
                            return true;
                        }

                        long timeElapsed = currentTime - lastUpdateTime;
                        if (timeElapsed >= 500) {
                            long bytesSentInInterval = bytesDownloaded - lastUpdateBytes;
                            int speedKB = 0;
                            if (timeElapsed > 0) {
                                speedKB = (int) ((bytesSentInInterval * 1000) / (timeElapsed * 1024));
                            }
                            int percent = -1;
                            if (totalBytes > 0) {
                                percent = (int) ((bytesDownloaded * 100) / totalBytes);
                            }
                            publishProgress(percent, speedKB, (int) (bytesDownloaded / 1024));
                            lastUpdateTime = currentTime;
                            lastUpdateBytes = bytesDownloaded;
                        }
                        return true;
                    }
                });

                if (isCancelled()) return null;
                return destinationFile;

            } catch (Exception e) {
                e.printStackTrace();
                errorMessage = e.getMessage();
                if (e instanceof IOException && errorMessage != null &&
                        (errorMessage.toLowerCase().contains("no space left") || errorMessage.contains("ENOSPC"))) {
                    isNoSpaceError = true;
                }
                return null;
            }
        }

        @Override
        protected void onProgressUpdate(Integer... values) {
            if (destroyed || isCancelled() || progressDialog == null || !progressDialog.isShowing()) return;

            if (progressDialog.isIndeterminate()) {
                progressDialog.setIndeterminate(false);
                progressDialog.setMessage(getString(audioOnly ? R.string.downloading_audio : R.string.downloading));
            }

            if (values.length >= 2) {
                int percent = values[0];
                int speedKB = values[1];
                if (percent >= 0) {
                    progressDialog.setProgress(percent);
                    progressDialog.setMessage(getString(R.string.download_speed_only, speedKB));
                } else if (values.length >= 3) {
                    double downloadedMB = values[2] / 1024.0;
                    progressDialog.setMessage(getString(R.string.download_progress_mb, downloadedMB, speedKB));
                }
            }
        }

        @Override
        protected void onPostExecute(File resultFile) {
            if (progressDialog != null && progressDialog.isShowing()) {
                progressDialog.dismiss();
            }
            if (destroyed || isFinishing()) return;

            if (isNoSpaceError) {
                Toast.makeText(context, R.string.sd_card_space, Toast.LENGTH_LONG).show();
                return;
            }

            if (resultFile != null && resultFile.exists()) {
                Toast.makeText(context, getString(R.string.download_complete, resultFile.getName()), Toast.LENGTH_LONG).show();
                // Notify the media scanner so the video appears in Gallery
                try {
                    sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(resultFile)));
                } catch (Exception ignored) {}
            } else {
                if (errorMessage != null && errorMessage.length() > 0) {
                    Toast.makeText(context, errorMessage, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(context, R.string.download_failed, Toast.LENGTH_SHORT).show();
                }
            }
        }

        @Override
        protected void onCancelled() {
            if (progressDialog != null && progressDialog.isShowing()) {
                progressDialog.dismiss();
            }
        }
    }

    /** Launches an external player for the given video URI. */
    private void launchExternalPlayer(Uri data) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(data, "video/mp4");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
        } catch (Exception e) {
            e.printStackTrace();
        }
        externalPlayerHandler.removeCallbacks(externalPlayerRestoreRunnable);
        externalPlayerHandler.postDelayed(externalPlayerRestoreRunnable, EXTERNAL_PLAYER_RESTORE_DELAY);
    }

    private void showQualityDialog() {
        if (video == null) {
            Toast.makeText(context, R.string.wait_for_load, Toast.LENGTH_SHORT).show();
            return;
        }

        if (video.length > 3600) {
            Toast.makeText(context, R.string.long_360, Toast.LENGTH_LONG).show();
            return;
        }

        String currentQuality = config.getPreferredQuality();
        if (currentQuality == null) {
            currentQuality = "360";
        }

        final String[] displayQualities = getResources().getStringArray(R.array.qualities);
        final String[] qualities = new String[displayQualities.length];
        for (int i = 0; i < displayQualities.length; i++) {
            qualities[i] = displayQualities[i].replace("p", "");
        }

        int checkedItem = 0;
        for (int i = 0; i < qualities.length; i++) {
            if (qualities[i].equals(currentQuality)) {
                checkedItem = i;
                break;
            }
        }

        new AlertDialog.Builder(context)
                .setTitle(R.string.select_quality)
                .setSingleChoiceItems(displayQualities, checkedItem, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        final String selectedQuality = qualities[which];
                        if (selectedQuality.equals(config.getPreferredQuality())) return; // same quality: no reload
                        applyQuality(selectedQuality);
                    }
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    /** Saves the choice, stops playback and re-resolves the stream. */
    private void applyQuality(String newQuality) {
        config.setPreferredQuality(newQuality);
        ConfigManager.getInstance().saveConfig(config);
        config = ConfigManager.getInstance().getConfig();

        resolvedQuality = newQuality;
        videoBufferTimeout = getTimeoutForQuality(newQuality);

        if (videoView != null) {
            rememberPosition();
            resetVideo();
            restoreVideoUI();
        }

        if (video != null) {
            showVideoLoadingUI();
            updateProgressMessage(newQuality);

            if (resolveStreamTask != null) {
                resolveStreamTask.cancel(true);
            }
            if (downloadVideoTask != null) {
                downloadVideoTask.cancel(true);
            }

            if (VideoCache.hasValidStream(videoId, newQuality)) {
                videoUrl = VideoCache.getStreamUrl();
                videoStream = VideoCache.getVideoStreamInstance();
                isUsingMetadataUrl = (videoStream == null);
                proceedPlay(videoUrl);
                return;
            }

            if (config.isConvertVideos() || !"360".equals(newQuality) || video.videoUrl == null || video.videoUrl.length() == 0) {
                isUsingMetadataUrl = false;

                // The instance that served 360p cannot serve 720p/1080p (Piped/Invidious ignore the quality argument)
                ensureInstanceForQuality(newQuality);

                resolveStreamTask = new ResolveStreamTask(videoStream, newQuality);
                resolveStreamTask.execute(videoId, newQuality);
            } else {
                isUsingMetadataUrl = true;
                videoUrl = video.videoUrl;
                VideoCache.putStream(videoId, videoUrl, "360", videoStream);
                proceedPlay(videoUrl);
            }
        }
    }

    private class LoadVideoTask extends AsyncTask<String, Void, Video> {
        private boolean contentUnavailable;

        @Override
        protected Video doInBackground(String... params) {
            try {
                if (isCancelled()) return null;
                return api.getVideo(params[0]);
            } catch (ContentUnavailableException e) {
                contentUnavailable = true;
                e.printStackTrace();
                return null;
            } catch (Exception e) {
                e.printStackTrace();
                return null;
            }
        }

        @Override
        protected void onPostExecute(final Video fetchedVideo) {
            if (destroyed || isFinishing() || isCancelled()) return;
            if (fetchedVideo == null) {
                findViewById(R.id.loading).setVisibility(View.GONE);
                if (contentUnavailable) {
                    Toast.makeText(context, R.string.content_unavailable, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(context, R.string.metadata_fail, Toast.LENGTH_SHORT).show();
                }
                return;
            }

            VideoCache.put(videoId, fetchedVideo, api);
            onVideoDataLoaded(fetchedVideo);
        }
    }

    private class ResolveStreamTask extends AsyncTask<String, String, String> {
        private VideoStream targetInstance;
        private VideoStream[] successInstance = new VideoStream[1];
        private String errorMessage;
        private boolean isFileNotFound;
        private String requestedQuality;
        private String taskQuality;
        private final Manager.InstanceAttemptListener attemptListener = new Manager.InstanceAttemptListener() {
            @Override
            public void onInstanceAttempt(VideoStream instance) {
                publishProgress(instance.getHost());
            }
        };

        ResolveStreamTask(VideoStream targetInstance) {
            this.targetInstance = targetInstance;
        }

        ResolveStreamTask(VideoStream targetInstance, String quality) {
            this.targetInstance = targetInstance;
            this.taskQuality = quality;
        }

        @Override
        protected void onPreExecute() {
            if (targetInstance == null) {
                // Reuse the picked instance only if it serves the quality (a stale 360p-era pick would silently return 360p).
                String quality = taskQuality != null ? taskQuality : config.getPreferredQuality();
                ensureInstanceForQuality(quality);
            } else {
                videoStream = targetInstance;
            }
            if (videoStream != null) {
                updatePlaybackViaText(videoStream.getHost());
            } else {
                updatePlaybackViaText(api.getHost());
            }
        }

        @Override
        protected String doInBackground(String... params) {
            try {
                Utils.waitForConnection(context);
            } catch (IOException e) {
                return null;
            }
            try {
                String id = params[0];
                if (isCancelled()) return null;
                File cachedVideo = getCachedVideoFile(id);
                String quality = params.length > 1 ? params[1] : (taskQuality != null ? taskQuality : (resolvedQuality != null ? resolvedQuality : config.getPreferredQuality()));
                if (quality == null) {
                    quality = "360";
                }
                // Set before any early return so the cached path keeps the right quality metadata.
                requestedQuality = quality;
                if (cachedVideo.exists()) return cachedVideo.getAbsolutePath();
                int timeout = getTimeoutForQuality(quality);
                // A 360p-era instance cannot serve HQ: null it so the Manager iterates the HQ-capable list instead.
                if (targetInstance != null && !config.isConvertVideos()
                        && !"360".equals(quality)
                        && !Manager.getInstance().getHqInstances().contains(targetInstance)) {
                    targetInstance = null;
                }
                VideoStream pinned = targetInstance;
                if (pinned != null) {
                    try {
                        if (config.isConvertVideos() && pinned instanceof Conversion) {
                            if (isCancelled()) return null;
                            return ((Conversion) pinned).getConvUrl(id, Codec.fromIndex(config.getConvertCodec()));
                        }
                        if (isCancelled()) return null;
                        String url = pinned.getVideoUrl(id, quality, timeout);
                        if (successInstance[0] == null) successInstance[0] = pinned;
                        return url;
                    } catch (Exception e) {
                        if (isCancelled()) return null;
                        // Drop it from the conversion list on any failure
                        if (config.isConvertVideos() && pinned instanceof Conversion) {
                            Manager.getInstance().getConversion().remove((Conversion) pinned);
                        }
                        // A single backend failing (including 404) must not abort the fallback chain:
                        // another HQ-capable instance may still serve this quality.
                        pinned = null;
                        if (e instanceof ContentUnavailableException) throw e;
                    }
                }
                if (isCancelled()) return null;
                if (config.isConvertVideos())
                    return Manager.getInstance().getConvUrl(id, quality, Codec.fromIndex(config.getConvertCodec()), pinned, successInstance, attemptListener);
                return Manager.getInstance().getVideoUrl(id, quality, timeout, pinned, successInstance, attemptListener);
            } catch (java.io.FileNotFoundException e) {
                isFileNotFound = true;
                errorMessage = e.getMessage();
                return null;
            } catch (Exception e) {
                errorMessage = e.getMessage();
                return null;
            }
        }

        @Override
        protected void onProgressUpdate(String... values) {
            if (destroyed || isCancelled()) return;
            if (values != null && values.length > 0 && values[0] != null) {
                updatePlaybackViaText(values[0]);
            }
        }

        @Override
        protected void onPostExecute(String resultUrl) {
            if (destroyed || isFinishing() || isCancelled()) return;
            isUsingMetadataUrl = false;

            if (resultUrl != null) {
                if (successInstance[0] != null) {
                    videoStream = successInstance[0];
                }
                VideoCache.putStream(videoId, resultUrl, requestedQuality, videoStream);
                if (VideoStorage.isCachedVideoPath(context, resultUrl)) {
                    updatePlaybackViaText(getString(R.string.cache));
                    proceedPlay(resultUrl);
                } else {
                    if (videoStream != null) updatePlaybackViaText(videoStream.getHost());
                    TextView progressView = (TextView) findViewById(R.id.video_progress);
                    if (config.isConvertVideos()) {
                        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        if (progressView != null) {
                            progressView.setText(R.string.conv_long);
                            progressView.setVisibility(View.VISIBLE);
                        }
                        proceedPlay(resultUrl);
                    } else {
                        proceedPlay(resultUrl);
                    }
                }
            } else if (isFileNotFound) {
                if ("360".equals(requestedQuality)) {
                    resetVideo();
                    restoreVideoUI();
                    if (targetInstance != null) {
                        Manager.getInstance().removeDeadInstance(targetInstance);
                    }
                    Toast.makeText(context, R.string.all_instances_failed, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(context, R.string.no_quality, Toast.LENGTH_SHORT).show();
                    videoBufferTimeout = 60000;
                    if (video != null && video.videoUrl != null && video.videoUrl.length() > 0) {
                        isUsingMetadataUrl = true;
                        updatePlaybackViaText(api.getHost());
                        proceedPlay(video.videoUrl);
                    } else {
                        isUsingMetadataUrl = false;
                        resolveStreamTask = new ResolveStreamTask(null, "360");
                        resolveStreamTask.execute(videoId, "360");
                    }
                }
            } else {
                resetVideo();
                restoreVideoUI();
                updatePlaybackViaText(videoStream != null ? videoStream.getHost() : api.getHost());

                if (errorMessage != null) {
                    Toast.makeText(context, errorMessage, Toast.LENGTH_SHORT).show();
                } else if (targetInstance != null) {
                    Manager.getInstance().removeDeadInstance(targetInstance);
                    Toast.makeText(context, R.string.instance_connect_failed, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(context, R.string.fetch_video_url_failed, Toast.LENGTH_SHORT).show();
                }
            }
        }
    }

    private void proceedPlay(final String targetUrl) {
        String playableUrl = VideoStorage.toPlayableUri(context, targetUrl);
        boolean isLocal = VideoStorage.isCachedVideoPath(context, targetUrl);
        boolean shouldStream = config.isStreamPlayback() || isLocal;

        if (isLocal)
            updatePlaybackViaText(getString(R.string.cache));
        else if (isUsingMetadataUrl)
            updatePlaybackViaText(api.getHost());
        else if (videoStream != null)
            updatePlaybackViaText(videoStream.getHost());

        if (config.isUseExternalPlayer()) {
            if (shouldStream) {
                launchExternalPlayer(Uri.parse(playableUrl));
            } else {
                downloadVideoTask = new DownloadVideoTask();
                downloadVideoTask.execute(targetUrl);
            }
        } else {
            resetVideo();
            videoPlaying = true;

            if (isActivityStopped) {
                // Activity stopped: onResume handles the playback later.
                videoUrl = shouldStream ? playableUrl : null;
                if (!shouldStream) {
                    downloadVideoTask = new DownloadVideoTask();
                    downloadVideoTask.execute(targetUrl);
                }
                return;
            }

            applyOpenCoreLayoutFix();
            attachVideoListeners();

            if (shouldStream) {
                videoUrl = playableUrl;
                videoView.setVisibility(View.VISIBLE);
                loadVideoUri(playableUrl);
            } else {
                videoUrl = null;
                downloadVideoTask = new DownloadVideoTask();
                downloadVideoTask.execute(targetUrl);
            }
        }
    }

    private class DownloadVideoTask extends AsyncTask<String, Integer, File> {
        private TextView progressView;
        private boolean storageUnavailable = false;
        private boolean noSpaceError = false;

        @Override
        protected void onPreExecute() {
            progressView = (TextView) findViewById(R.id.video_progress);
            progressView.setVisibility(View.VISIBLE);
            // Prevent the screen from going to sleep while downloading
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        @Override
        protected File doInBackground(String... params) {
            try {
                String downloadUrl = params[0];
                File videoFile = VideoStorage.getDownloadFile(context, videoId);
                if (videoFile == null) {
                    storageUnavailable = !VideoStorage.hasWritableStorage(context);
                    noSpaceError = !storageUnavailable;
                    return null;
                }
                if (!videoFile.exists()) {
                    int timeout = config.isConvertVideos() ? HttpClient.CONVERSION_TIMEOUT : videoBufferTimeout;
                    HttpClient.downloadToFile(downloadUrl, videoFile.getAbsolutePath(), timeout, new HttpClient.DownloadProgressListener() {
                        private long lastUpdateTime = 0;
                        private long lastUpdateBytes = 0;

                        @Override
                        public boolean onProgress(final long bytesDownloaded, final long totalBytes) {
                            if (isCancelled()) return false;

                            // "Converting..." until data actually flows
                            if (bytesDownloaded == 0) return true;

                            long currentTime = System.currentTimeMillis();
                            if (lastUpdateTime == 0) {
                                lastUpdateTime = currentTime;
                                lastUpdateBytes = bytesDownloaded;
                                return true;
                            }

                            long timeElapsed = currentTime - lastUpdateTime;
                            if (timeElapsed >= 500) {
                                long bytesSentInInterval = bytesDownloaded - lastUpdateBytes;
                                int speedKB = 0;
                                if (timeElapsed > 0) {
                                    speedKB = (int) ((bytesSentInInterval * 1000) / (timeElapsed * 1024));
                                }
                                int percent = -1;
                                if (totalBytes > 0) {
                                    percent = (int) ((bytesDownloaded * 100) / totalBytes);
                                }

                                // progress, speed and total KB
                                publishProgress(percent, speedKB, (int) (bytesDownloaded / 1024));

                                lastUpdateTime = currentTime;
                                lastUpdateBytes = bytesDownloaded;
                            }
                            return true;
                        }
                    });
                }
                if (isCancelled()) return null;
                return videoFile;
            } catch (Exception e) {
                e.printStackTrace();
                String msg = e.getMessage();
                if (e instanceof IOException && msg != null &&
                        (msg.toLowerCase().contains("no space left") || msg.contains("ENOSPC"))) {
                    noSpaceError = true;
                }
                return null;
            }
        }

        @Override
        protected void onProgressUpdate(Integer... values) {
            if (values.length >= 2) {
                int percent = values[0];
                int speedKB = values[1];
                if (percent >= 0) {
                    progressView.setText(getString(R.string.download_progress_percent, percent, speedKB));
                } else {
                    if (values.length >= 3) {
                        double downloadedMB = values[2] / 1024.0;
                        progressView.setText(String.format(getString(R.string.download_progress_mb), downloadedMB, speedKB));
                    } else {
                        progressView.setText(getString(R.string.download_speed, speedKB));
                    }
                }
            } else if (values.length == 1) {
                progressView.setText(getString(R.string.percent, values[0]));
            }
        }

        @Override
        protected void onCancelled() {
            // Download aborted
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (progressView != null) {
                progressView.setVisibility(View.GONE);
            }
        }

        @Override
        protected void onPostExecute(File videoFile) {
            if (isCancelled()) return;
            if (progressView != null) progressView.setVisibility(View.GONE);

            if (storageUnavailable) {
                resetVideo(); restoreVideoUI();
                Toast.makeText(context, R.string.storage_unavailable, Toast.LENGTH_LONG).show();
                return;
            } else if (noSpaceError) {
                resetVideo(); restoreVideoUI();
                Toast.makeText(context, R.string.storage_space, Toast.LENGTH_LONG).show();
                return;
            }

            if (videoFile != null) {
                String playableUrl = VideoStorage.toPlayableUri(context, videoFile.getAbsolutePath());
                if (config.isUseExternalPlayer()) {
                    launchExternalPlayer(Uri.parse(playableUrl));
                } else {
                    resetVideo();
                    videoUrl = playableUrl;
                    videoPlaying = true;
                    if (isActivityStopped) return;
                    applyOpenCoreLayoutFix();
                    attachVideoListeners();

                    videoView.setVisibility(View.VISIBLE);
                    loadVideoUri(videoUrl);
                }
            } else {
                handleStreamFailure(false, getString(R.string.download_failed_retries));
            }
        }
    }

    // --- Subtitles UI (track list once per video, VTT once per track) ---

    /** Opens the picker, fetching the track list on first open. */
    private void showSubtitlesDialog() {
        if (video == null) {
            Toast.makeText(context, R.string.metadata_fail, Toast.LENGTH_SHORT).show();
            return;
        }
        if (subtitleTracks != null) {
            buildSubtitlesDialog();
            return;
        }
        if (subtitlesTaskRunning) return;
        subtitlesTaskRunning = true;
        Toast.makeText(context, R.string.subtitles_loading, Toast.LENGTH_SHORT).show();
        loadSubtitlesTask = new LoadSubtitlesTask();
        loadSubtitlesTask.execute(videoId);
    }

    /** Builds the "Off" + track picker with the active track preselected. */
    private void buildSubtitlesDialog() {
        if (subtitleTracks == null || isFinishing()) return;
        final List<SubtitleTrack> tracks = subtitleTracks;
        final String[] labels = new String[tracks.size() + 1];
        labels[0] = getString(R.string.subtitles_off);
        int checked = 0;
        for (int i = 0; i < tracks.size(); i++) {
            String label = tracks.get(i).label;
            if (label == null || label.length() == 0) label = tracks.get(i).code;
            labels[i + 1] = label;
            if (activeSubtitleTrack != null && activeSubtitleTrack.url.equals(tracks.get(i).url)) {
                checked = i + 1;
            }
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.subtitles)
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        if (which == 0) {
                            disableSubtitles();
                        } else {
                            selectSubtitles(tracks.get(which - 1));
                        }
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Turns the subtitle overlay off and stops its ticker. */
    private void disableSubtitles() {
        activeSubtitleTrack = null;
        subtitles = null;
        lastSubtitleText = null;
        stopSubtitleTicker();
        if (subtitleView != null) subtitleView.setVisibility(View.GONE);
    }

    /** Activates the track: the VTT is downloaded once, racing several candidate URLs. */
    private void selectSubtitles(final SubtitleTrack track) {
        activeSubtitleTrack = track;
        // Drop any previous cues while the new file downloads.
        subtitles = null;
        lastSubtitleText = null;
        if (subtitleView != null) subtitleView.setVisibility(View.GONE);
        String label = track.label != null && track.label.length() > 0 ? track.label : track.code;
        Toast.makeText(context, label, Toast.LENGTH_SHORT).show();
        loadVttTask = new LoadVttTask();
        loadVttTask.execute(buildVttCandidates(track));
    }

    /** Invidious caption fallbacks tried per selected track. */
    private static final int MAX_CAPTION_FALLBACKS = 12;

    /** Timeout of the solo fast-path download (remembered winner). */
    private static final int VTT_FAST_TIMEOUT_MS = 3500;
    /** Per-candidate timeout inside the parallel race. */
    private static final int VTT_RACE_TIMEOUT_MS = 7000;
    /** Global budget of the race wave. */
    private static final long VTT_RACE_TOTAL_MS = 10000;

    /** Candidate URLs for one track: remembered winner, the advertised URL (+ http downgrade) */
    private String[] buildVttCandidates(SubtitleTrack track) {
        List<String> urls = new ArrayList<String>();
        // 0. Remembered winner first (solo fast path in LoadVttTask).
        String winnerBase = Manager.rememberedInvidiousCaptionBase();
        if (videoId != null && videoId.length() > 0 && winnerBase != null && winnerBase.length() > 0) {
            String b = winnerBase;
            while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
            if (Manager.rememberedInvidiousCaptionLabel() && track.label != null && track.label.length() > 0) {
                addUnique(urls, b + "/api/v1/captions/" + videoId + "?label=" + encode(track.label));
            }
            if (track.code != null && track.code.length() > 0) {
                addUnique(urls, b + "/api/v1/captions/" + videoId + "?lang=" + encode(track.code));
            }
        }
        String url = track.url == null ? "" : track.url;
        if (url.startsWith("http") && url.indexOf("youtube.com/api/timedtext") == -1) {
            urls.add(ensureVttFormat(url));
            // Same proxy over plain http (legacy-TLS escape hatch)
            String down = Manager.httpDowngrade(ensureVttFormat(url));
            if (down != null) addUnique(urls, down);
        }
        if (videoId != null && videoId.length() > 0) {
            List<String> invList = config.getInvidiousInstances();
            int used = 0;
            for (int i = 0; i < invList.size() && used < MAX_CAPTION_FALLBACKS; i++) {
                String base = invList.get(i);
                if (base == null) continue;
                String b = base.trim();
                while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
                if (b.length() == 0) continue;
                used++;
                if (track.label != null && track.label.length() > 0) {
                    addUnique(urls, b + "/api/v1/captions/" + videoId + "?label=" + encode(track.label));
                }
                if (track.code != null && track.code.length() > 0) {
                    addUnique(urls, b + "/api/v1/captions/" + videoId + "?lang=" + encode(track.code));
                }
            }
        }
        return urls.toArray(new String[urls.size()]);
    }

    /** Extracts the "http://host[:port]" prefix of an Invidious captions URL, or null when the URL is not one. */
    private static String invidiousCaptionsBase(String url) {
        if (url == null) return null;
        int idx = url.indexOf("/api/v1/captions/");
        if (idx == -1) return null;
        String base = url.substring(0, idx);
        if (base.startsWith("http://") || base.startsWith("https://")) return base;
        return null;
    }

    /** Append-only list add that keeps the candidate chain duplicate-free. */
    private static void addUnique(List<String> urls, String url) {
        for (int i = 0; i < urls.size(); i++) {
            if (urls.get(i).equals(url)) return;
        }
        urls.add(url);
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s.replace(' ', '+'); // UTF-8 always exists
        }
    }

    /** Asks for WebVTT (fmt=vtt), the only format the renderer parses. */
    private static String ensureVttFormat(String url) {
        if (url.indexOf("timedtext") == -1) return url;
        if (url.contains("fmt=ttml")) return url.replace("fmt=ttml", "fmt=vtt");
        if (url.indexOf("fmt=") == -1) {
            return url + (url.indexOf('?') != -1 ? "&" : "?") + "fmt=vtt";
        }
        return url;
    }

    /** Lazily creates the caption overlay inside the video frame.
     *  YouTube-style: a near-opaque black box hugging the text (not a
     *  full-width band, no rounded corners), white centered text on top,
     *  bottom-centered with a small margin. Same treatment ExoPlayer's
     *  CaptionStyleCompat and NewPipe settle on. */
    private void ensureSubtitleView() {
        if (subtitleView != null) return;
        subtitleView = new TextView(context);
        subtitleView.setTextColor(Color.WHITE);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        subtitleView.setGravity(android.view.Gravity.CENTER);
        // ~75% black, like YouTube's caption background; square corners.
        android.graphics.drawable.GradientDrawable box =
                new android.graphics.drawable.GradientDrawable();
        box.setColor(0xC0000000);
        box.setCornerRadius(0f);
        subtitleView.setBackgroundDrawable(box);
        int pad = (int) (8 * densityScale());
        subtitleView.setPadding(pad, pad / 2, pad, pad / 2);
        // Keep the box from hugging the screen edge on long lines (YouTube caps caption width too).
        subtitleView.setMaxWidth(getResources().getDisplayMetrics().widthPixels - 2 * pad);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = pad;
        subtitleView.setLayoutParams(lp);
        videoFrame.addView(subtitleView);
    }

    private float densityScale() {
        return getResources().getDisplayMetrics().density;
    }

    private void startSubtitleTicker() {
        subtitleHandler.removeCallbacks(subtitleTick);
        subtitleHandler.postDelayed(subtitleTick, 300);
    }

    private void stopSubtitleTicker() {
        subtitleHandler.removeCallbacks(subtitleTick);
    }

    /** Fetches the caption tracks (once per video). */
    private class LoadSubtitlesTask extends AsyncTask<String, Void, List<SubtitleTrack>> {
        @Override
        protected List<SubtitleTrack> doInBackground(String... params) {
            try {
                if (isCancelled()) return null;
                // 1. Piped: healthy list, definitive even when empty.
                List<SubtitleTrack> piped = Manager.getInstance().getPipedSubtitles(params[0]);
                if (piped != null) return piped;
                // 2.
                return api.getSubtitles(params[0]);
            } catch (Exception e) {
                e.printStackTrace();
                return null;
            }
        }

        @Override
        protected void onPostExecute(List<SubtitleTrack> result) {
            subtitlesTaskRunning = false;
            if (destroyed || isFinishing() || isCancelled()) return;
            if (result == null) {
                Toast.makeText(context, R.string.subtitles_error, Toast.LENGTH_LONG).show();
                return;
            }
            subtitleTracks = result;
            if (subtitleTracks.isEmpty()) {
                Toast.makeText(context, R.string.no_subtitles, Toast.LENGTH_LONG).show();
                return;
            }
            buildSubtitlesDialog();
        }
    }

    /** Downloads the VTT: remembered winner solo (fast path), then one parallel race over all candidates. */
    private class LoadVttTask extends AsyncTask<String, Void, VttSubtitles> {
        @Override
        protected VttSubtitles doInBackground(String... params) {
            if (isCancelled()) return null;
            // 1. Solo fast path: remembered winner, short budget.
            String rememberedBase = Manager.rememberedInvidiousCaptionBase();
            if (rememberedBase != null && params.length > 0) {
                String first = params[0];
                String base = invidiousCaptionsBase(first);
                if (base != null && base.equals(rememberedBase)) {
                    VttSubtitles fast = tryFetchVtt(first, VTT_FAST_TIMEOUT_MS);
                    if (fast != null && fast.size() > 0) {
                        recordVttWinner(first);
                        return fast;
                    }
                }
            }
            if (isCancelled()) return null;
            // 2. One parallel wave over every candidate left.
            String[] winnerUrl = new String[1];
            VttSubtitles parsed = raceVttCandidates(params, VTT_RACE_TOTAL_MS, VTT_RACE_TIMEOUT_MS,
                    winnerUrl, this);
            if (parsed != null && parsed.size() > 0) {
                if (winnerUrl[0] != null) recordVttWinner(winnerUrl[0]);
                return parsed;
            }
            if (isCancelled()) return null;
            return fetchPipedVtt();
        }

        @Override
        protected void onPostExecute(VttSubtitles parsed) {
            if (destroyed || isFinishing() || isCancelled()) return;
            if (parsed == null || parsed.size() == 0) {
                activeSubtitleTrack = null;
                Toast.makeText(context, R.string.subtitles_error, Toast.LENGTH_LONG).show();
                return;
            }
            subtitles = parsed;
            lastSubtitleText = null;
            startSubtitleTicker();
        }
    }

    /** Stores a winning Invidious captions endpoint for the next load. */
    private static void recordVttWinner(String url) {
        String base = invidiousCaptionsBase(url);
        if (base == null) return; // advertised Piped URLs are not reusable
        Manager.rememberInvidiousCaptionWinner(base, url.indexOf("?label=") != -1);
    }

    /** Parallel download wave: every candidate starts at once, the first body that parses wins. */
    private VttSubtitles raceVttCandidates(String[] urls, final long totalBudgetMs, final long requestTimeoutMs,
            final String[] winnerUrl, AsyncTask<?, ?, ?> task) {
        if (urls == null || urls.length == 0) return null;
        final VttSubtitles[] winner = new VttSubtitles[1];
        final String[] winnerCandidate = winnerUrl != null ? winnerUrl : new String[1];
        final java.util.concurrent.atomic.AtomicInteger finished =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final Object lock = new Object();
        final int total = urls.length;
        for (int i = 0; i < total; i++) {
            final String url = urls[i];
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try {
                        VttSubtitles v = tryFetchVtt(url, (int) requestTimeoutMs);
                        if (v != null && v.size() > 0) {
                            synchronized (lock) {
                                if (winner[0] == null) {
                                    winner[0] = v;
                                    winnerCandidate[0] = url;
                                }
                            }
                        }
                    } finally {
                        finished.incrementAndGet();
                        synchronized (lock) {
                            lock.notifyAll();
                        }
                    }
                }
            }, "vtt-race");
            t.setPriority(Thread.NORM_PRIORITY - 1);
            t.start();
        }
        long deadline = System.currentTimeMillis() + totalBudgetMs;
        synchronized (lock) {
            while (winner[0] == null && finished.get() < total
                    && System.currentTimeMillis() < deadline && !task.isCancelled()) {
                try {
                    lock.wait(250);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
        return winner[0];
    }

    /** Last resort: the live Piped list of this video plus the body of the track matching the selected language. */
    private VttSubtitles fetchPipedVtt() {
        if (videoId == null || videoId.length() == 0 || activeSubtitleTrack == null) return null;
        List<SubtitleTrack> pipedTracks;
        try {
            pipedTracks = Manager.getInstance().getPipedSubtitles(videoId);
        } catch (Exception e) {
            return null;
        }
        if (pipedTracks == null || pipedTracks.isEmpty()) return null;
        String code = activeSubtitleTrack.code;
        boolean hasCode = code != null && code.length() > 0;
        // Pass 1: every route of the language (Piped lists auto and manual as separate tracks).
        if (hasCode) {
            for (int i = 0; i < pipedTracks.size(); i++) {
                SubtitleTrack t = pipedTracks.get(i);
                if (!code.equals(t.code)) continue;
                VttSubtitles parsed = tryFetchVttWithDowngrade(t.url);
                if (parsed != null) return parsed;
            }
            // Pass 2: same primary language ("en-GB" -> accept "en").
            int dash = code.indexOf('-');
            if (dash > 0) {
                String primary = code.substring(0, dash);
                for (int i = 0; i < pipedTracks.size(); i++) {
                    SubtitleTrack t = pipedTracks.get(i);
                    if (t.code == null || !t.code.startsWith(primary)) continue;
                    VttSubtitles parsed = tryFetchVttWithDowngrade(t.url);
                    if (parsed != null) return parsed;
                }
            }
        } else {
            // The selected track carried no language code: take the first body that parses.
            for (int i = 0; i < pipedTracks.size(); i++) {
                VttSubtitles parsed = tryFetchVttWithDowngrade(pipedTracks.get(i).url);
                if (parsed != null) return parsed;
            }
        }
        return null;
    }

    /** One candidate VTT download; null when the body does not yield cues. */
    private VttSubtitles tryFetchVtt(String url, int timeoutMs) {
        if (url == null || url.length() == 0) return null;
        try {
            HttpRequest req = new HttpRequest(url);
            String vtt = HttpClient.executeToString(req, timeoutMs);
            VttSubtitles parsed = VttSubtitles.parse(vtt);
            if (parsed != null && parsed.size() > 0) return parsed;
        } catch (Exception ignored) {
        }
        return null;
    }

    /** tryFetchVtt plus the plain-http escape hatch of the same URL. */
    private VttSubtitles tryFetchVttWithDowngrade(String url) {
        if (url == null || url.length() == 0) return null;
        VttSubtitles parsed = tryFetchVtt(url, VTT_RACE_TIMEOUT_MS);
        if (parsed != null) return parsed;
        String down = Manager.httpDowngrade(url);
        if (down != null) parsed = tryFetchVtt(down, VTT_RACE_TIMEOUT_MS);
        return parsed;
    }

    private class LoadCommentsTask extends AsyncTask<String, Void, CommentsPage> {
        private boolean commentsUnavailable;

        @Override
        protected CommentsPage doInBackground(String... params) {
            try {
                if (isCancelled()) return null;
                // First page + the URL of the next one (paginated comments).
                return api.getCommentsPage(params[0]);
            } catch (ContentUnavailableException e) {
                // No/disabled comments (e.g. made for kids): not an error.
                commentsUnavailable = true;
                return null;
            } catch (Exception e) {
                // Frontends without pagination (custom configs): the plain comments call still works, just without infinite scroll.
                try {
                    List<Comment> flat = api.getComments(params[0]);
                    if (flat != null) {
                        return new CommentsPage(flat, null, Comment.BACKEND_INVIDIOUS);
                    }
                } catch (ContentUnavailableException e2) {
                    commentsUnavailable = true;
                } catch (Exception ignored) {
                }
                return null;
            }
        }

        @Override
        protected void onPostExecute(CommentsPage result) {
            if (isCancelled()) return;
            TextView noCommentsView = (TextView) findViewById(R.id.no_comments);

            if (result != null) {
                comments.clear();
                comments.addAll(result.comments);
                sortPinnedFirst(comments);
                commentsAdapter.notifyDataSetChanged();
                commentsLoaded = true;
                commentsMoreUrl = result.moreUrl;
                commentsBackend = result.backend;
                commentsMoreLoading = false;

                if (noCommentsView != null) {
                    noCommentsView.setText(R.string.no_comments);
                    noCommentsView.setClickable(false);
                    if (comments.isEmpty()) {
                        noCommentsView.setVisibility(View.VISIBLE);
                    } else {
                        noCommentsView.setVisibility(View.GONE);
                    }
                }
            } else if (commentsUnavailable) {
                commentsLoaded = true;
                if (noCommentsView != null) {
                    noCommentsView.setText(R.string.no_comments);
                    noCommentsView.setClickable(false);
                    noCommentsView.setVisibility(View.VISIBLE);
                }
            } else {
                // All instances failed: offer a tappable retry.
                if (noCommentsView != null) {
                    noCommentsView.setText(R.string.comments_error);
                    noCommentsView.setVisibility(View.VISIBLE);
                    noCommentsView.setOnClickListener(new View.OnClickListener() {
                        public void onClick(View v) {
                            v.setVisibility(View.GONE);
                            commentsLoading.setVisibility(View.VISIBLE);
                            loadCommentsTask = new LoadCommentsTask();
                            loadCommentsTask.execute(videoId);
                        }
                    });
                }
            }
            commentsLoading.setVisibility(View.GONE);

            triggerLayoutFix(commentsList);
        }
    }

    /** Fetches and appends the next comments page (infinite comments). */
    private class LoadMoreCommentsTask extends AsyncTask<String, Void, CommentsPage> {
        @Override
        protected CommentsPage doInBackground(String... params) {
            try {
                HttpRequest req = new HttpRequest(params[0]);
                String body = HttpClient.executeToString(req, 15000);
                return Manager.getInstance().parseMoreComments(commentsBackend, body, videoId);
            } catch (Exception e) {
                e.printStackTrace();
                return null;
            }
        }

        @Override
        protected void onPostExecute(CommentsPage result) {
            commentsMoreLoading = false;
            if (isCancelled() || isFinishing()) return;
            if (result == null) {
                // Network hiccup: keep the URL so scrolling retries.
                return;
            }
            if (result.comments != null && !result.comments.isEmpty()) {
                // Skip comments already on screen (backend pages can repeat a few rows).
                int added = 0;
                for (int i = 0; i < result.comments.size(); i++) {
                    Comment c = result.comments.get(i);
                    boolean duplicate = false;
                    for (int j = comments.size() - 1; j >= 0 && j >= comments.size() - 60; j--) {
                        Comment seen = comments.get(j);
                        if (seen.channel != null && seen.channel.equals(c.channel)
                                && seen.content != null && seen.content.equals(c.content)) {
                            duplicate = true;
                            break;
                        }
                    }
                    if (!duplicate) {
                        comments.add(c);
                        added++;
                    }
                }
                if (added > 0) {
                    commentsAdapter.notifyDataSetChanged();
                    triggerLayoutFix(commentsList);
                }
            }
            commentsMoreUrl = result.moreUrl;
        }
    }

    // --- Comment replies (NewPipe-style inline expand/collapse) ---

    /** Expands or collapses the replies of one comment. */
    private void toggleCommentReplies(Comment parent) {
        if (parent == null || commentsAdapter == null || isFinishing()) return;
        if (parent.repliesShown) {
            int idx = comments.indexOf(parent);
            if (idx >= 0) {
                int i = idx + 1;
                while (i < comments.size() && comments.get(i).isReply) {
                    comments.remove(i);
                }
            }
            parent.repliesShown = false;
            commentsAdapter.notifyDataSetChanged();
            return;
        }
        // Legacy Invidious: replies came inline with the comment.
        if (parent.preloadedReplies != null && !parent.preloadedReplies.isEmpty()) {
            insertCommentReplies(parent, parent.preloadedReplies);
            return;
        }
        if (parent.repliesUrl == null || parent.repliesUrl.length() == 0 || parent.repliesLoading) {
            return; // advertised count without a usable continuation
        }
        parent.repliesLoading = true;
        commentsAdapter.notifyDataSetChanged(); // "Loading replies..."
        loadRepliesTask = new LoadRepliesTask();
        loadRepliesTask.execute(parent);
    }

    /** Inserts reply rows under their parent and refreshes the list. */
    private void insertCommentReplies(Comment parent, List<Comment> replies) {
        parent.repliesLoading = false;
        if (replies == null || replies.isEmpty()) {
            // Definitive empty answer: drop the toggle. Null (network failure) keeps the count so tapping retries.
            if (replies != null) parent.replyCount = 0;
            commentsAdapter.notifyDataSetChanged();
            return;
        }
        int idx = comments.indexOf(parent);
        if (idx < 0) return; // parent no longer displayed

        // Replace any previously inserted replies of this parent.
        int i = idx + 1;
        while (i < comments.size() && comments.get(i).isReply) {
            comments.remove(i);
        }
        for (int r = 0; r < replies.size(); r++) {
            Comment reply = replies.get(r);
            reply.isReply = true;
            comments.add(idx + 1 + r, reply);
        }
        parent.repliesShown = true;
        commentsAdapter.notifyDataSetChanged();
        triggerLayoutFix(commentsList);
    }

    /** Fetches and parses one replies page in the background. */
    private class LoadRepliesTask extends AsyncTask<Comment, Void, List<Comment>> {
        private Comment parent;

        @Override
        protected List<Comment> doInBackground(Comment... params) {
            parent = params[0];
            try {
                HttpRequest req = new HttpRequest(parent.repliesUrl);
                String body = HttpClient.executeToString(req, 15000);
                return Manager.getInstance().parseCommentReplies(parent.backend, body);
            } catch (Exception e) {
                e.printStackTrace();
                return null;
            }
        }

        @Override
        protected void onPostExecute(List<Comment> result) {
            if (destroyed || isCancelled() || isFinishing()) return;
            if (parent == null) return;
            insertCommentReplies(parent, result);
        }
    }

    private class LoadRelatedTask extends AsyncTask<String, Void, List<VideoInfo>> {
        @Override
        protected List<VideoInfo> doInBackground(String... params) {
            try {
                if (isCancelled()) return null;
                return api.getRelated(params[0]);
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        protected void onPostExecute(List<VideoInfo> result) {
            if (isCancelled()) return;
            TextView noRelatedView = (TextView) findViewById(R.id.no_related);
            if (result != null) {
                relatedVideos.clear();
                relatedVideos.addAll(result);
                relatedAdapter.notifyDataSetChanged();
                relatedLoaded = true;
                if (noRelatedView != null) {
                    if (relatedVideos.isEmpty()) {
                        noRelatedView.setVisibility(View.VISIBLE);
                    } else {
                        noRelatedView.setVisibility(View.GONE);
                    }
                }
            } else {
                if (noRelatedView != null) noRelatedView.setVisibility(View.GONE);
            }
            relatedLoading.setVisibility(View.GONE);
            triggerLayoutFix(relatedList);
        }
    }
}