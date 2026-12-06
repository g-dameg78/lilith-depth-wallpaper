package org.lilithos.depthwallpaper.stationary;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.GLES30;
import android.opengl.GLUtils;
import android.util.Log;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Mali/SBC-safe OpenGL ES 3.0 Fragment-Shader 8-Tap Binary-Refined POM renderer.
 * Draws a single 4-vertex fullscreen strip (no vertex texture fetches, no index buffers,
 * no depth buffer) so stationary GPUs (RK3588 Mali-G610, Android TV, desktop) render cleanly
 * with zero geometry tearing or driver quirks.
 */
public final class StationaryPomRenderer {
    private static final String TAG = "Lilith4DStationary";
    private static final int MAX_TEX_W = 2560;
    private static final int MAX_TEX_H = 1440;

    private static final String VERT_SRC =
            "#version 300 es\n" +
            "precision highp float;\n" +
            "layout(location = 0) in vec2 aPos;\n" +
            "out vec2 vScreenUv;\n" +
            "void main() {\n" +
            "  vScreenUv = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5);\n" +
            "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
            "}\n";

    private static final String FRAG_SRC =
            "#version 300 es\n" +
            "precision highp float;\n" +
            "in vec2 vScreenUv;\n" +
            "uniform sampler2D uColor;\n" +
            "uniform sampler2D uDepthRg8;\n" +
            "uniform vec2 uCamera;\n" +
            "uniform float uStrength;\n" +
            "uniform float uFocus;\n" +
            "uniform vec2 uCoverScale;\n" +
            "out vec4 outColor;\n" +
            "\n" +
            "float sampleDepth(vec2 uv) {\n" +
            "  vec2 rg = texture(uDepthRg8, clamp(uv, 0.0, 1.0)).rg;\n" +
            "  return clamp(rg.r + rg.g / 255.0, 0.0, 1.0);\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "  // Aspect-preserving cover mapping + gentle overscan to prevent edge smearing\n" +
            "  float overscan = 1.0 + uStrength * 2.4;\n" +
            "  vec2 centered = (vScreenUv - 0.5) / (uCoverScale * overscan) + 0.5;\n" +
            "  vec2 p = uCamera * uStrength;\n" +
            "\n" +
            "  // 8-tap forward raymarch + 3-step binary refinement (Parallax Occlusion Mapping)\n" +
            "  const int STEPS = 8;\n" +
            "  float stepH = 1.0 / float(STEPS);\n" +
            "  vec2 uvLo = centered;\n" +
            "  vec2 uvHi = centered;\n" +
            "  float hLo = 1.0;\n" +
            "  float hHi = 1.0;\n" +
            "  bool hit = false;\n" +
            "\n" +
            "  for (int i = 0; i <= STEPS; i++) {\n" +
            "    float h = 1.0 - float(i) * stepH;\n" +
            "    vec2 uv = centered - p * (h - uFocus);\n" +
            "    float d = sampleDepth(uv);\n" +
            "    if (d >= h) {\n" +
            "      hHi = h;\n" +
            "      uvHi = uv;\n" +
            "      hit = true;\n" +
            "      break;\n" +
            "    }\n" +
            "    hLo = h;\n" +
            "    uvLo = uv;\n" +
            "  }\n" +
            "\n" +
            "  vec2 finalUv = uvHi;\n" +
            "  if (hit) {\n" +
            "    float lo = hHi;\n" +
            "    float hi = hLo;\n" +
            "    for (int b = 0; b < 3; b++) {\n" +
            "      float mid = 0.5 * (lo + hi);\n" +
            "      vec2 uvMid = centered - p * (mid - uFocus);\n" +
            "      if (sampleDepth(uvMid) >= mid) {\n" +
            "        lo = mid;\n" +
            "      } else {\n" +
            "        hi = mid;\n" +
            "      }\n" +
            "    }\n" +
            "    finalUv = centered - p * (0.5 * (lo + hi) - uFocus);\n" +
            "  } else {\n" +
            "    float d = sampleDepth(centered);\n" +
            "    finalUv = centered - p * (d - uFocus);\n" +
            "  }\n" +
            "\n" +
            "  vec3 col = texture(uColor, clamp(finalUv, 0.001, 0.999)).rgb;\n" +
            "  outColor = vec4(col, 1.0);\n" +
            "}\n";

    private int program = 0;
    private int vao = 0, vbo = 0;
    private int texColor = 0, texDepth = 0;
    private int imgW = 1920, imgH = 1080;
    private int surfaceW = 1920, surfaceH = 1080;

    private int uColorLoc, uDepthLoc, uCameraLoc, uStrengthLoc, uFocusLoc, uCoverLoc;

    public void init() {
        Log.i(TAG, "GL_RENDERER=" + GLES30.glGetString(GLES30.GL_RENDERER)
                + " GL_VERSION=" + GLES30.glGetString(GLES30.GL_VERSION));
        program = linkProgram(VERT_SRC, FRAG_SRC);
        uColorLoc = GLES30.glGetUniformLocation(program, "uColor");
        uDepthLoc = GLES30.glGetUniformLocation(program, "uDepthRg8");
        uCameraLoc = GLES30.glGetUniformLocation(program, "uCamera");
        uStrengthLoc = GLES30.glGetUniformLocation(program, "uStrength");
        uFocusLoc = GLES30.glGetUniformLocation(program, "uFocus");
        uCoverLoc = GLES30.glGetUniformLocation(program, "uCoverScale");

        buildFullscreenQuad();
        uploadFallbackTextures();
    }

    public void resize(int w, int h) {
        surfaceW = Math.max(1, w);
        surfaceH = Math.max(1, h);
        GLES30.glViewport(0, 0, surfaceW, surfaceH);
    }

    public boolean loadPack(File colorFile, File depthRg8File) {
        if (colorFile == null || !colorFile.isFile()) {
            Log.w(TAG, "Color file missing: " + colorFile);
            return false;
        }
        Bitmap cBmp = decodeCapped(colorFile, MAX_TEX_W, MAX_TEX_H);
        if (cBmp == null) return false;

        Bitmap dBmp = (depthRg8File != null && depthRg8File.isFile())
                ? decodeCapped(depthRg8File, MAX_TEX_W, MAX_TEX_H)
                : null;

        int newColor = uploadBitmap(cBmp);
        imgW = cBmp.getWidth();
        imgH = cBmp.getHeight();
        cBmp.recycle();

        boolean hasDepth = (dBmp != null);
        int newDepth;
        if (dBmp != null) {
            newDepth = uploadBitmap(dBmp);
            dBmp.recycle();
        } else {
            newDepth = createFlatDepthTexture();
        }

        if (texColor != 0) GLES30.glDeleteTextures(1, new int[]{texColor}, 0);
        if (texDepth != 0) GLES30.glDeleteTextures(1, new int[]{texDepth}, 0);
        texColor = newColor;
        texDepth = newDepth;
        Log.i(TAG, "Loaded stationary pack " + colorFile.getName()
                + " (" + imgW + "x" + imgH + ") depth=" + (hasDepth ? "16bit-RG8" : "FALLBACK-FLAT"));
        return true;
    }

    public void draw(float camX, float camY, float strength, float focus) {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glViewport(0, 0, surfaceW, surfaceH);
        GLES30.glClearColor(0.02f, 0.02f, 0.04f, 1f);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);

        float winAsp = (float) surfaceW / (float) Math.max(1, surfaceH);
        float imgAsp = (float) imgW / (float) Math.max(1, imgH);
        float coverX = imgAsp > winAsp ? imgAsp / winAsp : 1.0f;
        float coverY = imgAsp > winAsp ? 1.0f : winAsp / imgAsp;

        GLES30.glUseProgram(program);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texColor);
        GLES30.glUniform1i(uColorLoc, 0);

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texDepth);
        GLES30.glUniform1i(uDepthLoc, 1);

        GLES30.glUniform2f(uCameraLoc, camX, camY);
        GLES30.glUniform1f(uStrengthLoc, strength);
        GLES30.glUniform1f(uFocusLoc, focus);
        GLES30.glUniform2f(uCoverLoc, coverX, coverY);

        GLES30.glBindVertexArray(vao);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
        GLES30.glBindVertexArray(0);
    }

    public void release() {
        if (texColor != 0) { GLES30.glDeleteTextures(1, new int[]{texColor}, 0); texColor = 0; }
        if (texDepth != 0) { GLES30.glDeleteTextures(1, new int[]{texDepth}, 0); texDepth = 0; }
        if (vbo != 0) { GLES30.glDeleteBuffers(1, new int[]{vbo}, 0); vbo = 0; }
        if (vao != 0) { GLES30.glDeleteVertexArrays(1, new int[]{vao}, 0); vao = 0; }
        if (program != 0) { GLES30.glDeleteProgram(program); program = 0; }
    }

    private void buildFullscreenQuad() {
        float[] verts = new float[]{
                -1f, -1f,
                 1f, -1f,
                -1f,  1f,
                 1f,  1f
        };
        int[] tmp = new int[1];
        GLES30.glGenVertexArrays(1, tmp, 0);
        vao = tmp[0];
        GLES30.glBindVertexArray(vao);

        GLES30.glGenBuffers(1, tmp, 0);
        vbo = tmp[0];
        FloatBuffer fb = ByteBuffer.allocateDirect(verts.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(verts).position(0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.length * 4, fb, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);
        GLES30.glBindVertexArray(0);
    }

    private void uploadFallbackTextures() {
        Bitmap c = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                int r = 12 + (y / 4);
                int g = 10 + (x / 5);
                int b = 28 + (y / 2);
                c.setPixel(x, y, 0xFF000000 | (r << 16) | (g << 8) | b);
            }
        }
        texColor = uploadBitmap(c);
        c.recycle();
        texDepth = createFlatDepthTexture();
        imgW = 1920;
        imgH = 1080;
    }

    private static int createFlatDepthTexture() {
        Bitmap d = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
        d.eraseColor(0xFF800080);
        int id = uploadBitmap(d);
        d.recycle();
        return id;
    }

    private static Bitmap decodeCapped(File f, int maxW, int maxH) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int sample = 1;
        while ((bounds.outWidth / sample) > maxW * 2 || (bounds.outHeight / sample) > maxH * 2) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        opts.inPremultiplied = false;
        Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        if (bmp == null) return null;
        if (bmp.getWidth() > maxW || bmp.getHeight() > maxH) {
            float s = Math.min((float) maxW / bmp.getWidth(), (float) maxH / bmp.getHeight());
            int nw = Math.max(1, Math.round(bmp.getWidth() * s));
            int nh = Math.max(1, Math.round(bmp.getHeight() * s));
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            if (scaled != bmp) bmp.recycle();
            return scaled;
        }
        return bmp;
    }

    private static int uploadBitmap(Bitmap bmp) {
        int[] tex = new int[1];
        GLES30.glGenTextures(1, tex, 0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0]);
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0);
        return tex[0];
    }

    private static int compileShader(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES30.glGetShaderInfoLog(s);
            GLES30.glDeleteShader(s);
            throw new RuntimeException("Shader compile failed: " + log);
        }
        return s;
    }

    private static int linkProgram(String vs, String fs) {
        int v = compileShader(GLES30.GL_VERTEX_SHADER, vs);
        int f = compileShader(GLES30.GL_FRAGMENT_SHADER, fs);
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, v);
        GLES30.glAttachShader(p, f);
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        GLES30.glDeleteShader(v);
        GLES30.glDeleteShader(f);
        if (ok[0] == 0) {
            String log = GLES30.glGetProgramInfoLog(p);
            GLES30.glDeleteProgram(p);
            throw new RuntimeException("Program link failed: " + log);
        }
        return p;
    }
}
