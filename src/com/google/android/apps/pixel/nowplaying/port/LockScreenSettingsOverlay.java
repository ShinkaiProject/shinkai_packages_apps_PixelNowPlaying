package com.google.android.apps.pixel.nowplaying.port;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.lang.reflect.Method;

/**
 * Bridges native preferences in Pixel Now Playing's SettingsActivity:
 * - "now_playing_lockscreen_button" (SwitchPreferenceCompat)
 * - "now_playing_auto_detect" (SwitchPreferenceCompat)
 * - "now_playing_lockscreen_position" (Preference -> position adjustment dialog)
 * directly to SystemUI's NowPlayingController.
 */
public final class LockScreenSettingsOverlay {
    private static final String KEY_LOCKSCREEN_BUTTON = "now_playing_lockscreen_button";
    private static final String KEY_AUTO_DETECT = "now_playing_auto_detect";
    private static final String KEY_SCREEN_OFF_AUTO_DETECT = "now_playing_screen_off_auto_detect";
    private static final String KEY_POSITION = "now_playing_lockscreen_position";

    private static final int MIN_X_DP = -120;
    private static final int MAX_X_DP = 120;
    private static final int MIN_Y_DP = -240;
    private static final int MAX_Y_DP = 160;

    /** Returns 1 if checked, 0 if unchecked, or -1 if this key is not managed by us. */
    public static int getInitialState(Context context, String key) {
        if (context == null || key == null) return -1;
        if (KEY_LOCKSCREEN_BUTTON.equals(key)) {
            return StandaloneNowPlayingEngine.getInstance(context).isLockscreenButtonEnabled() ? 1 : 0;
        }
        if (KEY_AUTO_DETECT.equals(key)) {
            return StandaloneNowPlayingEngine.getInstance(context).isAutoDetectEnabled() ? 1 : 0;
        }
        if (KEY_SCREEN_OFF_AUTO_DETECT.equals(key)) {
            return StandaloneNowPlayingEngine.getInstance(context).isScreenOffAutoDetectEnabled()
                    ? 1 : 0;
        }
        return -1;
    }

    public static void onPreferenceChanged(Context context, String key, boolean checked) {
        if (context == null || key == null) return;
        if (KEY_LOCKSCREEN_BUTTON.equals(key)) {
            StandaloneNowPlayingEngine.getInstance(context).setLockscreenButtonEnabled(checked);
        } else if (KEY_AUTO_DETECT.equals(key)) {
            StandaloneNowPlayingEngine.getInstance(context).setAutoDetectEnabled(checked);
        } else if (KEY_SCREEN_OFF_AUTO_DETECT.equals(key)) {
            StandaloneNowPlayingEngine.getInstance(context).setScreenOffAutoDetectEnabled(checked);
        }
    }

    /** Returns initial summary string for custom preferences, or null if not managed by us. */
    public static String getInitialSummary(Context context, String key) {
        if (context == null || !KEY_POSITION.equals(key)) return null;
        StandaloneNowPlayingEngine engine = StandaloneNowPlayingEngine.getInstance(context);
        return formatSummary(engine.getAmbientOffsetX(), engine.getAmbientOffsetY());
    }

    /** Handles clicks on managed Preference items. */
    public static void onPreferenceClicked(Context context, String key, Object preference) {
        if (context == null || !KEY_POSITION.equals(key)) return;
        showPositionDialog(context, preference);
    }

    private static String formatSummary(int xDp, int yDp) {
        if (xDp == 0 && yDp == 0) {
            return "Default (0 dp)";
        }
        StringBuilder sb = new StringBuilder();
        if (yDp != 0) {
            sb.append("Vertical ").append(yDp > 0 ? "+" : "").append(yDp).append(" dp");
        }
        if (xDp != 0) {
            if (sb.length() > 0) sb.append(" \u2022 ");
            sb.append("Horizontal ").append(xDp > 0 ? "+" : "").append(xDp).append(" dp");
        }
        return sb.toString();
    }

    private static String formatVerticalLabel(int yDp) {
        if (yDp == 0) return "Vertical: Default (0 dp)";
        return "Vertical: " + (yDp > 0 ? "+" : "") + yDp + (yDp < 0 ? " dp (Up)" : " dp (Down)");
    }

    private static String formatHorizontalLabel(int xDp) {
        if (xDp == 0) return "Horizontal: Center (0 dp)";
        return "Horizontal: " + (xDp > 0 ? "+" : "") + xDp + (xDp < 0 ? " dp (Left)" : " dp (Right)");
    }

    private static void showPositionDialog(Context ctx, Object preference) {
        try {
            StandaloneNowPlayingEngine engine = StandaloneNowPlayingEngine.getInstance(ctx);
            final int[] offsetX = {engine.getAmbientOffsetX()};
            final int[] offsetY = {engine.getAmbientOffsetY()};

            float density = ctx.getResources().getDisplayMetrics().density;
            int nightMode = ctx.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            boolean isDark = nightMode == Configuration.UI_MODE_NIGHT_YES;

            int textPrimary = isDark ? Color.parseColor("#E8ECE8") : Color.parseColor("#191D19");
            int textSecondary = isDark ? Color.parseColor("#A4ACA4") : Color.parseColor("#575E57");
            int previewBg = isDark ? Color.parseColor("#121712") : Color.parseColor("#263026");
            int previewStroke = isDark ? Color.parseColor("#354035") : Color.parseColor("#4C5A4C");
            int chipBg = isDark ? Color.parseColor("#272F27") : Color.parseColor("#E3EAE3");
            int chipText = isDark ? Color.parseColor("#CFE2CF") : Color.parseColor("#213822");

            LinearLayout root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(density, 20), dp(density, 12), dp(density, 20), dp(density, 8));
            root.setGravity(Gravity.CENTER_HORIZONTAL);

            // Mini Lock Screen Preview
            FrameLayout preview = new FrameLayout(ctx);
            GradientDrawable previewDrawable = new GradientDrawable();
            previewDrawable.setShape(GradientDrawable.RECTANGLE);
            previewDrawable.setCornerRadius(dp(density, 18));
            previewDrawable.setColor(previewBg);
            previewDrawable.setStroke(dp(density, 2), previewStroke);
            preview.setBackground(previewDrawable);
            preview.setClipChildren(true);

            TextView mockClock = new TextView(ctx);
            mockClock.setText("12:30");
            mockClock.setTextColor(Color.parseColor("#CBE5CB"));
            mockClock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
            mockClock.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            FrameLayout.LayoutParams clockLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            clockLp.topMargin = dp(density, 18);
            preview.addView(mockClock, clockLp);

            // Mock fingerprint icon
            View mockFp = new View(ctx);
            GradientDrawable fpBg = new GradientDrawable();
            fpBg.setShape(GradientDrawable.OVAL);
            fpBg.setColor(Color.argb(65, 255, 255, 255));
            fpBg.setStroke(dp(density, 1), Color.argb(110, 255, 255, 255));
            mockFp.setBackground(fpBg);
            FrameLayout.LayoutParams fpLp = new FrameLayout.LayoutParams(
                    dp(density, 20), dp(density, 20), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            fpLp.bottomMargin = dp(density, 24);
            preview.addView(mockFp, fpLp);

            // Mock Ambient Now Playing indicator that moves live with sliders
            TextView mockAmbient = new TextView(ctx);
            mockAmbient.setText("\u266A  Song Title");
            mockAmbient.setTextColor(Color.WHITE);
            mockAmbient.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            mockAmbient.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setShape(GradientDrawable.RECTANGLE);
            pillBg.setCornerRadius(dp(density, 8));
            pillBg.setColor(Color.argb(75, 203, 229, 203));
            mockAmbient.setBackground(pillBg);
            mockAmbient.setPadding(dp(density, 7), dp(density, 2), dp(density, 7), dp(density, 2));
            FrameLayout.LayoutParams ambientLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            ambientLp.bottomMargin = dp(density, 52);
            preview.addView(mockAmbient, ambientLp);

            LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(
                    dp(density, 128), dp(density, 186));
            prevLp.bottomMargin = dp(density, 14);
            root.addView(preview, prevLp);

            // Vertical offset label & SeekBar
            TextView yLabel = new TextView(ctx);
            yLabel.setText(formatVerticalLabel(offsetY[0]));
            yLabel.setTextColor(textPrimary);
            yLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            yLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            root.addView(yLabel, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            SeekBar ySeek = new SeekBar(ctx);
            ySeek.setMax(MAX_Y_DP - MIN_Y_DP);
            ySeek.setProgress(offsetY[0] - MIN_Y_DP);
            LinearLayout.LayoutParams ySeekLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ySeekLp.bottomMargin = dp(density, 10);
            root.addView(ySeek, ySeekLp);

            // Horizontal offset label & SeekBar
            TextView xLabel = new TextView(ctx);
            xLabel.setText(formatHorizontalLabel(offsetX[0]));
            xLabel.setTextColor(textPrimary);
            xLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            xLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            root.addView(xLabel, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            SeekBar xSeek = new SeekBar(ctx);
            xSeek.setMax(MAX_X_DP - MIN_X_DP);
            xSeek.setProgress(offsetX[0] - MIN_X_DP);
            LinearLayout.LayoutParams xSeekLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            xSeekLp.bottomMargin = dp(density, 12);
            root.addView(xSeek, xSeekLp);

            // Helper to keep preview & labels synced (preview scale ~0.26 of real dp)
            final float previewScale = 0.26f;
            Runnable updateUi = () -> {
                yLabel.setText(formatVerticalLabel(offsetY[0]));
                xLabel.setText(formatHorizontalLabel(offsetX[0]));
                mockAmbient.setTranslationX(offsetX[0] * previewScale * density);
                mockAmbient.setTranslationY(offsetY[0] * previewScale * density);
            };
            updateUi.run();

            ySeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    offsetY[0] = progress + MIN_Y_DP;
                    updateUi.run();
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {}

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {}
            });

            xSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    offsetX[0] = progress + MIN_X_DP;
                    updateUi.run();
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {}

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {}
            });

            // Quick preset chips row
            LinearLayout presetRow = new LinearLayout(ctx);
            presetRow.setOrientation(LinearLayout.HORIZONTAL);
            presetRow.setGravity(Gravity.CENTER);
            String[] labels = {"Up (-80)", "Default", "Down (+48)"};
            int[] presetYs = {-80, 0, 48};
            for (int i = 0; i < labels.length; i++) {
                final int targetY = presetYs[i];
                TextView chip = new TextView(ctx);
                chip.setText(labels[i]);
                chip.setTextColor(chipText);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                GradientDrawable cBg = new GradientDrawable();
                cBg.setShape(GradientDrawable.RECTANGLE);
                cBg.setCornerRadius(dp(density, 16));
                cBg.setColor(chipBg);
                chip.setBackground(cBg);
                chip.setPadding(dp(density, 12), dp(density, 6), dp(density, 12), dp(density, 6));
                chip.setOnClickListener(v -> {
                    offsetX[0] = 0;
                    offsetY[0] = targetY;
                    xSeek.setProgress(0 - MIN_X_DP);
                    ySeek.setProgress(targetY - MIN_Y_DP);
                    updateUi.run();
                });
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) cLp.setMarginStart(dp(density, 8));
                presetRow.addView(chip, cLp);
            }
            root.addView(presetRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView hint = new TextView(ctx);
            hint.setText("Move Ambient Now Playing vertically or horizontally on the lock screen.");
            hint.setTextColor(textSecondary);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(dp(density, 4), dp(density, 10), dp(density, 4), 0);
            root.addView(hint, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            new AlertDialog.Builder(ctx)
                    .setTitle("Lock screen position")
                    .setView(root)
                    .setPositiveButton("Apply", (d, w) -> {
                        engine.setAmbientOffset(offsetX[0], offsetY[0]);
                        updatePreferenceSummary(preference, formatSummary(offsetX[0], offsetY[0]));
                    })
                    .setNeutralButton("Reset", (d, w) -> {
                        engine.setAmbientOffset(0, 0);
                        updatePreferenceSummary(preference, formatSummary(0, 0));
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    private static void updatePreferenceSummary(Object preference, String summary) {
        if (preference == null) return;
        try {
            Method setSummary = preference.getClass().getMethod("n", CharSequence.class);
            setSummary.invoke(preference, summary);
        } catch (Throwable ignored) {
        }
    }

    private static int dp(float density, int value) {
        return Math.round(value * density);
    }
}
