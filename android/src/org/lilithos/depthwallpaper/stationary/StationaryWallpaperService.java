package org.lilithos.depthwallpaper.stationary;

import android.content.Context;
import android.content.SharedPreferences;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.os.Environment;
import android.os.SystemClock;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.SurfaceHolder;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Stationary-screen OpenGL ES 3.0 live wallpaper service (desktops, dual-4K monitors, TVs, SBCs).
 *
 * Key stationary-display engineering guarantees:
 * 1. Calls SurfaceHolder.setFixedSize(<= 1920x1080) BEFORE EGL surface creation so SBC display
 *    compositors (e.g., RK3588 VOP2 with 4096px max plane width) never receive Android's wide
 *    multi-page scrolling virtual canvas (e.g., 5970x3840) that corrupts scanout stride.
 * 2. Pure ambient breathing drift + mouse/pointer Angle-of-View steering (zero gyroscope assumed).
 * 3. Phase-synced multi-monitor support with per-display pack lookup (display_0 / display_1).
 */
public final class StationaryWallpaperService extends WallpaperService {
    private static final String TAG = "Lilith4DStationary";
    public static final String PREFS_NAME = "lilith_stationary_prefs";
    public static final String KEY_STRENGTH = "strength";
    public static final String KEY_FOCUS = "focus";
    public static final String KEY_DRIFT_SPEED = "drift_speed";
    public static final String KEY_DRIFT_AMP = "drift_amp";
    public static final String KEY_ACTIVE_PACK = "active_pack";
    public static final String KEY_RELOAD_GEN = "reload_gen";

    // Fixed EGL render buffer cap: always well below 4096px VOP2 plane limit; hardware-scales cleanly to 4K.
    private static final int MAX_EGL_W = 1920;
    private static final int MAX_EGL_H = 1080;

    private static boolean isColorImageName(String low) {
        if (low.endsWith(".depth.png") || low.endsWith(".depth_rg8.png") || low.endsWith(".depth_preview8.png")) {
            return false;
        }
        return low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg");
    }

    public static File findDepthFile(File dir, String stem) {
        if (dir == null || stem == null || stem.isEmpty()) return null;
        File[] candidates = new File[]{
                new File(new File(dir, "depth"), stem + ".depth_rg8.png"),
                new File(dir, stem + ".depth_rg8.png"),
                new File(new File(dir, "depth"), stem + ".depth.png"),
                new File(dir, stem + ".depth.png"),
        };
        for (File f : candidates) {
            if (f.isFile() && f.canRead()) return f;
        }
        return null;
    }

    private static boolean hasImagePacks(File dir) {
        if (dir == null || !dir.isDirectory() || !dir.canRead()) return false;
        File[] files = dir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            if (!f.isFile() || !f.canRead()) continue;
            if (isColorImageName(f.getName().toLowerCase())) return true;
        }
        return false;
    }

    public static File getPackDirectory(Context ctx) {
        File ext = Environment.getExternalStorageDirectory();
        File shared = new File(ext, "Lilith4D");
        if (hasImagePacks(shared)) return shared;
        if (ctx != null) {
            File appPacks = ctx.getExternalFilesDir("packs");
            if (hasImagePacks(appPacks)) return appPacks;
            if (appPacks != null) {
                if (!appPacks.exists()) appPacks.mkdirs();
                return appPacks;
            }
        }
        return shared;
    }

    public static List<String> listAvailablePacks(Context ctx) {
        File dir = getPackDirectory(ctx);
        List<String> stems = new ArrayList<>();
        if (dir == null || !dir.isDirectory()) return stems;
        File[] files = dir.listFiles();
        if (files == null) return stems;
        for (File f : files) {
            if (!f.isFile()) continue;
            String n = f.getName();
            if (isColorImageName(n.toLowerCase())) {
                int dot = n.lastIndexOf('.');
                if (dot > 0) {
                    String stem = n.substring(0, dot);
                    if (!stems.contains(stem)) stems.add(stem);
                }
            }
        }
        Collections.sort(stems);
        return stems;
    }

    @Override
    public Engine onCreateEngine() {
        return new StationaryEngine();
    }

    private final class StationaryEngine extends Engine
            implements SharedPreferences.OnSharedPreferenceChangeListener {

        private final Object lock = new Object();
        private SurfaceHolder currentHolder = null;
        private int fixedW = MAX_EGL_W;
        private int fixedH = MAX_EGL_H;
        private boolean surfaceReady = false;
        private boolean visible = false;
        private boolean running = false;
        private boolean needsReload = true;
        private Thread renderThread = null;

        private int displayId = Display.DEFAULT_DISPLAY;
        private int displaySlot = 0;

        private volatile float prefStrength = 0.030f;
        private volatile float prefFocus = 0.55f;
        private volatile float prefDriftSpeed = 0.45f;
        private volatile float prefDriftAmp = 0.72f;
        private volatile String prefActivePack = "";
        private volatile float packStrength = -1f;
        private volatile float packFocus = -1f;

        private volatile float pointerX = 0f, pointerY = 0f;
        private volatile long lastPointerMs = 0L;

        @Override
        public void onCreate(SurfaceHolder surfaceHolder) {
            super.onCreate(surfaceHolder);
            setTouchEventsEnabled(true);
            setOffsetNotificationsEnabled(false);

            int physW = MAX_EGL_W;
            int physH = MAX_EGL_H;
            try {
                Context dc = getDisplayContext();
                if (dc != null && dc.getDisplay() != null) {
                    Display d = dc.getDisplay();
                    displayId = d.getDisplayId();
                    Display.Mode m = d.getMode();
                    if (m != null && m.getPhysicalWidth() > 0 && m.getPhysicalHeight() > 0) {
                        physW = m.getPhysicalWidth();
                        physH = m.getPhysicalHeight();
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Display mode lookup failed; defaulting to 1920x1080", t);
            }
            displaySlot = (displayId == Display.DEFAULT_DISPLAY) ? 0 : 1;

            // Clamp physical aspect ratio strictly into <= 1920x1080 (even integers for AFBC/VOP2 safety)
            float scale = Math.min((float) MAX_EGL_W / Math.max(1, physW),
                                   (float) MAX_EGL_H / Math.max(1, physH));
            scale = Math.min(1.0f, scale);
            fixedW = Math.max(2, (Math.round(physW * scale) / 2) * 2);
            fixedH = Math.max(2, (Math.round(physH * scale) / 2) * 2);

            try {
                surfaceHolder.setFixedSize(fixedW, fixedH);
            } catch (Throwable t) {
                Log.w(TAG, "setFixedSize in onCreate failed", t);
            }
            Log.i(TAG, "Stationary engine created displayId=" + displayId + " slot=" + displaySlot
                    + " phys=" + physW + "x" + physH + " fixedEGL=" + fixedW + "x" + fixedH);

            SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            readPrefs(sp);
            sp.registerOnSharedPreferenceChangeListener(this);
        }

        private void readPrefs(SharedPreferences sp) {
            prefStrength = sp.getFloat(KEY_STRENGTH, 0.030f);
            prefFocus = sp.getFloat(KEY_FOCUS, 0.55f);
            prefDriftSpeed = sp.getFloat(KEY_DRIFT_SPEED, 0.45f);
            prefDriftAmp = sp.getFloat(KEY_DRIFT_AMP, 0.72f);
            prefActivePack = sp.getString(KEY_ACTIVE_PACK, "");
        }

        @Override
        public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
            readPrefs(sp);
            if (KEY_RELOAD_GEN.equals(key) || KEY_ACTIVE_PACK.equals(key)) {
                synchronized (lock) {
                    needsReload = true;
                    lock.notifyAll();
                }
            }
        }

        @Override
        public void onSurfaceCreated(SurfaceHolder holder) {
            super.onSurfaceCreated(holder);
            try {
                holder.setFixedSize(fixedW, fixedH);
            } catch (Throwable t) {
                Log.w(TAG, "setFixedSize in onSurfaceCreated failed", t);
            }
            synchronized (lock) {
                currentHolder = holder;
                surfaceReady = false;
                needsReload = true;
            }
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            super.onSurfaceChanged(holder, format, width, height);
            Log.i(TAG, "onSurfaceChanged displayId=" + displayId + " reported=" + width + "x" + height
                    + " targetFixed=" + fixedW + "x" + fixedH);
            if (width > MAX_EGL_W || height > MAX_EGL_H) {
                // Re-enforce VOP2-safe fixed buffer size whenever Android tries to expand to scrolling width
                try {
                    holder.setFixedSize(fixedW, fixedH);
                } catch (Throwable ignored) {}
                return;
            }
            synchronized (lock) {
                currentHolder = holder;
                surfaceReady = true;
                if (!running) {
                    running = true;
                    renderThread = new Thread(this::renderLoop, "Lilith4DStat-d" + displayId);
                    renderThread.start();
                }
                lock.notifyAll();
            }
        }

        @Override
        public void onVisibilityChanged(boolean isVisible) {
            super.onVisibilityChanged(isVisible);
            synchronized (lock) {
                visible = isVisible;
                lock.notifyAll();
            }
        }

        @Override
        public void onTouchEvent(MotionEvent event) {
            if (event == null) return;
            float w = Math.max(1f, fixedW);
            float h = Math.max(1f, fixedH);
            pointerX = Math.max(-1f, Math.min(1f, (event.getX() / w) * 2f - 1f));
            pointerY = Math.max(-1f, Math.min(1f, (event.getY() / h) * 2f - 1f));
            lastPointerMs = SystemClock.uptimeMillis();
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder holder) {
            super.onSurfaceDestroyed(holder);
            stopRenderThread();
        }

        @Override
        public void onDestroy() {
            super.onDestroy();
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(this);
            stopRenderThread();
        }

        private void stopRenderThread() {
            Thread t;
            synchronized (lock) {
                running = false;
                surfaceReady = false;
                t = renderThread;
                renderThread = null;
                lock.notifyAll();
            }
            if (t != null) {
                try {
                    t.join(1500);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private File findImageForStem(File dir, String stem) {
            if (stem == null || stem.isEmpty()) return null;
            for (String ext : new String[]{".png", ".jpg", ".jpeg"}) {
                File f = new File(dir, stem + ext);
                if (f.isFile() && f.canRead()) return f;
            }
            return null;
        }

        private void loadDisplayPack(StationaryPomRenderer renderer) {
            File dir = getPackDirectory(StationaryWallpaperService.this);
            List<String> candidates = new ArrayList<>();
            if (prefActivePack != null && !prefActivePack.isEmpty()) {
                candidates.add(prefActivePack);
            }
            candidates.add("display_" + displayId);
            candidates.add("display_" + displaySlot);
            candidates.add("default");

            File chosenColor = null;
            String chosenStem = null;
            for (String stem : candidates) {
                File f = findImageForStem(dir, stem);
                if (f != null) {
                    chosenColor = f;
                    chosenStem = stem;
                    break;
                }
            }
            if (chosenColor == null) {
                List<String> avail = listAvailablePacks(StationaryWallpaperService.this);
                if (!avail.isEmpty()) {
                    chosenStem = avail.get(0);
                    chosenColor = findImageForStem(dir, chosenStem);
                }
            }
            if (chosenColor == null) {
                Log.i(TAG, "No pack found in " + dir + " for displayId=" + displayId + "; using fallback");
                return;
            }
            File depthRg8 = findDepthFile(dir, chosenStem);
            renderer.loadPack(chosenColor, depthRg8);

            packStrength = -1f;
            packFocus = -1f;
            File metaFile = new File(dir, chosenStem + ".parallax.json");
            if (metaFile.isFile()) {
                try (FileInputStream fis = new FileInputStream(metaFile)) {
                    byte[] buf = new byte[(int) Math.min(metaFile.length(), 65536)];
                    int n = fis.read(buf);
                    if (n > 0) {
                        JSONObject j = new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
                        if (j.has("strength")) packStrength = (float) j.getDouble("strength");
                        if (j.has("focus")) packFocus = (float) j.getDouble("focus");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Failed reading " + metaFile, t);
                }
            }
        }

        private void renderLoop() {
            EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
            EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
            EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
            StationaryPomRenderer renderer = new StationaryPomRenderer();

            try {
                eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
                int[] ver = new int[2];
                if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) {
                    throw new RuntimeException("eglInitialize failed");
                }
                int[] cfgAttr = {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, 0x00000040, // EGL_OPENGL_ES3_BIT
                        EGL14.EGL_NONE
                };
                EGLConfig[] configs = new EGLConfig[1];
                int[] numCfg = new int[1];
                if (!EGL14.eglChooseConfig(eglDisplay, cfgAttr, 0, configs, 0, 1, numCfg, 0) || numCfg[0] == 0) {
                    throw new RuntimeException("eglChooseConfig failed");
                }
                int[] ctxAttr = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE };
                eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
                if (eglContext == EGL14.EGL_NO_CONTEXT) {
                    throw new RuntimeException("eglCreateContext failed");
                }

                SurfaceHolder holder;
                synchronized (lock) { holder = currentHolder; }
                int[] surfAttr = { EGL14.EGL_NONE };
                eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], holder, surfAttr, 0);
                if (eglSurface == EGL14.EGL_NO_SURFACE) {
                    throw new RuntimeException("eglCreateWindowSurface failed");
                }
                if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                    throw new RuntimeException("eglMakeCurrent failed");
                }
                EGL14.eglSwapInterval(eglDisplay, 1);

                int[] qW = new int[1];
                int[] qH = new int[1];
                EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, qW, 0);
                EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, qH, 0);
                Log.i(TAG, "EGL active on displayId=" + displayId + " actualEGL=" + qW[0] + "x" + qH[0]);

                renderer.init();
                renderer.resize(Math.max(1, qW[0]), Math.max(1, qH[0]));

                float camX = 0f, camY = 0f;
                long tStart = SystemClock.uptimeMillis();
                int lastW = qW[0], lastH = qH[0];

                while (true) {
                    boolean doReload;
                    synchronized (lock) {
                        while (running && (!visible || !surfaceReady) && !needsReload) {
                            try { lock.wait(500); } catch (InterruptedException ignored) {}
                        }
                        if (!running) break;
                        doReload = needsReload;
                        needsReload = false;
                    }

                    if (doReload) loadDisplayPack(renderer);

                    EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, qW, 0);
                    EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, qH, 0);
                    if (qW[0] > 0 && qH[0] > 0 && (qW[0] != lastW || qH[0] != lastH)) {
                        lastW = qW[0];
                        lastH = qH[0];
                        renderer.resize(lastW, lastH);
                        Log.i(TAG, "EGL resized displayId=" + displayId + " -> " + lastW + "x" + lastH);
                    }

                    long now = SystemClock.uptimeMillis();
                    float sec = (now - tStart) * 0.001f * prefDriftSpeed;
                    float phase = displaySlot * 0.85f;
                    float amp = prefDriftAmp;
                    float dx = (float) Math.sin(sec * 0.72f + phase) * amp;
                    float dy = (float) Math.sin(sec * 1.08f + 0.7f + phase) * (amp * 0.55f);

                    long idleMs = now - lastPointerMs;
                    float idleFade = Math.max(0f, Math.min(1f, (idleMs - 2500f) / 3000f));
                    float tx = pointerX * (1f - 0.75f * idleFade) + dx * (0.25f + 0.75f * idleFade);
                    float ty = pointerY * (1f - 0.75f * idleFade) + dy * (0.25f + 0.75f * idleFade);

                    camX += (tx - camX) * 0.06f;
                    camY += (ty - camY) * 0.06f;

                    float strength = prefStrength > 0f ? prefStrength : (packStrength > 0f ? packStrength : 0.030f);
                    float focus = prefFocus >= 0f ? prefFocus : (packFocus >= 0f ? packFocus : 0.55f);

                    renderer.draw(camX, camY, strength, focus);
                    EGL14.eglSwapBuffers(eglDisplay, eglSurface);
                    SystemClock.sleep(16);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Stationary render loop error on displayId=" + displayId, t);
            } finally {
                try { renderer.release(); } catch (Throwable ignored) {}
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                    EGL14.eglTerminate(eglDisplay);
                }
            }
        }
    }
}
