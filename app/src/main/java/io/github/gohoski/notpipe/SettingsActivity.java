package io.github.gohoski.notpipe;

import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.AsyncTask;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

import io.github.gohoski.notpipe.api.Manager;
import io.github.gohoski.notpipe.config.Config;
import io.github.gohoski.notpipe.config.ConfigManager;
import io.github.gohoski.notpipe.ui.InstanceSection;
import io.github.gohoski.notpipe.util.InstancesUpdater;

/** Settings activity for managing API instances and app settings. */
public class SettingsActivity extends Activity implements InstancesUpdater.OnInstancesUpdatedListener {
    /** Minutes offered by the feed auto-update interval spinner. */
    private static final int[] FEED_INTERVAL_MINUTES = { 15, 30, 60, 180, 360, 720, 1440 };
    /** CheckBox ids in the same order as Config.SPONSOR_CATEGORIES. */
    private static final int[] SPONSOR_CATEGORY_IDS = {
            R.id.sponsor_cat_sponsor,
            R.id.sponsor_cat_selfpromo,
            R.id.sponsor_cat_interaction,
            R.id.sponsor_cat_intro,
            R.id.sponsor_cat_outro,
            R.id.sponsor_cat_music_offtopic,
            R.id.sponsor_cat_preview,
            R.id.sponsor_cat_filler
    };

    private LinearLayout apiInstancesContainer;
    private Button showInstancesButton;
    private CheckBox updateInstancesChk, streamPlaybackChk, convertVideosChk, asyncUriChk;
    private CheckBox fullscreenRotateChk;
    private CheckBox hideShortsRecChk, hideShortsSubsChk;
    private EditText shortLengthEdit;
    private Button clearCacheButton;
    private CheckBox autoClearCacheChk;
    private View autoClearCacheDesc;
    private LinearLayout updateInstancesLayout, convertLayout, feedIntervalLayout;
    private EditText instancesUrlEdit;
    private Spinner updateFreqSpinner, playerSpinner, codecSpinner;
    private Spinner qualitySpinner;
    private Spinner feedModeSpinner, feedIntervalSpinner;
    private CheckBox hidePopularChk;
    private CheckBox sponsorBlockChk;
    private LinearLayout sponsorCategoriesContainer;
    private CheckBox[] sponsorCategoryChecks;
    private InstanceSection invidiousSection;
    private InstanceSection ytApiLegacySection;
    private InstanceSection yt2009Section;
    private InstanceSection pipedSection;
    private InstanceSection typetypeSection;

    private ConfigManager configManager;
    private Config config;
    private Context context;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        context = this;
        configManager = ConfigManager.getInstance();
        config = configManager.getConfig();

        apiInstancesContainer = (LinearLayout) findViewById(R.id.apiInstancesContainer);
        showInstancesButton = (Button) findViewById(R.id.show_instances_btn);
        clearCacheButton = (Button) findViewById(R.id.clear_cache_btn);
        autoClearCacheChk = (CheckBox) findViewById(R.id.auto_clear_cache_chk);
        autoClearCacheDesc = findViewById(R.id.auto_clear_cache_desc);
        updateInstancesChk = (CheckBox) findViewById(R.id.update_chk);
        updateInstancesLayout = (LinearLayout) findViewById(R.id.update_instances);
        instancesUrlEdit = (EditText) findViewById(R.id.instances_url);
        updateFreqSpinner = (Spinner) findViewById(R.id.update_spinner);
        playerSpinner = (Spinner) findViewById(R.id.player_spinner);
        streamPlaybackChk = (CheckBox) findViewById(R.id.stream_playback_chk);
        qualitySpinner = (Spinner) findViewById(R.id.quality_spinner);
        codecSpinner = (Spinner) findViewById(R.id.codec_spinner);
        convertVideosChk = (CheckBox) findViewById(R.id.convert_chk);
        convertLayout = (LinearLayout) findViewById(R.id.codec_layout);
        asyncUriChk = (CheckBox) findViewById(R.id.async_uri_chk);
        fullscreenRotateChk = (CheckBox) findViewById(R.id.fullscreen_rotate_chk);
        feedModeSpinner = (Spinner) findViewById(R.id.feed_mode_spinner);
        feedIntervalSpinner = (Spinner) findViewById(R.id.feed_interval_spinner);
        feedIntervalLayout = (LinearLayout) findViewById(R.id.feed_interval_layout);
        hidePopularChk = (CheckBox) findViewById(R.id.hide_popular_chk);
        hideShortsRecChk = (CheckBox) findViewById(R.id.hide_shorts_rec_chk);
        hideShortsSubsChk = (CheckBox) findViewById(R.id.hide_shorts_subs_chk);
        shortLengthEdit = (EditText) findViewById(R.id.short_length_edit);
        sponsorBlockChk = (CheckBox) findViewById(R.id.sponsor_block_chk);
        sponsorCategoriesContainer = (LinearLayout) findViewById(R.id.sponsor_categories_container);

        hideShortsRecChk.setChecked(config.isHideShortsRecommendations());
        hideShortsSubsChk.setChecked(config.isHideShortsSubscriptions());
        shortLengthEdit.setText(String.valueOf(config.getShortLengthSeconds()));

        sponsorCategoryChecks = new CheckBox[SPONSOR_CATEGORY_IDS.length];
        List<String> sponsorCategories = config.getSponsorBlockCategories();
        for (int i = 0; i < SPONSOR_CATEGORY_IDS.length; i++) {
            CheckBox box = (CheckBox) findViewById(SPONSOR_CATEGORY_IDS[i]);
            sponsorCategoryChecks[i] = box;
            if (box != null && sponsorCategories != null) {
                box.setChecked(sponsorCategories.contains(Config.SPONSOR_CATEGORIES[i]));
            }
        }
        sponsorBlockChk.setChecked(config.isSponsorBlockEnabled());
        updateSponsorCategoriesEnabled(sponsorBlockChk.isChecked());
        sponsorBlockChk.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                updateSponsorCategoriesEnabled(isChecked);
            }
        });

        // The auto-update interval row only makes sense for the interval mode; hide it otherwise to keep the settings screen short.
        feedModeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                feedIntervalLayout.setVisibility(
                        position == Config.FEED_REFRESH_INTERVAL ? View.VISIBLE : View.GONE);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                feedIntervalLayout.setVisibility(View.GONE);
            }
        });

        updateInstancesChk.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                updateInstancesLayout.setVisibility(isChecked ? View.VISIBLE : View.GONE);
            }
        });
        convertVideosChk.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (isChecked) {
                    convertLayout.setVisibility(View.VISIBLE);
                    setSpinnerSelection(qualitySpinner, "360p");
                    playerSpinner.setSelection(0);
                    qualitySpinner.setEnabled(false);
                } else {
                    convertLayout.setVisibility(View.GONE);
                    qualitySpinner.setEnabled(true);
                    if (NotPipe.SDK < 11) {
                        playerSpinner.setSelection(1);
                    }
                }
            }
        });

        streamPlaybackChk.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                // Cache controls only make sense when videos are actually downloaded
                setCacheControlsVisibility(isChecked ? View.GONE : View.VISIBLE);
            }
        });

        updateInstancesChk.setChecked(config.isUpdateInstancesFromUrl());
        updateInstancesLayout.setVisibility(config.isUpdateInstancesFromUrl() ? View.VISIBLE : View.GONE);
        instancesUrlEdit.setText(config.getInstancesUpdateUrl());
        updateFreqSpinner.setSelection(config.getUpdateFrequency());
        playerSpinner.setSelection(config.isUseExternalPlayer() ? 1 : 0);
        streamPlaybackChk.setChecked(config.isStreamPlayback());
        autoClearCacheChk.setChecked(config.isAutoClearCache());
        setCacheControlsVisibility(config.isStreamPlayback() ? View.GONE : View.VISIBLE);
        setSpinnerSelection(qualitySpinner, config.getPreferredQuality() + "p");
        convertVideosChk.setChecked(config.isConvertVideos());
        codecSpinner.setSelection(config.getConvertCodec());
        asyncUriChk.setChecked(config.isAsyncSetVideoUri());
        fullscreenRotateChk.setChecked(config.isFullscreenRotateLandscape());
        feedModeSpinner.setSelection(Math.max(0, Math.min(Config.FEED_REFRESH_INTERVAL, config.getFeedRefreshMode())));
        feedIntervalSpinner.setSelection(feedIntervalPosition(config.getFeedRefreshIntervalMinutes()));
        feedIntervalLayout.setVisibility(
                config.getFeedRefreshMode() == Config.FEED_REFRESH_INTERVAL ? View.VISIBLE : View.GONE);
        hidePopularChk.setChecked(config.isHidePopularFeed());

        if (config.isConvertVideos()) {
            qualitySpinner.setEnabled(false);
        }

        invidiousSection = new InstanceSection(context, "Invidious", config.getInvidiousInstances());
        yt2009Section = new InstanceSection(context, "yt2009", config.getYt2009Instances());
        pipedSection = new InstanceSection(context, "Piped", config.getPipedInstances());
        typetypeSection = new InstanceSection(context, "TypeType", config.getTypeTypeInstances());
        ytApiLegacySection = new InstanceSection(context, "YtAPILegacy", config.getYtApiLegacyInstances());

        apiInstancesContainer.addView(invidiousSection);
        apiInstancesContainer.addView(yt2009Section);
        apiInstancesContainer.addView(pipedSection);
        apiInstancesContainer.addView(typetypeSection);
        apiInstancesContainer.addView(ytApiLegacySection);

        // Collapsed by default: five instance editors dominate the screen on phones.
        showInstancesButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showInstancesButton.setVisibility(View.GONE);
                apiInstancesContainer.setVisibility(View.VISIBLE);
            }
        });

        findViewById(R.id.clear_cache_btn).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showClearCacheDialog();
            }
        });

        findViewById(R.id.cancel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(context, MainActivity.class));
                finish();
            }
        });
        findViewById(R.id.ok).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveSettings();
                startActivity(new Intent(context, MainActivity.class));
                finish();
            }
        });
        findViewById(R.id.update_btn).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveSettings();
                new InstancesUpdater(context, SettingsActivity.this).updateInstances();
            }
        });
    }

    /** Confirms and deletes all cached videos from external and internal storage. */
    private void showClearCacheDialog() {
        long used = VideoStorage.getUsedBytes(context);
        if (used <= 0) {
            Toast.makeText(context, R.string.clear_cache_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        new android.app.AlertDialog.Builder(context)
                .setTitle(R.string.clear_video_cache)
                .setMessage(getString(R.string.clear_cache_confirm, formatSize(used)))
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        clearVideoCache();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void clearVideoCache() {
        new AsyncTask<Void, Void, Long>() {
            @Override
            protected Long doInBackground(Void... params) {
                return VideoStorage.clearAll(context);
            }

            @Override
            protected void onPostExecute(Long freed) {
                long bytes = freed != null ? freed.longValue() : 0;
                if (bytes <= 0) {
                    Toast.makeText(context, R.string.clear_cache_empty, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(context, getString(R.string.clear_cache_done, formatSize(bytes)), Toast.LENGTH_SHORT).show();
                }
            }
        }.execute();
    }

    private String formatSize(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format("%d KB", bytes / 1024L);
    }

    /** Enables or disables the SponsorBlock category checkboxes with the master switch. */
    private void updateSponsorCategoriesEnabled(boolean enabled) {
        if (sponsorCategoriesContainer != null) {
            sponsorCategoriesContainer.setEnabled(enabled);
        }
        if (sponsorCategoryChecks != null) {
            for (int i = 0; i < sponsorCategoryChecks.length; i++) {
                if (sponsorCategoryChecks[i] != null) {
                    sponsorCategoryChecks[i].setEnabled(enabled);
                }
            }
        }
    }

    private void setCacheControlsVisibility(int visibility) {
        if (clearCacheButton != null) clearCacheButton.setVisibility(visibility);
        if (autoClearCacheChk != null) autoClearCacheChk.setVisibility(visibility);
        if (autoClearCacheDesc != null) autoClearCacheDesc.setVisibility(visibility);
    }

    private void saveSettings() {
        config.setUpdateInstancesFromUrl(updateInstancesChk.isChecked());
        config.setInstancesUpdateUrl(instancesUrlEdit.getText().toString().trim());
        config.setUpdateFrequency(updateFreqSpinner.getSelectedItemPosition());
        config.setUseExternalPlayer(playerSpinner.getSelectedItemPosition() == 1);
        config.setStreamPlayback(streamPlaybackChk.isChecked());
        config.setPreferredQuality(((String) qualitySpinner.getSelectedItem()).replace("p", ""));
        config.setConvertVideos(convertVideosChk.isChecked());
        config.setConvertCodec(codecSpinner.getSelectedItemPosition());
        config.setAsyncSetVideoUri(asyncUriChk.isChecked());
        config.setFullscreenRotateLandscape(fullscreenRotateChk.isChecked());
        config.setFeedRefreshMode(Math.max(0, feedModeSpinner.getSelectedItemPosition()));
        int intervalPos = feedIntervalSpinner.getSelectedItemPosition();
        if (intervalPos >= 0 && intervalPos < FEED_INTERVAL_MINUTES.length) {
            config.setFeedRefreshIntervalMinutes(FEED_INTERVAL_MINUTES[intervalPos]);
        }
        config.setHidePopularFeed(hidePopularChk != null && hidePopularChk.isChecked());
        config.setHideShortsRecommendations(hideShortsRecChk.isChecked());
        config.setHideShortsSubscriptions(hideShortsSubsChk.isChecked());
        config.setAutoClearCache(autoClearCacheChk.isChecked());
        int shortLength = 90;
        try {
            shortLength = Integer.parseInt(shortLengthEdit.getText().toString().trim());
        } catch (Exception ignored) {}
        config.setShortLengthSeconds(shortLength);
        config.setSponsorBlockEnabled(sponsorBlockChk != null && sponsorBlockChk.isChecked());
        List<String> selectedSponsorCategories = new ArrayList<String>();
        if (sponsorCategoryChecks != null) {
            for (int i = 0; i < sponsorCategoryChecks.length && i < Config.SPONSOR_CATEGORIES.length; i++) {
                if (sponsorCategoryChecks[i] != null && sponsorCategoryChecks[i].isChecked()) {
                    selectedSponsorCategories.add(Config.SPONSOR_CATEGORIES[i]);
                }
            }
        }
        config.setSponsorBlockCategories(selectedSponsorCategories);

        config.setInvidiousInstances(invidiousSection.getInstances());
        config.setYt2009Instances(yt2009Section.getInstances());
        config.setPipedInstances(pipedSection.getInstances());
        config.setTypeTypeInstances(typetypeSection.getInstances());
        config.setYtApiLegacyInstances(ytApiLegacySection.getInstances());

        configManager.saveConfig(config);
        Manager.getInstance().reloadInstances();
    }

    private void setSpinnerSelection(Spinner spinner, String value) {
        for (int i = 0; i < spinner.getCount(); i++) {
            if (spinner.getItemAtPosition(i).toString().equals(value)) {
                spinner.setSelection(i);
                return;
            }
        }
    }

    /** Spinner row of a feed interval expressed in minutes (0 if unknown). */
    private int feedIntervalPosition(int minutes) {
        for (int i = 0; i < FEED_INTERVAL_MINUTES.length; i++) {
            if (FEED_INTERVAL_MINUTES[i] == minutes) return i;
        }
        return 2; // default: 1 hour
    }

    @Override
    public void onInstancesUpdated() {
        config = configManager.getConfig();
        invidiousSection.setInstances(config.getInvidiousInstances());
        yt2009Section.setInstances(config.getYt2009Instances());
        pipedSection.setInstances(config.getPipedInstances());
        typetypeSection.setInstances(config.getTypeTypeInstances());
        ytApiLegacySection.setInstances(config.getYtApiLegacyInstances());
        Toast.makeText(this, R.string.ins_upd, Toast.LENGTH_SHORT).show();
    }
}
