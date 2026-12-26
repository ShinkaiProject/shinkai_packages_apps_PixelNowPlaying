package com.google.android.apps.pixel.nowplaying.port;

import android.app.PendingIntent;
import android.app.SearchManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaMetadata;
import android.media.MediaRecorder;
import android.media.musicrecognition.MusicRecognitionManager;
import android.media.musicrecognition.RecognitionRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.Log;

import com.google.android.apps.pixel.nowplaying.port.ProtoHelper.RecognizedTrack;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Manages:
 * 1. Extracting & downloading Google's official NNFPv3 country song shards (music-iq-db)
 * 2. Initializing & running Google's native libsense_nnfp_v3.so + libsense.so LevelDbTable
 * 3. Running 16kHz PCM audio capture + NNFPv3 fingerprint matching
 * 4. Enriching matched songs with high-res album artwork & streaming URLs (iTunes/YTM/Spotify)
 * 5. Persisting recognition history & favorites for INowPlayingRelayService
 */
public final class StandaloneNowPlayingEngine {
    private static final String TAG = "NowPlayingPortEngine";
    private static final String PREFS_NAME = "now_playing_port_prefs";
    private static final String MANIFEST_MIRROR_URL =
            "https://raw.githubusercontent.com/KieronQuinn/AmbientMusicManifest/main/release_v3.json";
    private static final String FALLBACK_GOOGLE_MANIFEST_URL =
            "https://storage.googleapis.com/music-iq-db/updatable_db_v3/20261101-030028/manifest.json";

    private static final Set<String> SUPPORTED_COUNTRIES = new HashSet<>(Arrays.asList(
            "AR", "AU", "BR", "CA", "CH", "DE", "ES", "FR", "GB", "IE", "IN", "IT", "JP", "MX", "NL", "RU", "US"
    ));

    private static final String SYSTEMUI_PACKAGE = "com.android.systemui";
    private static final String ACTION_AMBIENT_SHOW =
            "com.google.android.apps.pixel.nowplaying.ACTION_AMBIENT_SHOW";
    private static final String ACTION_AMBIENT_HIDE =
            "com.google.android.apps.pixel.nowplaying.ACTION_AMBIENT_HIDE";
    private static final String ACTION_UPDATE_SYSTEMUI_SETTINGS =
            "com.android.systemui.nowplaying.ACTION_UPDATE_SETTINGS";
    private static final String EXTRA_AMBIENT_VERSION =
            "com.google.android.ambientindication.extra.VERSION";
    private static final String EXTRA_AMBIENT_TEXT =
            "com.google.android.ambientindication.extra.TEXT";
    private static final String EXTRA_AMBIENT_OPEN_INTENT =
            "com.google.android.ambientindication.extra.OPEN_INTENT";
    private static final String EXTRA_AMBIENT_TTL_MILLIS =
            "com.google.android.ambientindication.extra.TTL_MILLIS";
    private static final String EXTRA_AMBIENT_SKIP_UNLOCK =
            "com.google.android.ambientindication.extra.SKIP_UNLOCK";
    private static final String EXTRA_AMBIENT_ICON_OVERRIDE =
            "com.google.android.ambientindication.extra.ICON_OVERRIDE";
    private static final String EXTRA_AMBIENT_ICON_DESCRIPTION =
            "com.google.android.ambientindication.extra.ICON_DESCRIPTION";
    private static final long AMBIENT_TTL_MILLIS = 180_000L;

    private static final String PREF_HISTORY_JSON = "history_json";
    private static final String PREF_HISTORY_CLEARED_AT = "history_cleared_at";
    private static final String PREF_DELETED_TIMESTAMPS = "deleted_history_timestamps";
    private static final String EXTRA_SETTING_CLEAR_HISTORY = "clear_history";
    private static final String EXTRA_SETTING_REMOVE_HISTORY_TIMESTAMPS =
            "remove_history_timestamps";

    private static StandaloneNowPlayingEngine instance;

    public static synchronized StandaloneNowPlayingEngine getInstance(Context context) {
        if (instance == null) {
            instance = new StandaloneNowPlayingEngine(context.getApplicationContext());
        }
        return instance;
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final ExecutorService ioExecutor = Executors.newCachedThreadPool();

    private StandaloneNowPlayingEngine(Context context) {
        this.context = context;
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        syncInitialSettingsToSystemUi();
    }

    private void syncInitialSettingsToSystemUi() {
        String mapped = mapMediaPlayerKey(getDefaultMediaPlayer());
        sendSystemUiSettingsUpdate(
                isNowPlayingEnabled(),
                null,
                null,
                mapped.isEmpty() ? null : mapped);
    }

    public boolean isNowPlayingEnabled() {
        return prefs.getBoolean("now_playing_enabled", true);
    }

    public void setNowPlayingEnabled(boolean enabled) {
        prefs.edit().putBoolean("now_playing_enabled", enabled).apply();
        sendSystemUiSettingsUpdate(enabled, null, enabled, null);
        if (!enabled) {
            broadcastAmbientHide();
        }
    }

    public boolean isOnDemandEnabled() {
        return isLockscreenButtonEnabled();
    }

    public void setOnDemandEnabled(boolean enabled) {
        setLockscreenButtonEnabled(enabled);
    }

    public boolean isLockscreenButtonEnabled() {
        try {
            int val = Settings.Secure.getInt(
                    context.getContentResolver(), "now_playing_lockscreen_button", -1);
            if (val == 0 || val == 1) return val == 1;
        } catch (Throwable ignored) {
        }
        return prefs.getBoolean("on_demand_enabled", true);
    }

    public void setLockscreenButtonEnabled(boolean enabled) {
        prefs.edit().putBoolean("on_demand_enabled", enabled).apply();
        sendSystemUiSettingsUpdate(enabled ? Boolean.TRUE : null, enabled, null, null);
    }

    public boolean isAutoDetectEnabled() {
        try {
            int val = Settings.Secure.getInt(
                    context.getContentResolver(), "now_playing_auto_detect", -1);
            if (val == 0 || val == 1) return val == 1;
        } catch (Throwable ignored) {
        }
        return prefs.getBoolean("auto_detect_enabled", false);
    }

    public void setAutoDetectEnabled(boolean enabled) {
        prefs.edit().putBoolean("auto_detect_enabled", enabled).apply();
        sendSystemUiSettingsUpdate(enabled ? Boolean.TRUE : null, null, enabled, null);
    }

    public boolean isScreenOffAutoDetectEnabled() {
        try {
            int val = Settings.Secure.getInt(
                    context.getContentResolver(), "now_playing_screen_off_auto_detect", -1);
            if (val == 0 || val == 1) return val == 1;
        } catch (Throwable ignored) {
        }
        return prefs.getBoolean("screen_off_auto_detect_enabled", false);
    }

    public void setScreenOffAutoDetectEnabled(boolean enabled) {
        prefs.edit().putBoolean("screen_off_auto_detect_enabled", enabled).apply();
        sendSystemUiSettingsUpdate(
                enabled ? Boolean.TRUE : null, null, null, null, null, null, enabled);
    }

    public int getAmbientOffsetX() {
        try {
            int val = Settings.Secure.getInt(
                    context.getContentResolver(), "now_playing_offset_x", Integer.MIN_VALUE);
            if (val != Integer.MIN_VALUE) return Math.max(-120, Math.min(120, val));
        } catch (Throwable ignored) {
        }
        return Math.max(-120, Math.min(120, prefs.getInt("ambient_offset_x", 0)));
    }

    public int getAmbientOffsetY() {
        try {
            int val = Settings.Secure.getInt(
                    context.getContentResolver(), "now_playing_offset_y", Integer.MIN_VALUE);
            if (val != Integer.MIN_VALUE) return Math.max(-240, Math.min(160, val));
        } catch (Throwable ignored) {
        }
        return Math.max(-240, Math.min(160, prefs.getInt("ambient_offset_y", 0)));
    }

    public void setAmbientOffset(int xDp, int yDp) {
        int clampedX = Math.max(-120, Math.min(120, xDp));
        int clampedY = Math.max(-240, Math.min(160, yDp));
        prefs.edit()
                .putInt("ambient_offset_x", clampedX)
                .putInt("ambient_offset_y", clampedY)
                .apply();
        sendSystemUiSettingsUpdate(null, null, null, null, clampedX, clampedY);
    }

    public boolean isNotificationsEnabled() {
        return prefs.getBoolean("notifications_enabled", true);
    }

    public void setNotificationsEnabled(boolean enabled) {
        prefs.edit().putBoolean("notifications_enabled", enabled).apply();
        sendSystemUiSettingsUpdate(null, null, enabled, null);
    }

    public String getDefaultMediaPlayer() {
        try {
            String sysPkg = Settings.Secure.getString(
                    context.getContentResolver(), "now_playing_music_app");
            if (sysPkg != null && !sysPkg.trim().isEmpty()) {
                return resolvePackageName(sysPkg.trim());
            }
        } catch (Throwable ignored) {
        }
        return prefs.getString("default_media_player", "");
    }

    public void setDefaultMediaPlayer(String pkg) {
        String cleanPkg = pkg != null ? pkg.trim() : "";
        prefs.edit().putString("default_media_player", cleanPkg).apply();
        sendSystemUiSettingsUpdate(null, null, null, resolvePackageName(cleanPkg));
    }

    private String resolvePackageName(String value) {
        if (value == null || value.isEmpty()) return "";
        String lower = value.toLowerCase(Locale.ROOT);
        if ("spotify".equals(lower)) return "com.spotify.music";
        if ("ytmusic".equals(lower)) return "com.google.android.apps.youtube.music";
        if ("applemusic".equals(lower)) return "com.apple.android.music";
        if ("youtube".equals(lower)) return "com.google.android.youtube";
        return value;
    }

    private String mapMediaPlayerKey(String pkg) {
        return resolvePackageName(pkg);
    }

    private void sendSystemUiSettingsUpdate(
            Boolean enabled, Boolean lockscreenButton, Boolean autoDetect, String musicApp) {
        sendSystemUiSettingsUpdate(
                enabled, lockscreenButton, autoDetect, musicApp, null, null, null);
    }

    private void sendSystemUiSettingsUpdate(
            Boolean enabled,
            Boolean lockscreenButton,
            Boolean autoDetect,
            String musicApp,
            Integer offsetX,
            Integer offsetY) {
        sendSystemUiSettingsUpdate(
                enabled, lockscreenButton, autoDetect, musicApp, offsetX, offsetY, null);
    }

    private void sendSystemUiSettingsUpdate(
            Boolean enabled,
            Boolean lockscreenButton,
            Boolean autoDetect,
            String musicApp,
            Integer offsetX,
            Integer offsetY,
            Boolean screenOffAutoDetect) {
        try {
            Intent intent = new Intent(ACTION_UPDATE_SYSTEMUI_SETTINGS);
            intent.setPackage(SYSTEMUI_PACKAGE);
            if (enabled != null) intent.putExtra("enabled", enabled.booleanValue());
            if (lockscreenButton != null) {
                intent.putExtra("lockscreen_button", lockscreenButton.booleanValue());
            }
            if (autoDetect != null) intent.putExtra("auto_detect", autoDetect.booleanValue());
            if (musicApp != null) intent.putExtra("music_app", musicApp);
            if (offsetX != null) intent.putExtra("offset_x", offsetX.intValue());
            if (offsetY != null) intent.putExtra("offset_y", offsetY.intValue());
            if (screenOffAutoDetect != null) {
                intent.putExtra("screen_off_auto_detect", screenOffAutoDetect.booleanValue());
            }
            context.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Failed syncing settings to SystemUI", t);
        }
    }

    private void sendSystemUiHistoryClear() {
        try {
            Intent intent = new Intent(ACTION_UPDATE_SYSTEMUI_SETTINGS);
            intent.setPackage(SYSTEMUI_PACKAGE);
            intent.putExtra(EXTRA_SETTING_CLEAR_HISTORY, true);
            context.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Failed syncing history clear to SystemUI", t);
        }
    }

    private void sendSystemUiHistoryRemoveTimestamps(Set<Long> timestamps) {
        if (timestamps == null || timestamps.isEmpty()) return;
        try {
            long[] arr = new long[timestamps.size()];
            int idx = 0;
            for (Long ts : timestamps) {
                arr[idx++] = ts != null ? ts.longValue() : 0L;
            }
            Intent intent = new Intent(ACTION_UPDATE_SYSTEMUI_SETTINGS);
            intent.setPackage(SYSTEMUI_PACKAGE);
            intent.putExtra(EXTRA_SETTING_REMOVE_HISTORY_TIMESTAMPS, arr);
            context.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Failed syncing history removals to SystemUI", t);
        }
    }

    private Set<Long> getDeletedTimestamps() {
        Set<Long> result = new HashSet<>();
        Set<String> stored = prefs.getStringSet(PREF_DELETED_TIMESTAMPS, null);
        if (stored != null) {
            for (String s : stored) {
                try {
                    result.add(Long.parseLong(s));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return result;
    }

    private void recordDeletedTimestamps(Set<Long> removed) {
        if (removed == null || removed.isEmpty()) return;
        long clearedAt = prefs.getLong(PREF_HISTORY_CLEARED_AT, 0L);
        Set<String> updated = new HashSet<>();
        Set<String> existing = prefs.getStringSet(PREF_DELETED_TIMESTAMPS, null);
        if (existing != null) {
            for (String s : existing) {
                try {
                    long ts = Long.parseLong(s);
                    if (ts > clearedAt) {
                        updated.add(s);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        for (Long ts : removed) {
            if (ts != null && ts > clearedAt) {
                updated.add(String.valueOf(ts));
            }
        }
        prefs.edit().putStringSet(PREF_DELETED_TIMESTAMPS, updated).apply();
    }

    public boolean hasPacks() {
        return true;
    }

    /**
     * Captures 5 seconds of 16kHz mono PCM audio from the microphone and identifies it via
     * Shazam Discovery v5 acoustic fingerprinting, then enriches album art, saves to history,
     * and broadcasts to SystemUI.
     */
    public RecognizedTrack recognizeNow() {
        short[] audioSamples = recordAudioSamples(5000);
        RecognizedTrack matched = null;

        if (audioSamples != null && audioSamples.length > 16000) {
            matched = ShazamCloudRecognizer.recognize(audioSamples);
        }

        if (matched == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            matched = trySystemMusicRecognitionManager();
        }

        if (matched != null) {
            enrichTrackAlbumArtAndLinks(matched);
            saveTrackToHistory(matched);
            broadcastAmbientIndication(matched);
        }
        return matched;
    }

    /**
     * Broadcasts the recognized track to SystemUI's AmbientIndicationService so it appears on
     * the lock screen / Always-On Display in two-line "Title (From \"Album\")" + "Artist" format.
     */
    public void broadcastAmbientIndication(RecognizedTrack track) {
        if (track == null || track.title == null || track.title.trim().isEmpty()) {
            return;
        }
        try {
            String title = track.title.trim();
            String artist = track.artist != null ? track.artist.trim() : "";
            String album = track.album != null ? track.album.trim() : "";
            String displayTitle = title;
            if (!album.isEmpty()
                    && !album.equalsIgnoreCase(title)
                    && !title.toLowerCase(Locale.ROOT).contains("(from ")) {
                displayTitle = title + " (From \"" + album + "\")";
            }

            String text = artist.isEmpty() ? displayTitle : (displayTitle + "\n" + artist);
            String description = artist.isEmpty() ? displayTitle : (displayTitle + " by " + artist);

            PendingIntent openPendingIntent = createOpenTrackPendingIntent(track, title, artist);

            Intent intent = new Intent(ACTION_AMBIENT_SHOW);
            intent.setPackage(SYSTEMUI_PACKAGE);
            intent.putExtra(EXTRA_AMBIENT_VERSION, 1);
            intent.putExtra(EXTRA_AMBIENT_TEXT, text);
            if (openPendingIntent != null) {
                intent.putExtra(EXTRA_AMBIENT_OPEN_INTENT, openPendingIntent);
            }
            intent.putExtra(EXTRA_AMBIENT_TTL_MILLIS, AMBIENT_TTL_MILLIS);
            intent.putExtra(EXTRA_AMBIENT_ICON_OVERRIDE, 0);
            intent.putExtra(EXTRA_AMBIENT_SKIP_UNLOCK, false);
            intent.putExtra(EXTRA_AMBIENT_ICON_DESCRIPTION, description);
            context.sendBroadcast(intent);
            Log.i(TAG, "Broadcasted ambient indication to SystemUI: " + description);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to broadcast ambient indication", t);
        }
    }

    public void broadcastAmbientHide() {
        try {
            Intent intent = new Intent(ACTION_AMBIENT_HIDE);
            intent.setPackage(SYSTEMUI_PACKAGE);
            intent.putExtra(EXTRA_AMBIENT_VERSION, 1);
            context.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to broadcast ambient hide", t);
        }
    }

    private PendingIntent createOpenTrackPendingIntent(
            RecognizedTrack track, String title, String artist) {
        try {
            Intent openIntent = new Intent(
                    "com.google.android.apps.pixel.nowplaying.NOW_PLAYING_HISTORY");
            openIntent.setPackage(context.getPackageName());
            if (openIntent.resolveActivity(context.getPackageManager()) == null) {
                openIntent = context.getPackageManager()
                        .getLaunchIntentForPackage(context.getPackageName());
            }
            if (openIntent == null) {
                return null;
            }
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            return PendingIntent.getActivity(context, 9201, openIntent, flags);
        } catch (Throwable t) {
            return null;
        }
    }

    private Intent buildIntentForCustomPackage(
            String pkg, String title, String artist, String searchTerm, String encodedQuery) {
        PackageManager pm = context.getPackageManager();
        Uri knownUri = null;
        if ("com.spotify.music".equals(pkg)) {
            knownUri = Uri.parse("https://open.spotify.com/search/" + encodedQuery);
        } else if ("com.google.android.apps.youtube.music".equals(pkg)) {
            knownUri = Uri.parse("https://music.youtube.com/search?q=" + encodedQuery);
        } else if ("com.apple.android.music".equals(pkg)) {
            knownUri = Uri.parse("https://music.apple.com/search?term=" + encodedQuery);
        } else if ("com.google.android.youtube".equals(pkg)) {
            knownUri = Uri.parse("https://www.youtube.com/results?search_query=" + encodedQuery);
        } else if ("com.soundcloud.android".equals(pkg)) {
            knownUri = Uri.parse("https://soundcloud.com/search?q=" + encodedQuery);
        } else if ("deezer.android.app".equals(pkg)) {
            knownUri = Uri.parse("https://www.deezer.com/search/" + encodedQuery);
        } else if ("com.amazon.mp3".equals(pkg)) {
            knownUri = Uri.parse("https://music.amazon.com/search/" + encodedQuery);
        } else if ("com.aspiro.tidal".equals(pkg)) {
            knownUri = Uri.parse("https://listen.tidal.com/search?q=" + encodedQuery);
        }

        if (knownUri != null && isPackageInstalled(pkg)) {
            Intent viewIntent = new Intent(Intent.ACTION_VIEW, knownUri);
            viewIntent.setPackage(pkg);
            if (viewIntent.resolveActivity(pm) != null) return viewIntent;
        }

        if (isPackageInstalled(pkg)) {
            Intent mediaSearch = new Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH);
            mediaSearch.setPackage(pkg);
            mediaSearch.putExtra(
                    MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE);
            mediaSearch.putExtra(MediaStore.EXTRA_MEDIA_TITLE, title);
            mediaSearch.putExtra(MediaStore.EXTRA_MEDIA_ARTIST, artist);
            mediaSearch.putExtra(SearchManager.QUERY, searchTerm);
            if (mediaSearch.resolveActivity(pm) != null) return mediaSearch;

            Intent actionSearch = new Intent(Intent.ACTION_SEARCH);
            actionSearch.setPackage(pkg);
            actionSearch.putExtra(SearchManager.QUERY, searchTerm);
            if (actionSearch.resolveActivity(pm) != null) return actionSearch;

            Intent ytmView = new Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://music.youtube.com/search?q=" + encodedQuery));
            ytmView.setPackage(pkg);
            if (ytmView.resolveActivity(pm) != null) return ytmView;

            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch != null) {
                launch.putExtra(SearchManager.QUERY, searchTerm);
                return launch;
            }
        }

        if (knownUri != null) {
            return new Intent(Intent.ACTION_VIEW, knownUri);
        }
        return null;
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            context.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Encodes the 16kHz 16-bit mono PCM audio buffer into an in-memory RIFF WAV payload
     * and queries the HTTPS Cloud Music Recognition endpoint for global 100M+ song coverage.
     */
    private RecognizedTrack recognizeViaCloudFallback(short[] samples, int sampleRate) {
        HttpURLConnection conn = null;
        try {
            // Send up to 6 seconds of audio (~192KB WAV) for fast upload & high accuracy
            int maxSamples = Math.min(samples.length, sampleRate * 6);
            byte[] wavBytes = encodePcmToWav(samples, maxSamples, sampleRate);
            String boundary = "----NowPlayingCloudBoundary" + System.currentTimeMillis();

            conn = (HttpURLConnection) new URL("https://api.audd.io/").openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android 16; Pixel 9 Pro)");
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

            ByteArrayOutputStream body = new ByteArrayOutputStream(wavBytes.length + 512);
            writeFormField(body, boundary, "return", "apple_music,spotify");
            String customToken = prefs.getString("cloud_api_token", "test");
            if (customToken != null && !customToken.isEmpty()) {
                writeFormField(body, boundary, "api_token", customToken);
            }
            writeFormFile(body, boundary, "file", "sample.wav", "audio/wav", wavBytes);
            body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            byte[] payload = body.toByteArray();
            conn.setFixedLengthStreamingMode(payload.length);
            conn.getOutputStream().write(payload);
            conn.getOutputStream().flush();

            if (conn.getResponseCode() != 200) return null;
            String jsonStr;
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                }
                jsonStr = new String(out.toByteArray(), StandardCharsets.UTF_8);
            }

            JSONObject root = new JSONObject(jsonStr);
            if (!"success".equalsIgnoreCase(root.optString("status"))) return null;
            JSONObject res = root.optJSONObject("result");
            if (res == null) return null;

            String title = res.optString("title", "").trim();
            String artist = res.optString("artist", "").trim();
            if (title.isEmpty() && artist.isEmpty()) return null;

            RecognizedTrack track = new RecognizedTrack();
            track.title = title;
            track.artist = artist;
            track.album = res.optString("album", title);
            track.recognitionState = 2; // On-demand / Cloud recognized
            track.mediaId = "cloud_" + Math.abs((title + ":" + artist).hashCode());
            track.kgId = track.mediaId;

            String songLink = res.optString("song_link", "");
            if (!songLink.isEmpty()) {
                track.playerUrls.add(songLink);
            }

            JSONObject spotify = res.optJSONObject("spotify");
            if (spotify != null) {
                JSONObject extUrls = spotify.optJSONObject("external_urls");
                if (extUrls != null) {
                    String spUrl = extUrls.optString("spotify", "");
                    if (!spUrl.isEmpty() && !track.playerUrls.contains(spUrl)) {
                        track.playerUrls.add(spUrl);
                    }
                }
                JSONObject spAlbum = spotify.optJSONObject("album");
                if (spAlbum != null) {
                    JSONArray images = spAlbum.optJSONArray("images");
                    if (images != null && images.length() > 0) {
                        String imgUrl = images.getJSONObject(0).optString("url", "");
                        if (!imgUrl.isEmpty()) {
                            track.albumArtUrl = imgUrl;
                        }
                    }
                }
            }

            JSONObject apple = res.optJSONObject("apple_music");
            if (apple != null) {
                String amUrl = apple.optString("url", "");
                if (!amUrl.isEmpty() && !track.playerUrls.contains(amUrl)) {
                    track.playerUrls.add(amUrl);
                }
                if (track.albumArtUrl.isEmpty()) {
                    JSONObject artwork = apple.optJSONObject("artwork");
                    if (artwork != null) {
                        String artUrl = artwork.optString("url", "");
                        if (!artUrl.isEmpty()) {
                            track.albumArtUrl = artUrl.replace("{w}", "600").replace("{h}", "600");
                        }
                    }
                }
            }

            Log.i(TAG, "Cloud fallback matched: " + track.title + " by " + track.artist);
            return track;
        } catch (Throwable t) {
            Log.w(TAG, "Cloud fallback recognition error", t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void writeFormField(ByteArrayOutputStream out, String boundary, String name, String value) throws Exception {
        String part = "--" + boundary + "\r\n" +
                "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" +
                value + "\r\n";
        out.write(part.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeFormFile(ByteArrayOutputStream out, String boundary, String name, String filename, String mime, byte[] data) throws Exception {
        String header = "--" + boundary + "\r\n" +
                "Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n" +
                "Content-Type: " + mime + "\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] encodePcmToWav(short[] samples, int numSamples, int sampleRate) {
        int dataSize = numSamples * 2;
        byte[] wav = new byte[44 + dataSize];
        // RIFF header
        wav[0] = 'R'; wav[1] = 'I'; wav[2] = 'F'; wav[3] = 'F';
        writeLittleEndianInt(wav, 4, 36 + dataSize);
        wav[8] = 'W'; wav[9] = 'A'; wav[10] = 'V'; wav[11] = 'E';
        // fmt subchunk
        wav[12] = 'f'; wav[13] = 'm'; wav[14] = 't'; wav[15] = ' ';
        writeLittleEndianInt(wav, 16, 16); // Subchunk1Size (16 for PCM)
        writeLittleEndianShort(wav, 20, (short) 1); // AudioFormat (1 = PCM)
        writeLittleEndianShort(wav, 22, (short) 1); // NumChannels (1 = mono)
        writeLittleEndianInt(wav, 24, sampleRate);
        writeLittleEndianInt(wav, 28, sampleRate * 2); // ByteRate
        writeLittleEndianShort(wav, 32, (short) 2); // BlockAlign
        writeLittleEndianShort(wav, 34, (short) 16); // BitsPerSample
        // data subchunk
        wav[36] = 'd'; wav[37] = 'a'; wav[38] = 't'; wav[39] = 'a';
        writeLittleEndianInt(wav, 40, dataSize);

        int idx = 44;
        for (int i = 0; i < numSamples; i++) {
            short s = samples[i];
            wav[idx++] = (byte) (s & 0xFF);
            wav[idx++] = (byte) ((s >> 8) & 0xFF);
        }
        return wav;
    }

    private static void writeLittleEndianInt(byte[] buf, int offset, int value) {
        buf[offset] = (byte) (value & 0xFF);
        buf[offset + 1] = (byte) ((value >> 8) & 0xFF);
        buf[offset + 2] = (byte) ((value >> 16) & 0xFF);
        buf[offset + 3] = (byte) ((value >> 24) & 0xFF);
    }

    private static void writeLittleEndianShort(byte[] buf, int offset, short value) {
        buf[offset] = (byte) (value & 0xFF);
        buf[offset + 1] = (byte) ((value >> 8) & 0xFF);
    }

    private short[] recordAudioSamples(int durationMs) {
        final int sampleRate = 16000;
        final int totalSamples = (sampleRate * durationMs) / 1000;
        int minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = sampleRate * 2;

        AudioRecord recorder = null;
        int[] sources = new int[]{
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.DEFAULT
        };
        for (int src : sources) {
            try {
                AudioRecord candidate = new AudioRecord(
                        src,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        Math.max(minBuf * 2, totalSamples * 2)
                );
                if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
                    recorder = candidate;
                    break;
                } else {
                    candidate.release();
                }
            } catch (Throwable ignored) {
            }
        }

        if (recorder == null) {
            Log.e(TAG, "Unable to initialize AudioRecord (check RECORD_AUDIO permission)");
            return null;
        }

        short[] buffer = new short[totalSamples];
        int offset = 0;
        try {
            recorder.startRecording();
            long deadline = System.currentTimeMillis() + durationMs + 500;
            while (offset < totalSamples && System.currentTimeMillis() < deadline) {
                int toRead = Math.min(2048, totalSamples - offset);
                int read = recorder.read(buffer, offset, toRead);
                if (read > 0) {
                    offset += read;
                } else {
                    break;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error recording audio", t);
        } finally {
            try {
                recorder.stop();
            } catch (Throwable ignored) {
            }
            try {
                recorder.release();
            } catch (Throwable ignored) {
            }
        }

        if (offset <= 0) return null;
        // Apply mild gain normalization if quiet
        int maxAmp = 1;
        for (int i = 0; i < offset; i++) {
            int abs = Math.abs((int) buffer[i]);
            if (abs > maxAmp) maxAmp = abs;
        }
        if (maxAmp > 50 && maxAmp < 8000) {
            float gain = Math.min(4.0f, 12000.0f / maxAmp);
            for (int i = 0; i < offset; i++) {
                int v = Math.round(buffer[i] * gain);
                buffer[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
            }
        }
        return offset == buffer.length ? buffer : Arrays.copyOf(buffer, offset);
    }

    private RecognizedTrack trySystemMusicRecognitionManager() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        try {
            MusicRecognitionManager mrm = context.getSystemService(MusicRecognitionManager.class);
            if (mrm == null) return null;
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<RecognizedTrack> ref = new AtomicReference<>(null);
            RecognitionRequest req = new RecognitionRequest.Builder().build();
            mrm.beginStreamingSearch(req, ioExecutor, new MusicRecognitionManager.RecognitionCallback() {
                @Override
                public void onRecognitionSucceeded(RecognitionRequest request, MediaMetadata result, Bundle extras) {
                    try {
                        byte[] ears = extras != null ? extras.getByteArray("EXTRA_SOUND_SEARCH_EARS_RESULT") : null;
                        RecognizedTrack parsed = ProtoHelper.parseOnDemandResult(ears);
                        if (parsed == null && result != null) {
                            String title = result.getString(MediaMetadata.METADATA_KEY_TITLE);
                            String artist = result.getString(MediaMetadata.METADATA_KEY_ARTIST);
                            if (title != null && !title.isEmpty()) {
                                parsed = new RecognizedTrack();
                                parsed.title = title;
                                parsed.artist = artist != null ? artist : "";
                                parsed.mediaId = "mrm_" + Math.abs((parsed.title + ":" + parsed.artist).hashCode());
                                parsed.kgId = parsed.mediaId;
                                parsed.recognitionState = 2;
                            }
                        }
                        ref.set(parsed);
                    } finally {
                        latch.countDown();
                    }
                }

                @Override
                public void onRecognitionFailed(RecognitionRequest request, int failureCode) {
                    latch.countDown();
                }

                @Override
                public void onAudioStreamClosed() {
                }
            });
            latch.await(9, TimeUnit.SECONDS);
            return ref.get();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Fetches high-res 600x600 album art and streaming links if not already present on the track.
     */
    private void enrichTrackAlbumArtAndLinks(RecognizedTrack track) {
        if (track == null) return;
        try {
            if (track.albumArtUrl.isEmpty() || track.album.isEmpty()) {
                String q = URLEncoder.encode(track.title + " " + track.artist, "UTF-8");
                String jsonStr = httpGetString("https://itunes.apple.com/search?term=" + q + "&entity=song&limit=1", 4000);
                if (jsonStr != null) {
                    JSONObject obj = new JSONObject(jsonStr);
                    JSONArray arr = obj.optJSONArray("results");
                    if (arr != null && arr.length() > 0) {
                        JSONObject item = arr.getJSONObject(0);
                        String art = item.optString("artworkUrl100", "");
                        if (!art.isEmpty() && track.albumArtUrl.isEmpty()) {
                            track.albumArtUrl = art.replace("100x100bb", "600x600bb");
                        }
                        String collection = item.optString("collectionName", "");
                        if (!collection.isEmpty() && track.album.isEmpty()) {
                            track.album = collection;
                        }
                        String appleUrl = item.optString("trackViewUrl", "");
                        if (!appleUrl.isEmpty() && !track.playerUrls.contains(appleUrl)) {
                            track.playerUrls.add(appleUrl);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- History & Favorites Persistence ----
    public synchronized List<RecognizedTrack> getHistoryAfterTimestamp(long afterTimestamp) {
        syncFromSystemUiHistory();
        List<RecognizedTrack> list = new ArrayList<>();
        try {
            String raw = prefs.getString("history_json", "[]");
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                long ts = o.optLong("timestamp", 0L);
                if (ts > afterTimestamp) {
                    RecognizedTrack t = new RecognizedTrack();
                    t.mediaId = o.optString("mediaId", "");
                    t.kgId = o.optString("kgId", t.mediaId);
                    t.title = o.optString("title", "");
                    t.artist = o.optString("artist", "");
                    t.album = o.optString("album", "");
                    t.albumArtUrl = o.optString("albumArtUrl", "");
                    t.youtubeAtvId = o.optString("youtubeAtvId", "");
                    t.youtubeOmvId = o.optString("youtubeOmvId", "");
                    t.isFavorite = o.optBoolean("isFavorite", false);
                    t.timestamp = ts;
                    t.recognitionState = o.optInt("recognitionState", 1);
                    JSONArray urls = o.optJSONArray("playerUrls");
                    if (urls != null) {
                        for (int j = 0; j < urls.length(); j++) {
                            t.playerUrls.add(urls.getString(j));
                        }
                    }
                    list.add(t);
                }
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    /**
     * Imports tracks recognized on the lock screen by SystemUI's NowPlayingController
     * (stored in Settings.Secure.now_playing_history) into this app's local history so both
     * lock screen and Pixel Now Playing app stay in sync.
     */
    private synchronized void syncFromSystemUiHistory() {
        try {
            String sysRaw = Settings.Secure.getString(
                    context.getContentResolver(), "now_playing_history");
            if (sysRaw == null || sysRaw.trim().isEmpty()) {
                return;
            }
            JSONArray sysArr = new JSONArray(sysRaw);
            if (sysArr.length() == 0) {
                return;
            }

            String localRaw = prefs.getString("history_json", "[]");
            JSONArray localArr = new JSONArray(localRaw);
            Set<Long> existingTimestamps = new HashSet<>();
            for (int i = 0; i < localArr.length(); i++) {
                JSONObject o = localArr.optJSONObject(i);
                if (o != null) {
                    existingTimestamps.add(o.optLong("timestamp", 0L));
                }
            }

            long clearedAt = prefs.getLong(PREF_HISTORY_CLEARED_AT, 0L);
            Set<Long> deletedTimestamps = getDeletedTimestamps();

            boolean modified = false;
            for (int i = 0; i < sysArr.length(); i++) {
                JSONObject item = sysArr.optJSONObject(i);
                if (item == null) continue;
                long ts = item.optLong("timestamp", 0L);
                if (ts <= 0L
                        || ts <= clearedAt
                        || existingTimestamps.contains(ts)
                        || deletedTimestamps.contains(ts)) {
                    continue;
                }

                String title = item.optString("rawTitle", "").trim();
                if (title.isEmpty()) {
                    title = item.optString("title", "").trim();
                }
                String artist = item.optString("artist", "").trim();
                if (title.isEmpty()) continue;

                String album = item.optString("album", "").trim();
                String coverArt = item.optString("coverArt", "").trim();
                String url = item.optString("url", "").trim();
                boolean fav = item.optBoolean("favorite", false);
                String mediaId = "sysui_" + Math.abs((title + ":" + artist).hashCode());

                JSONObject entry = new JSONObject();
                entry.put("mediaId", mediaId);
                entry.put("kgId", mediaId);
                entry.put("title", title);
                entry.put("artist", artist);
                entry.put("album", album.isEmpty() ? title : album);
                entry.put("albumArtUrl", coverArt);
                entry.put("youtubeAtvId", "");
                entry.put("youtubeOmvId", "");
                entry.put("isFavorite", fav);
                entry.put("timestamp", ts);
                entry.put("recognitionState", 1);
                JSONArray urls = new JSONArray();
                if (!url.isEmpty()) {
                    urls.put(url);
                }
                entry.put("playerUrls", urls);

                localArr.put(entry);
                existingTimestamps.add(ts);
                modified = true;
            }

            if (modified) {
                prefs.edit().putString("history_json", localArr.toString()).apply();
                Log.i(TAG, "Synced lockscreen Now Playing history from SystemUI");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed syncing SystemUI Now Playing history", t);
        }
    }

    public synchronized void saveTrackToHistory(RecognizedTrack track) {
        try {
            String raw = prefs.getString("history_json", "[]");
            JSONArray arr = new JSONArray(raw);
            // Preserve existing favorite status if same mediaId was already favorited
            for (int i = 0; i < arr.length(); i++) {
                JSONObject existing = arr.getJSONObject(i);
                if (track.mediaId.equals(existing.optString("mediaId", ""))) {
                    if (existing.optBoolean("isFavorite", false)) {
                        track.isFavorite = true;
                    }
                    break;
                }
            }
            JSONObject o = new JSONObject();
            o.put("mediaId", track.mediaId);
            o.put("kgId", track.kgId);
            o.put("title", track.title);
            o.put("artist", track.artist);
            o.put("album", track.album);
            o.put("albumArtUrl", track.albumArtUrl);
            o.put("youtubeAtvId", track.youtubeAtvId);
            o.put("youtubeOmvId", track.youtubeOmvId);
            o.put("isFavorite", track.isFavorite);
            o.put("timestamp", track.timestamp);
            o.put("recognitionState", track.recognitionState);
            JSONArray urls = new JSONArray();
            for (String u : track.playerUrls) {
                urls.put(u);
            }
            o.put("playerUrls", urls);
            arr.put(o);
            prefs.edit().putString("history_json", arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    public synchronized void setFavoriteStateOnMediaIds(List<String> mediaIds, boolean isFavorite) {
        if (mediaIds == null || mediaIds.isEmpty()) return;
        Set<String> idSet = new HashSet<>(mediaIds);
        try {
            String raw = prefs.getString("history_json", "[]");
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (idSet.contains(o.optString("mediaId", ""))) {
                    o.put("isFavorite", isFavorite);
                }
            }
            prefs.edit().putString("history_json", arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    public synchronized void clearAllHistory() {
        long maxTs = System.currentTimeMillis();
        try {
            String raw = prefs.getString(PREF_HISTORY_JSON, "[]");
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) {
                    long ts = o.optLong("timestamp", 0L);
                    if (ts > maxTs) maxTs = ts;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            String sysRaw = Settings.Secure.getString(
                    context.getContentResolver(), "now_playing_history");
            if (sysRaw != null && !sysRaw.trim().isEmpty()) {
                JSONArray sysArr = new JSONArray(sysRaw);
                for (int i = 0; i < sysArr.length(); i++) {
                    JSONObject item = sysArr.optJSONObject(i);
                    if (item != null) {
                        long ts = item.optLong("timestamp", 0L);
                        if (ts > maxTs) maxTs = ts;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        prefs.edit()
                .putString(PREF_HISTORY_JSON, "[]")
                .putLong(PREF_HISTORY_CLEARED_AT, maxTs)
                .remove(PREF_DELETED_TIMESTAMPS)
                .apply();
        sendSystemUiHistoryClear();
        Log.i(TAG, "Cleared all Now Playing history (watermark=" + maxTs + ")");
    }

    public synchronized void removeByTimestamps(List<?> timestamps) {
        if (timestamps == null || timestamps.isEmpty()) return;
        Set<Long> tsSet = new HashSet<>();
        for (Object obj : timestamps) {
            if (obj instanceof Number) {
                tsSet.add(((Number) obj).longValue());
            }
        }
        if (tsSet.isEmpty()) return;
        try {
            String raw = prefs.getString(PREF_HISTORY_JSON, "[]");
            JSONArray arr = new JSONArray(raw);
            JSONArray kept = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!tsSet.contains(o.optLong("timestamp", -1L))) {
                    kept.put(o);
                }
            }
            prefs.edit().putString(PREF_HISTORY_JSON, kept.toString()).apply();
        } catch (Throwable ignored) {
        }
        recordDeletedTimestamps(tsSet);
        sendSystemUiHistoryRemoveTimestamps(tsSet);
    }

    public synchronized void removeByTrackIds(List<String> mediaIds) {
        // In INowPlayingRelayService, an empty/null list signals "Clear all history".
        if (mediaIds == null || mediaIds.isEmpty()) {
            clearAllHistory();
            return;
        }
        Set<String> idSet = new HashSet<>(mediaIds);
        Set<Long> removedTimestamps = new HashSet<>();
        try {
            String raw = prefs.getString(PREF_HISTORY_JSON, "[]");
            JSONArray arr = new JSONArray(raw);
            JSONArray kept = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (idSet.contains(o.optString("mediaId", ""))) {
                    long ts = o.optLong("timestamp", -1L);
                    if (ts > 0L) {
                        removedTimestamps.add(ts);
                    }
                } else {
                    kept.put(o);
                }
            }
            prefs.edit().putString(PREF_HISTORY_JSON, kept.toString()).apply();
        } catch (Throwable ignored) {
        }
        if (!removedTimestamps.isEmpty()) {
            recordDeletedTimestamps(removedTimestamps);
            sendSystemUiHistoryRemoveTimestamps(removedTimestamps);
        }
    }

    // ---- I/O Helpers ----
    private static String httpGetString(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android 16; Pixel 9 Pro)");
            if (conn.getResponseCode() != 200) return null;
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
