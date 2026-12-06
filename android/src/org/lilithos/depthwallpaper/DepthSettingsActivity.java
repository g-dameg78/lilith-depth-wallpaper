package org.lilithos.depthwallpaper;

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

import java.io.File;
import java.util.Locale;

/**
 * Clean native settings & live-wallpaper launcher for Lilith 4D Depth Parallax.
 */
public final class DepthSettingsActivity extends Activity {
    private SharedPreferences prefs;
    private TextView statusText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(DepthWallpaperService.PREFS_NAME, MODE_PRIVATE);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B0D14"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("Lilith 4D Depth Wallpaper");
        title.setTextColor(Color.parseColor("#C5A3FF"));
        title.setTextSize(22f);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Multi-monitor OpenGL ES 3.0 off-axis depth mesh.\nPacks directory: "
                + DepthWallpaperService.getPackDirectory(this).getAbsolutePath());
        sub.setTextColor(Color.parseColor("#9B95B2"));
        sub.setTextSize(13f);
        sub.setPadding(0, dp(6), 0, dp(16));
        root.addView(sub);

        addSlider(root, "3D Depth Strength", DepthWallpaperService.KEY_STRENGTH, 0.030f, 0.0f, 0.080f);
        addSlider(root, "Focus Plane (screen glass)", DepthWallpaperService.KEY_FOCUS, 0.55f, 0.0f, 1.0f);
        addSlider(root, "Ambient Drift Speed", DepthWallpaperService.KEY_DRIFT, 0.42f, 0.0f, 1.50f);

        Button applyBtn = makeButton("Set as Live Wallpaper");
        applyBtn.setOnClickListener(v -> {
            Intent intent = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
            intent.putExtra(
                    WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    new ComponentName(this, DepthWallpaperService.class));
            startActivity(intent);
        });
        root.addView(applyBtn);

        Button reloadBtn = makeButton("Reload Packs from /sdcard/Lilith4D");
        reloadBtn.setOnClickListener(v -> {
            int gen = prefs.getInt(DepthWallpaperService.KEY_RELOAD_GEN, 0) + 1;
            prefs.edit().putInt(DepthWallpaperService.KEY_RELOAD_GEN, gen).apply();
            refreshStatus();
        });
        root.addView(reloadBtn);

        statusText = new TextView(this);
        statusText.setTextColor(Color.parseColor("#D6D2E6"));
        statusText.setTextSize(12f);
        statusText.setPadding(0, dp(16), 0, 0);
        root.addView(statusText);

        setContentView(scroll);
        refreshStatus();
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

    private Button makeButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.parseColor("#4D3380"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        b.setLayoutParams(lp);
        return b;
    }

    private void refreshStatus() {
        File dir = DepthWallpaperService.getPackDirectory(this);
        StringBuilder sb = new StringBuilder("Detected packs in ").append(dir.getAbsolutePath()).append(":\n");
        String[] stems = {"display_0", "display_1", "default"};
        for (String s : stems) {
            File c = new File(dir, s + ".png");
            File d = new File(new File(dir, "depth"), s + ".depth_rg8.png");
            sb.append("  ").append(s)
                    .append(": color=").append(c.isFile() ? "OK" : "missing")
                    .append(", depth_rg8=").append(d.isFile() ? "OK" : "missing")
                    .append("\n");
        }
        statusText.setText(sb.toString());
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
