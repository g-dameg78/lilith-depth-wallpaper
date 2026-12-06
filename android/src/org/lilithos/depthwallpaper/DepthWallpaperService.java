package org.lilithos.depthwallpaper;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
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
 * Multi-monitor OpenGL ES 3.0 live wallpaper service.
 * Each connected display spawns an independent Engine with its own EGL context and artwork pack.
 * Uses hardware gyroscope/rotation vector when available (phones), and smooth ambient drift +
 * touch/pointer angle-of-view steering on desktops/TVs without a gyroscope.
 */
public final class DepthWallpaperService extends WallpaperService {
    private static final String TAG = "Lilith4DService";
    public static final String PREFS_NAME = "lilith_depth_prefs";
    public static final String KEY_STRENGTH = "strength";
    public static final String KEY_FOCUS = "focus";
    public static final String KEY_DRIFT = "drift_speed";
    public static final String KEY_ACTIVE_PACK = "active_pack";
    public static final String KEY_RELOAD_GEN = "reload_gen";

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
        return new DepthEngine();
    }

    private final class DepthEngine extends Engine
            implements SensorEventListener, SharedPreferences.OnSharedPreferenceChangeListener {

        private final Object lock = new Object();
        private SurfaceHolder currentHolder = null;
        private int surfaceW = 1920;
        private int surfaceH = 1080;
        private boolean visible = false;
        private boolean running = false;
        private boolean needsResize = false;
        private boolean needsReload = true;
        private Thread renderThread = null;

        private int displayId = Display.DEFAULT_DISPLAY;
        private int displaySlot = 0;

        // Shared user tuning
        private volatile float prefStrength = 0.032f;
        private volatile float prefFocus = 0.55f;
        private volatile float prefDriftSpeed = 0.42f;
        private volatile String prefActivePack = "";
        private volatile float packStrength = -1f;
        private volatile float packFocus = -1f;

        // Angle-of-view state (gimbal-lock-free gyroscope angular-rate spring integrator)
        private SensorManager sensorManager;
        private Sensor gyroSensor;
        private boolean hasGyro = false;
        private long lastGyroNs = 0L;
        private float rawGyroX = 0f, rawGyroY = 0f;
        private volatile float gyroX = 0f, gyroY = 0f;

        private volatile float pointerX = 0f, pointerY = 0f;
        private volatile long lastPointerMs = 0L;
        private volatile float homeOffset = 0f;

        @Override
        public void onCreate(SurfaceHolder surfaceHolder) {
            super.onCreate(surfaceHolder);
            setTouchEventsEnabled(true);
            try {
                Context dc = getDisplayContext();
                if (dc != null && dc.getDisplay() != null) {
                    displayId = dc.getDisplay().getDisplayId();
                }
            } catch (Throwable t) {
                Log.w(TAG, "Display lookup failed; using default display 0", t);
            }
            displaySlot = (displayId == Display.DEFAULT_DISPLAY) ? 0 : 1;
            Log.i(TAG, "Engine created for displayId=" + displayId + " (slot=" + displaySlot + ")");

            SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            readPrefs(sp);
            sp.registerOnSharedPreferenceChangeListener(this);

            sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
            if (sensorManager != null) {
                gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
                hasGyro = (gyroSensor != null);
            }
            Log.i(TAG, "displayId=" + displayId + " hasGyro=" + hasGyro);
        }

        private void readPrefs(SharedPreferences sp) {
            prefStrength = sp.getFloat(KEY_STRENGTH, 0.032f);
            prefFocus = sp.getFloat(KEY_FOCUS, 0.55f);
            prefDriftSpeed = sp.getFloat(KEY_DRIFT, 0.42f);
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
            synchronized (lock) {
                currentHolder = holder;
                running = true;
                needsReload = true;
                renderThread = new Thread(this::renderLoop, "Lilith4D-d" + displayId);
                renderThread.start();
            }
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            super.onSurfaceChanged(holder, format, width, height);
            synchronized (lock) {
                currentHolder = holder;
                surfaceW = Math.max(1, width);
                surfaceH = Math.max(1, height);
                needsResize = true;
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
            if (sensorManager != null && gyroSensor != null) {
                if (isVisible) {
                    lastGyroNs = 0L;
                    rawGyroX = 0f;
                    rawGyroY = 0f;
                    gyroX = 0f;
                    gyroY = 0f;
                    sensorManager.registerListener(this, gyroSensor, SensorManager.SENSOR_DELAY_GAME);
                } else {
                    sensorManager.unregisterListener(this);
                }
            }
        }

        @Override
        public void onTouchEvent(MotionEvent event) {
            if (event == null) return;
            float w = Math.max(1f, surfaceW);
            float h = Math.max(1f, surfaceH);
            pointerX = Math.max(-1f, Math.min(1f, (event.getX() / w) * 2f - 1f));
            pointerY = Math.max(-1f, Math.min(1f, (event.getY() / h) * 2f - 1f));
            lastPointerMs = SystemClock.uptimeMillis();
        }

        @Override
        public void onOffsetsChanged(float xOffset, float yOffset, float xStep, float yStep, int xPx, int yPx) {
            homeOffset = (xOffset - 0.5f) * 0.4f;
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder holder) {
            super.onSurfaceDestroyed(holder);
            stopRenderThread();
        }

        @Override
        public void onDestroy() {
            super.onDestroy();
            if (sensorManager != null) sensorManager.unregisterListener(this);
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(this);
            stopRenderThread();
        }

        private void stopRenderThread() {
            Thread t;
            synchronized (lock) {
                running = false;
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

        @Override
        public void onSensorChanged(SensorEvent event) {
            if (event.sensor.getType() != Sensor.TYPE_GYROSCOPE) return;
            if (lastGyroNs == 0L) {
                lastGyroNs = event.timestamp;
                return;
            }
            float dt = (event.timestamp - lastGyroNs) * 1e-9f;
            lastGyroNs = event.timestamp;
            if (dt <= 0f || dt > 0.25f) return;

            // Integrate angular velocity (rad/s) with elastic return-to-center: works at any phone posture, zero gimbal lock.
            // values[1] = yaw/tilt around vertical Y axis (left/right parallax); values[0] = pitch around X axis (up/down).
            float decay = (float) Math.exp(-dt * 1.15f);
            rawGyroX = rawGyroX * decay + event.values[1] * dt * 2.2f;
            rawGyroY = rawGyroY * decay + event.values[0] * dt * 2.2f;
            rawGyroX = Math.max(-2.5f, Math.min(2.5f, rawGyroX));
            rawGyroY = Math.max(-2.5f, Math.min(2.5f, rawGyroY));

            gyroX = (float) Math.tanh(rawGyroX);
            gyroY = (float) Math.tanh(rawGyroY);
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}

        private File findImageForStem(File dir, String stem) {
            if (stem == null || stem.isEmpty()) return null;
            for (String ext : new String[]{".png", ".jpg", ".jpeg"}) {
                File f = new File(dir, stem + ext);
                if (f.isFile() && f.canRead()) return f;
            }
            return null;
        }

        private void loadDisplayPack(DepthMeshRenderer renderer) {
            File dir = getPackDirectory(DepthWallpaperService.this);
            List<String> candidates = new ArrayList<>();
            // Per-display override on multi-monitor desktops takes priority unless user explicitly picked a pack on display 0
            if (displaySlot == 0 && prefActivePack != null && !prefActivePack.isEmpty()) {
                candidates.add(prefActivePack);
            }
            candidates.add("display_" + displayId);
            candidates.add("display_" + displaySlot);
            if (prefActivePack != null && !prefActivePack.isEmpty()) {
                candidates.add(prefActivePack);
            }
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
                List<String> avail = listAvailablePacks(DepthWallpaperService.this);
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
            DepthMeshRenderer renderer = new DepthMeshRenderer();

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
                        EGL14.EGL_DEPTH_SIZE, 16,
                        EGL14.EGL_RENDERABLE_TYPE, 0x00000040,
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

                renderer.init();
                float camX = 0f, camY = 0f;
                long tStart = SystemClock.uptimeMillis();

                while (true) {
                    boolean doResize, doReload;
                    int w, h;
                    synchronized (lock) {
                        while (running && !visible && !needsReload) {
                            try { lock.wait(500); } catch (InterruptedException ignored) {}
                        }
                        if (!running) break;
                        doResize = needsResize;
                        needsResize = false;
                        doReload = needsReload;
                        needsReload = false;
                        w = surfaceW;
                        h = surfaceH;
                    }

                    if (doResize) renderer.resize(w, h);
                    if (doReload) loadDisplayPack(renderer);

                    long now = SystemClock.uptimeMillis();
                    float sec = (now - tStart) * 0.001f * prefDriftSpeed;
                    float phase = displaySlot * 0.65f;
                    float dx = (float) Math.sin(sec * 0.72f + phase) * 0.62f;
                    float dy = (float) Math.sin(sec * 1.12f + 0.7f + phase) * 0.36f;

                    float tx, ty;
                    if (hasGyro) {
                        tx = gyroX + homeOffset * 0.5f;
                        ty = gyroY;
                    } else {
                        long idleMs = now - lastPointerMs;
                        float idleFade = Math.max(0f, Math.min(1f, (idleMs - 2000f) / 3000f));
                        tx = pointerX * (1f - 0.65f * idleFade) + dx * (0.30f + 0.70f * idleFade) + homeOffset;
                        ty = pointerY * (1f - 0.65f * idleFade) + dy * (0.30f + 0.70f * idleFade);
                    }
                    camX += (tx - camX) * 0.08f;
                    camY += (ty - camY) * 0.08f;

                    float strength = prefStrength > 0f ? prefStrength : (packStrength > 0f ? packStrength : 0.032f);
                    float focus = prefFocus >= 0f ? prefFocus : (packFocus >= 0f ? packFocus : 0.55f);

                    renderer.draw(camX, camY, strength, focus);
                    EGL14.eglSwapBuffers(eglDisplay, eglSurface);
                    SystemClock.sleep(16);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Render loop error on displayId=" + displayId, t);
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
