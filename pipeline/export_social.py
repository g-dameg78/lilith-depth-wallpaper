#!/usr/bin/env python3
"""Export 4D depth packs for Facebook 3D Photos, Instagram/Reels 60fps MP4 loops,
and GitHub free starter-pack releases.

Uses PyTorch (CUDA if available, CPU fallback) for fast 16-tap Parallax Occlusion
rendering + ffmpeg (H.264 yuv420p +faststart) for seamless looping MP4s.
"""
from __future__ import annotations

import argparse
import json
import math
import subprocess
import sys
import time
from pathlib import Path

import numpy as np
from PIL import Image
import torch
import torch.nn.functional as F


def load_pack_tensors(pack_json: Path, device: torch.device) -> tuple[torch.Tensor, torch.Tensor, dict, Image.Image, np.ndarray]:
    meta = json.loads(pack_json.read_text(encoding="utf-8"))
    base = pack_json.parent
    color_path = base / meta["color"]
    depth_path = base / meta["depth"]
    if not depth_path.is_file():
        depth_path = base / meta["depth_rg8"]

    color_pil = Image.open(color_path).convert("RGB")
    color_np = np.asarray(color_pil, dtype=np.float32) / 255.0

    d_arr = np.asarray(Image.open(depth_path))
    if d_arr.ndim == 3:
        # RG8-packed 16-bit
        d01 = (d_arr[..., 0].astype(np.float32) + d_arr[..., 1].astype(np.float32) / 255.0) / 255.0
    elif d_arr.dtype == np.uint16:
        d01 = d_arr.astype(np.float32) / 65535.0
    else:
        d01 = d_arr.astype(np.float32) / 255.0

    if d01.shape != color_np.shape[:2]:
        d_pil = Image.fromarray(np.round(np.clip(d01, 0, 1) * 65535).astype(np.uint16)).resize(
            (color_pil.width, color_pil.height), Image.Resampling.BILINEAR
        )
        d01 = np.asarray(d_pil, dtype=np.float32) / 65535.0

    c_t = torch.from_numpy(color_np).permute(2, 0, 1).unsqueeze(0).to(device)  # (1,3,H,W)
    d_t = torch.from_numpy(d01).unsqueeze(0).unsqueeze(0).to(device)          # (1,1,H,W)
    return c_t, d_t, meta, color_pil, d01


def export_facebook_3d(color_pil: Image.Image, depth01: np.ndarray, fb_dir: Path, out_name: str, max_dim: int = 2048) -> tuple[Path, Path]:
    """Export Facebook native 3D Photo pair: <Name>.jpg + <Name>_depth.png (8-bit, near=white, matching size)."""
    fb_dir.mkdir(parents=True, exist_ok=True)
    w, h = color_pil.size
    if max(w, h) > max_dim:
        s = max_dim / float(max(w, h))
        nw, nh = max(2, int(round(w * s))), max(2, int(round(h * s)))
        c_out = color_pil.resize((nw, nh), Image.Resampling.LANCZOS)
        d_pil = Image.fromarray(np.round(np.clip(depth01, 0, 1) * 255).astype(np.uint8), mode="L").resize(
            (nw, nh), Image.Resampling.BILINEAR
        )
    else:
        c_out = color_pil
        d_pil = Image.fromarray(np.round(np.clip(depth01, 0, 1) * 255).astype(np.uint8), mode="L")

    jpg_path = fb_dir / f"{out_name}.jpg"
    depth_path = fb_dir / f"{out_name}_depth.png"
    c_out.save(jpg_path, "JPEG", quality=95, subsampling=0)
    d_pil.save(depth_path, "PNG")
    return jpg_path, depth_path


@torch.no_grad()
def render_loop_mp4(
    c_t: torch.Tensor,
    d_t: torch.Tensor,
    out_mp4: Path,
    out_w: int,
    out_h: int,
    strength: float = 0.042,
    focus: float = 0.52,
    fps: int = 60,
    loop_sec: float = 4.5,
    loops: int = 2,
    steps: int = 16,
) -> Path:
    """Render seamless looping 60fps 4D parallax MP4 via GPU 16-tap Parallax Occlusion."""
    out_mp4.parent.mkdir(parents=True, exist_ok=True)
    device = c_t.device
    _, _, img_h, img_w = c_t.shape

    # Aspect-preserving cover crop + overscan so edges never expose borders
    win_asp = out_w / float(out_h)
    img_asp = img_w / float(img_h)
    overscan = 1.0 + strength * 3.0
    if img_asp > win_asp:
        scale_x = (win_asp / img_asp) / overscan
        scale_y = 1.0 / overscan
    else:
        scale_x = 1.0 / overscan
        scale_y = (img_asp / win_asp) / overscan

    xs = torch.linspace(-1.0, 1.0, out_w, device=device) * scale_x
    ys = torch.linspace(-1.0, 1.0, out_h, device=device) * scale_y
    gy, gx = torch.meshgrid(ys, xs, indexing="ij")
    base_grid = torch.stack([gx, gy], dim=-1).unsqueeze(0)  # (1, out_h, out_w, 2) in [-1, 1]

    # Normalize ray in [-1, 1] NDC coordinates (factor 2.0 converts UV shift to [-1,1] grid_sample coords)
    ray_scale_x = strength * 2.4 * scale_x
    ray_scale_y = strength * 2.4 * scale_y

    n_loop_frames = int(round(fps * loop_sec))
    total_frames = n_loop_frames * loops

    cmd = [
        "ffmpeg", "-y", "-loglevel", "error",
        "-f", "rawvideo", "-vcodec", "rawvideo",
        "-s", f"{out_w}x{out_h}", "-pix_fmt", "rgb24", "-r", str(fps),
        "-i", "-",
        "-c:v", "libx264", "-preset", "medium", "-crf", "16",
        "-pix_fmt", "yuv420p", "-movflags", "+faststart",
        str(out_mp4),
    ]
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE)
    assert proc.stdin is not None

    layer_ds = [1.0 - (i / float(steps - 1)) for i in range(steps)]

    try:
        # Render one seamless loop of frames, then repeat bytes cleanly for second loop (2x faster!)
        loop_bytes: list[bytes] = []
        for f_idx in range(n_loop_frames):
            ang = (2.0 * math.pi * f_idx) / float(n_loop_frames)
            # Smooth hypnotic 4D orbit (seamless periodic!)
            cam_x = math.sin(ang) * 0.92 + math.sin(2.0 * ang) * 0.08
            cam_y = math.cos(ang) * 0.52

            rx = cam_x * ray_scale_x
            ry = cam_y * ray_scale_y

            # 16-tap front-to-back parallax occlusion search
            best_d = torch.zeros((1, 1, out_h, out_w), device=device, dtype=torch.float32)
            hit = torch.zeros((1, 1, out_h, out_w), device=device, dtype=torch.bool)
            for ld in layer_ds:
                shift = ld - focus
                test_grid = torch.empty_like(base_grid)
                test_grid[..., 0] = (base_grid[..., 0] + rx * shift).clamp(-0.999, 0.999)
                test_grid[..., 1] = (base_grid[..., 1] + ry * shift).clamp(-0.999, 0.999)
                sd = F.grid_sample(d_t, test_grid, mode="bilinear", padding_mode="border", align_corners=False)
                newly_hit = (~hit) & (sd >= ld)
                best_d = torch.where(newly_hit, sd, best_d)
                hit = hit | newly_hit

            # Fallback for far background pixels never crossing layer threshold
            if not hit.all():
                bg_d = F.grid_sample(d_t, base_grid, mode="bilinear", padding_mode="border", align_corners=False)
                best_d = torch.where(hit, best_d, bg_d)

            # Sample final colour at resolved parallax-occluded UV
            rel = (best_d - focus).squeeze(1)  # (1, out_h, out_w)
            final_grid = torch.empty_like(base_grid)
            final_grid[..., 0] = (base_grid[..., 0] + rx * rel).clamp(-0.999, 0.999)
            final_grid[..., 1] = (base_grid[..., 1] + ry * rel).clamp(-0.999, 0.999)
            rgb = F.grid_sample(c_t, final_grid, mode="bilinear", padding_mode="border", align_corners=False)

            frame_u8 = (rgb[0].permute(1, 2, 0).clamp(0.0, 1.0) * 255.0).to(torch.uint8).cpu().numpy()
            b = frame_u8.tobytes()
            loop_bytes.append(b)
            proc.stdin.write(b)

        for _ in range(loops - 1):
            for b in loop_bytes:
                proc.stdin.write(b)

        proc.stdin.close()
        rc = proc.wait()
        if rc != 0:
            raise RuntimeError(f"ffmpeg exited with code {rc}")
    finally:
        if proc.poll() is None:
            proc.kill()

    return out_mp4


def main():
    ap = argparse.ArgumentParser(description="Export 4D depth packs for Facebook 3D Photos & Instagram/Reels 60fps loops.")
    ap.add_argument("packs", nargs="+", type=Path, help="Input .parallax.json file(s)")
    ap.add_argument("--out-dir", type=Path, required=True, help="Output root directory")
    ap.add_argument("--strength", type=float, default=0.044)
    ap.add_argument("--focus", type=float, default=0.52)
    ap.add_argument("--fps", type=int, default=60)
    ap.add_argument("--loop-sec", type=float, default=4.5)
    ap.add_argument("--loops", type=int, default=2)
    args = ap.parse_args()

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print(f"Exporting {len(args.packs)} pack(s) on {device}...")
    fb_dir = args.out_dir / "facebook-3d-photos"
    ig_feed_dir = args.out_dir / "instagram-feed-4x5"
    ig_reels_dir = args.out_dir / "instagram-reels-9x16"
    wide_dir = args.out_dir / "widescreen-16x9"

    for pjson in args.packs:
        t0 = time.time()
        c_t, d_t, meta, color_pil, d01 = load_pack_tensors(pjson, device)
        name = meta.get("name", pjson.stem.replace(".parallax", ""))
        strength = args.strength
        focus = float(meta.get("focus", args.focus))

        jpg, dpng = export_facebook_3d(color_pil, d01, fb_dir, name)
        print(f"[{name}] FB 3D pair -> {jpg.name} + {dpng.name}")

        if color_pil.height >= color_pil.width:
            mp4_feed = render_loop_mp4(
                c_t, d_t, ig_feed_dir / f"{name}_4d_ig_feed_4x5.mp4",
                1080, 1350, strength=strength, focus=focus, fps=args.fps, loop_sec=args.loop_sec, loops=args.loops,
            )
            mp4_reel = render_loop_mp4(
                c_t, d_t, ig_reels_dir / f"{name}_4d_reel_9x16.mp4",
                1080, 1920, strength=strength, focus=focus, fps=args.fps, loop_sec=args.loop_sec, loops=args.loops,
            )
            print(f"[{name}] IG Feed + Reel rendered in {time.time() - t0:.1f}s ({mp4_feed.name}, {mp4_reel.name})")
        else:
            mp4_wide = render_loop_mp4(
                c_t, d_t, wide_dir / f"{name}_4d_1080p60.mp4",
                1920, 1080, strength=strength * 0.85, focus=focus, fps=args.fps, loop_sec=args.loop_sec, loops=args.loops,
            )
            mp4_feed = render_loop_mp4(
                c_t, d_t, ig_feed_dir / f"{name}_4d_ig_feed_4x5.mp4",
                1080, 1350, strength=strength * 0.90, focus=focus, fps=args.fps, loop_sec=args.loop_sec, loops=args.loops,
            )
            print(f"[{name}] 16:9 + IG Feed rendered in {time.time() - t0:.1f}s ({mp4_wide.name}, {mp4_feed.name})")


if __name__ == "__main__":
    main()
