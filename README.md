# Lilith 4D Depth-Parallax Wallpaper Engine

Open-source **16-bit depth-map parallax** and **off-axis 3D photo mesh** wallpaper stack built for **multi-monitor Android desktops (LilithOS / Android 16)**, **mobile devices with gyroscopes**, and **GNOME 46–50 Wayland desktops**.

## Architecture

One shared, self-contained pack format works across every platform:

```text
<pack-dir>/
  <name>.png                  # Colour artwork (<= 3840x2160 per display)
  <name>.parallax.json        # { strength, focus, near, far, invert, ... }
  depth/
    <name>.depth.png          # 16-bit single-channel greyscale PNG (near = white)
    <name>.depth_rg8.png      # RG8-packed 16-bit PNG (R=hi, G=lo) for Android/WebGL
```

### 1. Local 16-bit Depth Pipeline (`pipeline/build_depth.py`)
Generates hole-free, razor-sharp 16-bit depth maps locally via ComfyUI's native **Depth Anything 3** nodes (`LoadDA3Model` → `DA3Inference` → `DA3Render` → `SaveImageAdvanced` 16-bit PNG):
- **Top-border connected-component sky filtering:** keeps only sky components connected to the top edge of the frame (`scipy.ndimage.label`), eliminating the dark "sky dropout" holes that naive sky clipping punches into midground smoke, fire, and mist while preserving crisp hair/silhouette edges against true sky.
- **RGB-guided refinement & silhouette protection:** subtle foreground dilation on high-gradient jumps + He et al. linear-time guided filter.
- **Multi-monitor span fusion:** automatic overlapping tiled inference + least-squares affine alignment for ultra-wide spans (`W / H > 2.1`).

### 2. WebGL2 Angle-of-View Studio (`studio/index.html`)
Zero-dependency interactive preview and tuning studio:
- **Off-Axis 3D Photo Mesh (`Mesh4D`):** `256×144` triangulated grid with real depth-buffer occlusion, window-frustum projection (`camera`, `focus`), and background-weighted edge damping to eliminate silhouette stretch halos.
- **8-Tap Parallax Occlusion Mapping (POM)** and **16-bit Depth Inspector**.
- **Pluggable Angle-of-View drivers:** Pointer + Ambient Drift, Pointer-only, Ambient Drift, and Device Gyroscope.

### 3. Multi-Monitor Android OpenGL ES 3.0 Live Wallpaper (`android/`)
Built cleanly against Android SDK 36 (`org.lilithos.depthwallpaper`, zero third-party dependencies):
- Declares `android:supportsMultipleDisplays="true"` so Android spawns an independent GLES 3.0 `Engine` per connected monitor.
- Supports **per-display artwork** (`/sdcard/Lilith4D/display_0.png`, `display_1.png`, ... with `default.png` fallback).
- Caps decoded textures at `<= 3840x2160` per display to respect SBC/SoC hardware display-plane limits (e.g., RK3588 VOP2 `4096x4320` max plane input).
- **Automatic Angle-of-View driver:** uses hardware rotation-vector / gyroscope on phones, and smoothly falls back to **ambient living-room drift + touch/pointer steering** on desktops and TVs without a gyroscope.
- Pauses GL rendering cleanly when invisible (`onVisibilityChanged(false)`).

### 4. GNOME 46–50 Shell Extension (`gnome-shell/lilith-depth-wallpaper@lilithos.org/`)
Lightweight `Clutter.ShaderEffect` extension that attaches an 8-tap depth-parallax shader to GNOME's desktop background actors whenever a matching `depth/<name>.depth_rg8.png` sidecar sits next to the active wallpaper (coexists cleanly with wallpaper shufflers), driven by pointer angle-of-view + gentle idle drift per monitor.

### 5. Lilith 4D Photo Lab (`app/`) — Real Camera Photos -> 3D Web App (PWA)
Turn real camera photos (JPG, PNG, WebP, or DSLR/mirrorless RAW `.RW2`/`.DNG`/`.ARW`/`.CR3` via `darktable-cli`, with automatic EXIF rotation) into interactive 16-bit 3D images with zero terminal commands:
- **Camera & drag-and-drop upload** from desktop or mobile browser (`Take Photo` / `Choose Photo`)
- **Scene mode toggle:** `Outdoor / Sky` (top-connected sky lock) vs `Indoor / Macro` (continuous depth with no sky mask)
- **Live 60 fps WebGL2 preview:** Off-Axis 3D Mesh, 8-Tap POM, Red/Cyan 3D Anaglyph, and 16-bit Depth Inspector
- **One-click exports:** Facebook 3D Photo `.zip` pair (`<name>.jpg` + `<name>_depth.png`), 60 fps seamless looping MP4s (9:16 IG Reel, 4:5 IG Feed, 16:9 1080p60), and optional 1-click ADB push to connected Android devices

```bash
python3 app/server.py \
  --port 18404 \
  --packs-dir ./out \
  --exports-dir ./exports \
  --comfy-host http://127.0.0.1:8188 \
  --comfy-root /path/to/ComfyUI \
  --enable-adb
```

## Quick Start

### Generate a depth pack (requires local ComfyUI with Depth Anything 3)
```bash
python3 pipeline/build_depth.py /path/to/wallpaper.png \
  --comfy-host http://127.0.0.1:8188 \
  --comfy-root /path/to/ComfyUI \
  --out-dir ./out \
  --name my-wallpaper
```

### Preview in the WebGL2 Studio
```bash
python3 -m http.server 18404
# Open http://127.0.0.1:18404/studio/
```

### Build the Android multi-monitor APK
```bash
cd android
ANDROID_SDK_ROOT=$HOME/Android/Sdk ./build.sh
adb install -r build/lilith-depth-wallpaper.apk
```

Push packs to Android:
```bash
adb shell mkdir -p /sdcard/Lilith4D/depth
adb push out/my-wallpaper.png /sdcard/Lilith4D/display_0.png
adb push out/depth/my-wallpaper.depth_rg8.png /sdcard/Lilith4D/depth/display_0.depth_rg8.png
```

### Export for Social Media (Facebook 3D Photos + Instagram/Reels 60fps MP4 loops)
```bash
python3 pipeline/export_social.py out/*.parallax.json --out-dir ./social-export
```
Generates:
- `facebook-3d-photos/<name>.jpg` + `<name>_depth.png` (drop both into a Facebook desktop post for an interactive 3D Photo)
- `instagram-feed-4x5/` (`1080×1350` 60fps seamless loops)
- `instagram-reels-9x16/` (`1080×1920` 60fps seamless loops)
- `widescreen-16x9/` (`1920×1080` 60fps seamless loops)

## License
Apache License 2.0 — see [LICENSE](LICENSE).
