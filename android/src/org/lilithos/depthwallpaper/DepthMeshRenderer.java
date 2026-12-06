package org.lilithos.depthwallpaper;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.GLES30;
import android.opengl.GLUtils;
import android.util.Log;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * OpenGL ES 3.0 Off-Axis 3D Photo Mesh renderer for 16-bit RG8 depth packs.
 * Caps decoded textures at <= 3840x2160 to stay safely within SBC VOP2 plane limits.
 */
public final class DepthMeshRenderer {
    private static final String TAG = "Lilith4DMesh";
    private static final int MAX_TEX_W = 3840;
    private static final int MAX_TEX_H = 2160;
    private static final int GRID_X = 192;
    private static final int GRID_Y = 108;

    private static final String VERT_SRC =
            "#version 300 es\n" +
            "precision highp float;\n" +
            "layout(location = 0) in vec2 aUv;\n" +
            "uniform sampler2D uDepthRg8;\n" +
            "uniform vec2 uCamera;\n" +
            "uniform float uStrength;\n" +
            "uniform float uFocus;\n" +
            "uniform vec2 uTexel;\n" +
            "uniform vec2 uCoverScale;\n" +
            "out vec2 vUv;\n" +
            "out float vStretch;\n" +
            "float sampleDepth(vec2 uv) {\n" +
            "  vec2 rg = texture(uDepthRg8, clamp(uv, 0.0, 1.0)).rg;\n" +
            "  return rg.r + rg.g / 255.0;\n" +
            "}\n" +
            "void main() {\n" +
            "  vUv = aUv;\n" +
            "  float d = sampleDepth(aUv);\n" +
            "  float dL = sampleDepth(aUv - vec2(uTexel.x, 0.0));\n" +
            "  float dR = sampleDepth(aUv + vec2(uTexel.x, 0.0));\n" +
            "  float dU = sampleDepth(aUv - vec2(0.0, uTexel.y));\n" +
            "  float dD = sampleDepth(aUv + vec2(0.0, uTexel.y));\n" +
            "  float grad = max(abs(dR - dL), abs(dD - dU));\n" +
            "  vStretch = smoothstep(0.06, 0.22, grad);\n" +
            "  float overscan = 1.0 + uStrength * 3.2;\n" +
            "  vec2 ndc = (aUv * 2.0 - 1.0) * vec2(1.0, -1.0);\n" +
            "  float relDepth = d - uFocus;\n" +
            "  vec2 shift = -uCamera * relDepth * uStrength * 4.5;\n" +
            "  vec2 pos = (ndc * overscan + shift) * uCoverScale;\n" +
            "  float z = 0.9 - d * 1.8;\n" +
            "  gl_Position = vec4(pos, z, 1.0);\n" +
            "}\n";

    private static final String FRAG_SRC =
            "#version 300 es\n" +
            "precision highp float;\n" +
            "in vec2 vUv;\n" +
            "in float vStretch;\n" +
            "uniform sampler2D uColor;\n" +
            "uniform sampler2D uDepthRg8;\n" +
            "uniform vec2 uTexel;\n" +
            "out vec4 outColor;\n" +
            "float sampleDepth(vec2 uv) {\n" +
            "  vec2 rg = texture(uDepthRg8, clamp(uv, 0.0, 1.0)).rg;\n" +
            "  return rg.r + rg.g / 255.0;\n" +
            "}\n" +
            "void main() {\n" +
            "  vec3 c = texture(uColor, vUv).rgb;\n" +
            "  if (vStretch > 0.02) {\n" +
            "    vec3 bgSum = vec3(0.0);\n" +
            "    float wSum = 0.0;\n" +
            "    float d0 = sampleDepth(vUv);\n" +
            "    for (int j = -1; j <= 1; j++) {\n" +
            "      for (int i = -1; i <= 1; i++) {\n" +
            "        vec2 o = vUv + vec2(float(i), float(j)) * uTexel * 3.0;\n" +
            "        float dn = sampleDepth(o);\n" +
            "        float w = exp(-max(0.0, dn - d0) * 14.0);\n" +
            "        bgSum += texture(uColor, o).rgb * w;\n" +
            "        wSum += w;\n" +
            "      }\n" +
            "    }\n" +
            "    c = mix(c, bgSum / max(wSum, 1e-4), vStretch * 0.65);\n" +
            "  }\n" +
            "  outColor = vec4(c, 1.0);\n" +
            "}\n";

    private int program = 0;
    private int vao = 0, vbo = 0, ibo = 0;
    private int indexCount = 0;
    private int texColor = 0, texDepth = 0;
    private int imgW = 1920, imgH = 1080;
    private int surfaceW = 1920, surfaceH = 1080;

    private int uColorLoc, uDepthLoc, uCameraLoc, uStrengthLoc, uFocusLoc, uTexelLoc, uCoverLoc;

    public void init() {
        program = linkProgram(VERT_SRC, FRAG_SRC);
        uColorLoc = GLES30.glGetUniformLocation(program, "uColor");
        uDepthLoc = GLES30.glGetUniformLocation(program, "uDepthRg8");
        uCameraLoc = GLES30.glGetUniformLocation(program, "uCamera");
        uStrengthLoc = GLES30.glGetUniformLocation(program, "uStrength");
        uFocusLoc = GLES30.glGetUniformLocation(program, "uFocus");
        uTexelLoc = GLES30.glGetUniformLocation(program, "uTexel");
        uCoverLoc = GLES30.glGetUniformLocation(program, "uCoverScale");

        buildGridMesh();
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
        Log.i(TAG, "Loaded pack " + colorFile.getName() + " (" + imgW + "x" + imgH + ") depth=" + (hasDepth ? "16bit-RG8" : "FALLBACK-FLAT"));
        return true;
    }

    public void draw(float camX, float camY, float strength, float focus) {
        GLES30.glClearColor(0f, 0f, 0f, 1f);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT | GLES30.GL_DEPTH_BUFFER_BIT);
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        GLES30.glDepthFunc(GLES30.GL_LESS);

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
        GLES30.glUniform2f(uTexelLoc, 1.0f / imgW, 1.0f / imgH);
        GLES30.glUniform2f(uCoverLoc, coverX, coverY);

        GLES30.glBindVertexArray(vao);
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_INT, 0);
        GLES30.glBindVertexArray(0);
    }

    public void release() {
        if (texColor != 0) { GLES30.glDeleteTextures(1, new int[]{texColor}, 0); texColor = 0; }
        if (texDepth != 0) { GLES30.glDeleteTextures(1, new int[]{texDepth}, 0); texDepth = 0; }
        if (vbo != 0) { GLES30.glDeleteBuffers(1, new int[]{vbo}, 0); vbo = 0; }
        if (ibo != 0) { GLES30.glDeleteBuffers(1, new int[]{ibo}, 0); ibo = 0; }
        if (vao != 0) { GLES30.glDeleteVertexArrays(1, new int[]{vao}, 0); vao = 0; }
        if (program != 0) { GLES30.glDeleteProgram(program); program = 0; }
    }

    private void buildGridMesh() {
        int vCount = (GRID_X + 1) * (GRID_Y + 1);
        float[] verts = new float[vCount * 2];
        int vi = 0;
        for (int y = 0; y <= GRID_Y; y++) {
            float fy = (float) y / GRID_Y;
            for (int x = 0; x <= GRID_X; x++) {
                verts[vi++] = (float) x / GRID_X;
                verts[vi++] = fy;
            }
        }
        indexCount = GRID_X * GRID_Y * 6;
        int[] indices = new int[indexCount];
        int ii = 0;
        for (int y = 0; y < GRID_Y; y++) {
            for (int x = 0; x < GRID_X; x++) {
                int a = y * (GRID_X + 1) + x;
                int b = a + 1;
                int c = a + (GRID_X + 1);
                int d = c + 1;
                indices[ii++] = a; indices[ii++] = c; indices[ii++] = b;
                indices[ii++] = b; indices[ii++] = c; indices[ii++] = d;
            }
        }

        int[] tmp = new int[1];
        GLES30.glGenVertexArrays(1, tmp, 0);
        vao = tmp[0];
        GLES30.glBindVertexArray(vao);

        GLES30.glGenBuffers(1, tmp, 0);
        vbo = tmp[0];
        FloatBuffer fb = ByteBuffer.allocateDirect(verts.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(verts).position(0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.length * 4, fb, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);

        GLES30.glGenBuffers(1, tmp, 0);
        ibo = tmp[0];
        IntBuffer ib = ByteBuffer.allocateDirect(indices.length * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        ib.put(indices).position(0);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibo);
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, indices.length * 4, ib, GLES30.GL_STATIC_DRAW);

        GLES30.glBindVertexArray(0);
    }

    private void uploadFallbackTextures() {
        Bitmap c = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                int r = 10 + (y / 4);
                int g = 8 + (x / 6);
                int b = 22 + (y / 2);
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
