package org.lilithos.depthwallpaper.stationary;

import android.app.Activity;
import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;
import java.util.Locale;

/**
 * Settings, live pack switcher, and safe static-wallpaper reset for Stationary Screens edition.
 */
public final class StationarySettingsActivity extends Activity {
    private SharedPreferences prefs;
    private LinearLayout packListContainer;
    private TextView statusText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(StationaryWallpaperService.PREFS_NAME, MODE_PRIVATE);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B0D14"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        root.setPadding(pad, dp(36), pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("Lilith 4D Stationary (Desktop / Dual-4K / TV)");
        title.setTextColor(Color.parseColor("#C5A3FF"));
        title.setTextSize(21f);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("VOP2-safe fixed <=1920x1080 EGL surface • Fragment 8-Tap POM • Zero-gyro ambient drift.\nPacks: "
                + StationaryWallpaperService.getPackDirectory(this).getAbsolutePath());
        sub.setTextColor(Color.parseColor("#9B95B2"));
        sub.setTextSize(12f);
        sub.setPadding(0, dp(6), 0, dp(14));
        root.addView(sub);

        addSlider(root, "3D Depth Strength", StationaryWallpaperService.KEY_STRENGTH, 0.030f, 0.0f, 0.080f);
        addSlider(root, "Focus Plane (screen glass)", StationaryWallpaperService.KEY_FOCUS, 0.55f, 0.0f, 1.0f);
        addSlider(root, "Ambient Drift Speed", StationaryWallpaperService.KEY_DRIFT_SPEED, 0.45f, 0.0f, 1.50f);
        addSlider(root, "Ambient Drift Range", StationaryWallpaperService.KEY_DRIFT_AMP, 0.72f, 0.0f, 1.00f);

        Button applyBtn = makeButton("Set as Stationary Live Wallpaper", "#623FA8");
        applyBtn.setOnClickListener(v -> {
            Intent intent = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
            intent.putExtra(
                    WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    new ComponentName(this, StationaryWallpaperService.class));
            startActivity(intent);
        });
        root.addView(applyBtn);

        Button resetBtn = makeButton("Restore Static Wallpaper (Safe Exit)", "#7A2634");
        resetBtn.setOnClickListener(v -> {
            try {
                WallpaperManager.getInstance(this).clear();
                Toast.makeText(this, "Restored default static wallpaper", Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                Toast.makeText(this, "Could not clear wallpaper: " + t.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
        root.addView(resetBtn);

        TextView packHeader = new TextView(this);
        packHeader.setText("Available 4D Wallpaper Packs (tap to switch live, or Auto per-display):");
        packHeader.setTextColor(Color.parseColor("#C5A3FF"));
        packHeader.setTextSize(14f);
        packHeader.setPadding(0, dp(18), 0, dp(6));
        root.addView(packHeader);

        packListContainer = new LinearLayout(this);
        packListContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(packListContainer);

        Button reloadBtn = makeButton("Rescan Packs", "#2A2540");
        reloadBtn.setOnClickListener(v -> {
            int gen = prefs.getInt(StationaryWallpaperService.KEY_RELOAD_GEN, 0) + 1;
            prefs.edit().putInt(StationaryWallpaperService.KEY_RELOAD_GEN, gen).apply();
            refreshPacks();
        });
        root.addView(reloadBtn);

        statusText = new TextView(this);
        statusText.setTextColor(Color.parseColor("#9B95B2"));
        statusText.setTextSize(11f);
        statusText.setPadding(0, dp(14), 0, 0);
        root.addView(statusText);

        setContentView(scroll);
        refreshPacks();
    }

    private void addSlider(LinearLayout parent, String label, String key, float defVal, float min, float max) {
        float cur = prefs.getFloat(key, defVal);
        TextView tv = new TextView(this);
        tv.setTextColor(Color.parseColor("#ECE9F7"));
        tv.setTextSize(14f);
        tv.setPadding(0, dp(10), 0, dp(4));
        tv.setText(String.format(Locale.US, "%s: %.3f", label, cur));
        parent.addView(tv);

        SeekBar sb = new SeekBar(this);
        sb.setMax(100);
        sb.setProgress(Math.round(((cur - min) / (max - min)) * 100f));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float val = min + (max - min) * (progress / 100f);
                tv.setText(String.format(Locale.US, "%s: %.3f", label, val));
                if (fromUser) prefs.edit().putFloat(key, val).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        parent.addView(sb);
    }

    private Button makeButton(String text, String bgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.parseColor(bgHex));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private void refreshPacks() {
        packListContainer.removeAllViews();
        File dir = StationaryWallpaperService.getPackDirectory(this);
        List<String> packs = StationaryWallpaperService.listAvailablePacks(this);
        String active = prefs.getString(StationaryWallpaperService.KEY_ACTIVE_PACK, "");

        Button autoBtn = makeButton((active.isEmpty() ? "★ " : "") + "Auto (display_0 / display_1 per monitor)",
                active.isEmpty() ? "#4F318C" : "#1D1B2C");
        autoBtn.setOnClickListener(v -> {
            int gen = prefs.getInt(StationaryWallpaperService.KEY_RELOAD_GEN, 0) + 1;
            prefs.edit()
                    .putString(StationaryWallpaperService.KEY_ACTIVE_PACK, "")
                    .putInt(StationaryWallpaperService.KEY_RELOAD_GEN, gen)
                    .apply();
            refreshPacks();
        });
        packListContainer.addView(autoBtn);

        if (packs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No .png/.jpg packs found in " + dir.getAbsolutePath());
            empty.setTextColor(Color.parseColor("#FF8A8A"));
            empty.setPadding(0, dp(4), 0, dp(8));
            packListContainer.addView(empty);
        } else {
            for (String stem : packs) {
                File dFile = StationaryWallpaperService.findDepthFile(dir, stem);
                boolean isSel = stem.equals(active);
                String label = (isSel ? "★ " : "") + stem + (dFile != null ? "  [16-bit 4D]" : "  [2D]");
                Button b = makeButton(label, isSel ? "#4F318C" : "#1D1B2C");
                b.setOnClickListener(v -> {
                    int gen = prefs.getInt(StationaryWallpaperService.KEY_RELOAD_GEN, 0) + 1;
                    prefs.edit()
                            .putString(StationaryWallpaperService.KEY_ACTIVE_PACK, stem)
                            .putInt(StationaryWallpaperService.KEY_RELOAD_GEN, gen)
                            .apply();
                    refreshPacks();
                });
                packListContainer.addView(b);
            }
        }
        statusText.setText("Active folder: " + dir.getAbsolutePath() + " (" + packs.size() + " packs)");
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
