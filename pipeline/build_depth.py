#!/usr/bin/env python3
"""Depth-map pipeline for multi-platform 4D depth-parallax wallpapers.

Uses ComfyUI's native Depth Anything 3 nodes (LoadDA3Model -> DA3Inference ->
DA3Render -> SaveImageAdvanced 16-bit PNG) to output BOTH:
  - unclipped 16-bit depth (min_max, apply_sky_clip=False)
  - 16-bit sky probability mask (sky_mask)
in a single inference pass, then applies:
  - Connected-component sky filtering: keeps ONLY sky components connected to
    the top border of the frame (>= 2% area), eliminating false sky dropouts in
    midground smoke, fire, and mist while keeping razor-sharp sky silhouettes.
  - Non-sky robust percentile normalization (near = white = 1.0, far = 0.0).
  - Subtle foreground silhouette dilation + He et al. RGB-guided refinement.
  - Optional overlapping tiled affine fusion for ultra-wide spans (W/H > 2.1).
  - Exports canonical contract files:
      <out>/<name>.png
      <out>/depth/<name>.depth.png       (16-bit single-channel greyscale PNG)
      <out>/depth/<name>.depth_rg8.png   (RG8-packed 16-bit PNG for Android/WebGL)
      <out>/<name>.parallax.json
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import sys
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

import numpy as np
from PIL import Image, ImageOps
try:
    import pillow_heif
    pillow_heif.register_heif_opener()
    if hasattr(pillow_heif, "register_avif_opener"):
        pillow_heif.register_avif_opener()
    HAS_PILLOW_HEIF = True
except Exception:
    HAS_PILLOW_HEIF = False
from scipy.ndimage import (
    binary_closing,
    gaussian_filter,
    grey_dilation,
    label,
    median_filter,
    uniform_filter,
)
import subprocess
import tempfile

RAW_EXTS = {".rw2", ".dng", ".cr2", ".cr3", ".nef", ".arw", ".orf", ".raf"}
HEIF_EXTS = {".heic", ".heif", ".hif", ".avif"}

DEFAULT_MODEL = "depth_anything_3_mono_large.safetensors"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _load_png_float01(path: Path) -> np.ndarray:
    arr = np.asarray(Image.open(path))
    if arr.ndim == 3:
        arr = arr[..., 0]
    if arr.dtype == np.uint16:
        return arr.astype(np.float32) / 65535.0
    if arr.dtype == np.int32:
        return np.clip(arr.astype(np.float32), 0.0, 65535.0) / 65535.0
    return arr.astype(np.float32) / 255.0


def run_comfy_da3_depth_and_sky(
    pil_img: Image.Image,
    comfy_host: str,
    comfy_root: Path,
    resolution: int = 1512,
    model_name: str = DEFAULT_MODEL,
    tag: str = "pass",
) -> tuple[np.ndarray, np.ndarray | None]:
    """Run DA3 once via ComfyUI API -> (raw_near_depth [0,1], sky_prob [0,1] or None)."""
    comfy_input = comfy_root / "input"
    comfy_output = comfy_root / "output"
    job_id = uuid.uuid4().hex[:10]
    in_name = f"lilith-depth-tmp-{tag}-{job_id}.png"
    in_path = comfy_input / in_name
    depth_prefix = f"lilith-depth/tmp-d-{tag}-{job_id}"
    sky_prefix = f"lilith-depth/tmp-s-{tag}-{job_id}"
    pil_img.convert("RGB").save(in_path, "PNG")

    has_sky = "mono" in model_name.lower() or "metric" in model_name.lower()

    prompt = {
        "1": {"class_type": "LoadImage", "inputs": {"image": in_name}},
        "2": {
            "class_type": "LoadDA3Model",
            "inputs": {"model_name": model_name, "weight_dtype": "fp16"},
        },
        "3": {
            "class_type": "DA3Inference",
            "inputs": {
                "da3_model": ["2", 0],
                "image": ["1", 0],
                "resolution": int(resolution),
                "resize_method": "upper_bound_resize",
                "mode": "mono",
            },
        },
        "4": {
            "class_type": "DA3Render",
            "inputs": {
                "da3_geometry": ["3", 0],
                "output": "depth",
                "output.normalization": "min_max",
                "output.apply_sky_clip": False,
            },
        },
        "5": {
            "class_type": "SaveImageAdvanced",
            "inputs": {
                "images": ["4", 0],
                "filename_prefix": depth_prefix,
                "format": "png",
                "format.bit_depth": "16-bit",
                "format.input_color_space": "sRGB",
            },
        },
    }
    if has_sky:
        prompt["6"] = {
            "class_type": "DA3Render",
            "inputs": {
                "da3_geometry": ["3", 0],
                "output": "sky_mask",
                "output.colored": False,
            },
        }
        prompt["7"] = {
            "class_type": "SaveImageAdvanced",
            "inputs": {
                "images": ["6", 0],
                "filename_prefix": sky_prefix,
                "format": "png",
                "format.bit_depth": "16-bit",
                "format.input_color_space": "sRGB",
            },
        }

    depth_path = None
    sky_path = None
    try:
        req = urllib.request.Request(
            f"{comfy_host.rstrip('/')}/prompt",
            data=json.dumps({"prompt": prompt}).encode(),
            headers={"Content-Type": "application/json"},
        )
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                pid = json.load(resp)["prompt_id"]
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", "replace")
            raise RuntimeError(f"ComfyUI /prompt HTTP {e.code}: {body[:1000]}") from e

        t0 = time.time()
        while time.time() - t0 < 300:
            with urllib.request.urlopen(f"{comfy_host.rstrip('/')}/history/{pid}", timeout=30) as resp:
                hist = json.load(resp)
            if pid in hist:
                entry = hist[pid]
                st = entry.get("status", {})
                if st.get("status_str") != "success":
                    raise RuntimeError(f"ComfyUI execution failed: {json.dumps(st)[:1200]}")
                outputs = entry.get("outputs", {})
                d_imgs = outputs.get("5", {}).get("images", [])
                if not d_imgs:
                    raise RuntimeError("ComfyUI returned no depth output image")
                depth_path = comfy_output / d_imgs[0].get("subfolder", "") / d_imgs[0]["filename"]
                if has_sky:
                    s_imgs = outputs.get("7", {}).get("images", [])
                    if s_imgs:
                        sky_path = comfy_output / s_imgs[0].get("subfolder", "") / s_imgs[0]["filename"]
                break
            time.sleep(0.4)
        else:
            raise TimeoutError("ComfyUI DA3 inference timed out after 300s")

        depth = _load_png_float01(depth_path)
        sky = _load_png_float01(sky_path) if sky_path is not None else None
        return depth, sky
    finally:
        for p in (in_path, depth_path, sky_path):
            if p is not None and p.exists():
                p.unlink()


def extract_clean_top_sky(sky_prob: np.ndarray, threshold: float = 0.35, min_area_frac: float = 0.02) -> np.ndarray:
    """Keep ONLY sky components connected to the top border (eliminates smoke/fire midground holes)."""
    H, W = sky_prob.shape
    raw_bin = sky_prob >= threshold
    labeled, ncomp = label(raw_bin)
    if ncomp == 0:
        return np.zeros((H, W), dtype=np.float32)

    top_labels = set(np.unique(labeled[: max(2, H // 60), :]).tolist()) - {0}
    min_pixels = int(H * W * min_area_frac)
    keep = np.zeros((H, W), dtype=bool)
    for cid in top_labels:
        comp = labeled == cid
        if int(comp.sum()) >= min_pixels:
            keep |= comp

    if not keep.any():
        return np.zeros((H, W), dtype=np.float32)

    keep = binary_closing(keep, iterations=1)
    soft_region = gaussian_filter(keep.astype(np.float32), sigma=1.5)
    clean_sky = np.clip(soft_region * np.clip((sky_prob - 0.15) / 0.45, 0.0, 1.0), 0.0, 1.0)
    clean_sky = np.where(keep & (sky_prob >= 0.60), 1.0, clean_sky)
    return clean_sky.astype(np.float32)


def guided_filter_gray(guide: np.ndarray, src: np.ndarray, radius: int = 6, eps: float = 1e-4) -> np.ndarray:
    """Fast O(N) edge-preserving guided filter (He et al.) using SciPy uniform_filter."""
    k = 2 * radius + 1
    mean_I = uniform_filter(guide, size=k, mode="reflect")
    mean_p = uniform_filter(src, size=k, mode="reflect")
    mean_Ip = uniform_filter(guide * src, size=k, mode="reflect")
    cov_Ip = mean_Ip - mean_I * mean_p

    mean_II = uniform_filter(guide * guide, size=k, mode="reflect")
    var_I = mean_II - mean_I * mean_I

    a = cov_Ip / (var_I + eps)
    b = mean_p - a * mean_I

    mean_a = uniform_filter(a, size=k, mode="reflect")
    mean_b = uniform_filter(b, size=k, mode="reflect")
    return np.clip(mean_a * guide + mean_b, 0.0, 1.0)


def fuse_tiled_span(
    pil_img: Image.Image,
    base_depth: np.ndarray,
    base_sky: np.ndarray | None,
    comfy_host: str,
    comfy_root: Path,
    resolution: int,
    model_name: str,
) -> tuple[np.ndarray, np.ndarray | None]:
    """For ultra-wide spans (W/H > 2.1), run overlapping tiles and affine-align to global base_depth."""
    W, H = pil_img.size
    tile_w = int(round(H * 1.6))
    n_tiles = max(2, int(np.ceil((W - tile_w * 0.25) / (tile_w * 0.75))))
    xs = np.linspace(0, max(0, W - tile_w), n_tiles).round().astype(int)

    acc_d = np.zeros_like(base_depth, dtype=np.float64)
    acc_s = np.zeros_like(base_depth, dtype=np.float64) if base_sky is not None else None
    wacc = np.zeros_like(base_depth, dtype=np.float64)

    for idx, x0 in enumerate(xs):
        x1 = min(W, x0 + tile_w)
        crop = pil_img.crop((x0, 0, x1, H))
        td, ts = run_comfy_da3_depth_and_sky(
            crop, comfy_host, comfy_root, resolution=resolution, model_name=model_name, tag=f"tile{idx}"
        )
        ref = base_depth[:, x0:x1]

        A = np.stack([td.ravel(), np.ones(td.size, dtype=np.float32)], axis=1)
        coef, _, _, _ = np.linalg.lstsq(A, ref.ravel(), rcond=None)
        aligned = np.clip(coef[0] * td + coef[1], 0.0, 1.0)

        tw = x1 - x0
        u = np.linspace(0.0, 1.0, tw, dtype=np.float64)
        wx = np.sin(np.pi * np.clip(u, 0.02, 0.98)) ** 2
        if idx == 0:
            wx[: tw // 3] = 1.0
        if idx == len(xs) - 1:
            wx[-(tw // 3) :] = 1.0
        acc_d[:, x0:x1] += aligned * wx[None, :]
        if acc_s is not None and ts is not None:
            acc_s[:, x0:x1] += ts * wx[None, :]
        wacc[:, x0:x1] += wx[None, :]

    fused_d = (acc_d / np.maximum(wacc, 1e-6)).astype(np.float32)
    fused_d = np.clip(0.70 * fused_d + 0.30 * base_depth, 0.0, 1.0)
    fused_s = None
    if acc_s is not None and base_sky is not None:
        fused_s = np.clip(0.65 * (acc_s / np.maximum(wacc, 1e-6)).astype(np.float32) + 0.35 * base_sky, 0.0, 1.0)
    return fused_d, fused_s


def load_camera_image(src: Path, max_dim: int = 3840) -> Image.Image:
    """Load JPG/PNG/WebP/HEIC/HEIF/AVIF or camera RAW (via darktable-cli), apply EXIF orientation, and cap size."""
    tmp_out = None
    try:
        ext = src.suffix.lower()
        if ext in RAW_EXTS:
            dt = shutil.which("darktable-cli")
            if not dt:
                raise RuntimeError(f"RAW file {src.name} requires darktable-cli in PATH")
            fd, tmp_name = tempfile.mkstemp(suffix=".png", prefix="lilith-raw-")
            os.close(fd)
            os.unlink(tmp_name)
            tmp_out = Path(tmp_name)
            subprocess.run([dt, str(src), str(tmp_out)], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
            im = Image.open(tmp_out)
        elif ext in HEIF_EXTS and not HAS_PILLOW_HEIF:
            conv = shutil.which("heif-convert") or shutil.which("magick")
            if not conv:
                raise RuntimeError(f"HEIC/HEIF file {src.name} requires pillow-heif, heif-convert, or ImageMagick")
            fd, tmp_name = tempfile.mkstemp(suffix=".png", prefix="lilith-heic-")
            os.close(fd)
            tmp_out = Path(tmp_name)
            cmd = [conv, str(src), str(tmp_out)] if conv.endswith("heif-convert") else [conv, str(src), "-auto-orient", str(tmp_out)]
            subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
            im = Image.open(tmp_out)
        else:
            im = Image.open(src)
        im = ImageOps.exif_transpose(im).convert("RGB")
        if max_dim > 0 and max(im.width, im.height) > max_dim:
            im.thumbnail((max_dim, max_dim), Image.Resampling.LANCZOS)
        return im
    finally:
        if tmp_out is not None and tmp_out.exists():
            tmp_out.unlink()


def refine_depth(
    rgb_img: Image.Image,
    raw_depth: np.ndarray,
    sky_prob: np.ndarray | None,
    dilate_px: int = 2,
    guide_radius: int = 6,
    use_sky_mask: bool = True,
) -> np.ndarray:
    """Hole-free, sharp-silhouette depth refinement -> float32 [0, 1] (near=1.0 white, far=0.0 black)."""
    d = raw_depth.astype(np.float32)
    d = median_filter(d, size=3)

    clean_sky = extract_clean_top_sky(sky_prob) if (use_sky_mask and sky_prob is not None) else np.zeros_like(d)
    non_sky = clean_sky < 0.25

    valid = d[non_sky] if non_sky.sum() > 1000 else d.ravel()
    lo = float(np.percentile(valid, 1.0))
    hi = float(np.percentile(valid, 99.5))
    d = np.clip((d - lo) / max(hi - lo, 1e-5), 0.0, 1.0)

    if clean_sky.max() > 0.0:
        d = d * (1.0 - clean_sky)

    if dilate_px > 0:
        dil = grey_dilation(d, size=2 * dilate_px + 1)
        jump = np.clip((dil - d) * 3.5, 0.0, 1.0)
        d = d + 0.30 * jump * (dil - d)

    rgb = np.asarray(rgb_img.convert("RGB"), dtype=np.float32) / 255.0
    luma = 0.299 * rgb[..., 0] + 0.587 * rgb[..., 1] + 0.114 * rgb[..., 2]
    d = guided_filter_gray(luma, d, radius=guide_radius, eps=1.5e-4)

    if clean_sky.max() > 0.0:
        d = d * (1.0 - 0.95 * np.clip((clean_sky - 0.5) * 2.0, 0.0, 1.0))

    hi2 = float(np.percentile(d, 99.8))
    if hi2 > 1e-5:
        d = np.clip(d / hi2, 0.0, 1.0)
    return d.astype(np.float32)


def save_outputs(
    src_path: Path,
    pil_img: Image.Image,
    depth01: np.ndarray,
    out_dir: Path,
    name: str,
    model_name: str,
    resolution: int,
    tiled: bool,
    strength: float = 0.032,
    focus: float = 0.55,
) -> dict:
    out_dir.mkdir(parents=True, exist_ok=True)
    depth_dir = out_dir / "depth"
    depth_dir.mkdir(parents=True, exist_ok=True)

    color_out = out_dir / f"{name}.png"
    pil_img.convert("RGB").save(color_out, "PNG")

    d16 = np.round(np.clip(depth01, 0.0, 1.0) * 65535.0).astype(np.uint16)
    depth16_out = depth_dir / f"{name}.depth.png"
    Image.fromarray(d16).save(depth16_out, "PNG")

    hi_b = (d16 >> 8).astype(np.uint8)
    lo_b = (d16 & 0xFF).astype(np.uint8)
    rg8 = np.stack([hi_b, lo_b, hi_b], axis=-1)
    rg8_out = depth_dir / f"{name}.depth_rg8.png"
    Image.fromarray(rg8, mode="RGB").save(rg8_out, "PNG")

    meta = {
        "name": name,
        "color": f"{name}.png",
        "depth": f"depth/{name}.depth.png",
        "depth_rg8": f"depth/{name}.depth_rg8.png",
        "width": int(pil_img.width),
        "height": int(pil_img.height),
        "strength": strength,
        "near": 1.0,
        "far": 0.0,
        "focus": focus,
        "invert": False,
        "model": model_name,
        "resolution": resolution,
        "tiled": tiled,
        "color_sha256": sha256_file(color_out),
        "depth_sha256": sha256_file(depth16_out),
        "depth_rg8_sha256": sha256_file(rg8_out),
    }
    meta_out = out_dir / f"{name}.parallax.json"
    meta_out.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    return meta


def main():
    ap = argparse.ArgumentParser(description="Build clean, hole-free 16-bit depth maps for 4D parallax wallpapers.")
    ap.add_argument("image", type=Path, help="Input wallpaper image path")
    ap.add_argument("--comfy-host", type=str, default=os.environ.get("COMFY_HOST", "http://127.0.0.1:8188"))
    ap.add_argument("--comfy-root", type=Path, default=Path(os.environ.get("COMFY_ROOT", "./ComfyUI")))
    ap.add_argument("--out-dir", type=Path, default=Path("./out"))
    ap.add_argument("--name", type=str, default=None, help="Output stem name (defaults to input stem)")
    ap.add_argument("--resolution", type=int, default=1512, help="DA3 processing resolution (multiple of 14)")
    ap.add_argument("--model", type=str, default=DEFAULT_MODEL)
    ap.add_argument("--strength", type=float, default=0.032)
    ap.add_argument("--focus", type=float, default=0.55)
    ap.add_argument("--dilate", type=int, default=2)
    ap.add_argument("--guide-radius", type=int, default=6)
    ap.add_argument("--scene", choices=["auto", "indoor"], default="auto",
                    help="auto = top-border sky mask for outdoor/fantasy; indoor = continuous depth (portraits/macro/indoors)")
    ap.add_argument("--max-dim", type=int, default=3840, help="Resize longest side to <= max-dim (0 = keep original)")
    args = ap.parse_args()

    src = args.image.resolve()
    if not src.is_file():
        sys.exit(f"Input not found: {src}")
    name = args.name or src.stem
    pil_img = load_camera_image(src, max_dim=args.max_dim)
    t0 = time.time()
    print(f"[{name}] {pil_img.width}x{pil_img.height} (scene={args.scene}) -> DA3 ({args.model} @ {args.resolution}px)...")

    raw_depth, sky_prob = run_comfy_da3_depth_and_sky(
        pil_img, args.comfy_host, args.comfy_root.resolve(), resolution=args.resolution, model_name=args.model, tag=name[:12]
    )
    tiled = False
    if pil_img.width / float(pil_img.height) > 2.1:
        print(f"[{name}] Wide span -> overlapping tiled fusion...")
        raw_depth, sky_prob = fuse_tiled_span(
            pil_img, raw_depth, sky_prob, args.comfy_host, args.comfy_root.resolve(), resolution=args.resolution, model_name=args.model
        )
        tiled = True

    refined = refine_depth(
        pil_img, raw_depth, sky_prob,
        dilate_px=args.dilate, guide_radius=args.guide_radius, use_sky_mask=(args.scene != "indoor"),
    )
    meta = save_outputs(
        src, pil_img, refined, args.out_dir, name, args.model, args.resolution, tiled,
        strength=args.strength, focus=args.focus,
    )
    print(f"[{name}] Done in {time.time() - t0:.1f}s -> {args.out_dir / (name + '.parallax.json')}")
    print(f"  16-bit depth: {args.out_dir / meta['depth']} (sha256 {meta['depth_sha256'][:12]})")
    print(f"  RG8 depth:    {args.out_dir / meta['depth_rg8']} (sha256 {meta['depth_rg8_sha256'][:12]})")


if __name__ == "__main__":
    main()
