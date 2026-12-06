#!/usr/bin/env python3
"""Lilith 4D Photo Lab — local GPU server turning real camera photos into
interactive 16-bit 4D depth packs, Facebook 3D Photos, 60fps looping Reels/Feed MP4s,
and live Android/desktop wallpapers.

Zero web-framework dependencies (Python stdlib ThreadingHTTPServer + pipeline modules).
"""
from __future__ import annotations

import argparse
import io
import json
import mimetypes
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import zipfile
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO_ROOT / "pipeline"))

import build_depth  # noqa: E402
import export_social  # noqa: E402
import torch  # noqa: E402

SAFE_NAME_RE = re.compile(r"[^A-Za-z0-9._-]+")
GPU_LOCK = threading.Lock()


def sanitize_stem(raw: str) -> str:
    s = Path(raw).stem
    s = SAFE_NAME_RE.sub("-", s).strip(".-")
    return (s[:64] if s else f"photo-{int(time.time())}")


def unique_stem(packs_dir: Path, base_stem: str) -> str:
    if not (packs_dir / f"{base_stem}.parallax.json").exists():
        return base_stem
    for i in range(2, 1000):
        cand = f"{base_stem}-{i}"
        if not (packs_dir / f"{cand}.parallax.json").exists():
            return cand
    return f"{base_stem}-{int(time.time())}"


def list_packs(packs_dir: Path) -> list[dict]:
    items = []
    if not packs_dir.is_dir():
        return items
    for pj in sorted(packs_dir.glob("*.parallax.json"), key=lambda p: p.stat().st_mtime, reverse=True):
        try:
            meta = json.loads(pj.read_text(encoding="utf-8"))
            meta["mtime"] = int(pj.stat().st_mtime)
            items.append(meta)
        except Exception:
            continue
    return items


def discover_adb_targets() -> list[dict]:
    """Return currently connected ADB devices (model + serial) if adb is present."""
    if not shutil.which("adb"):
        return []
    try:
        out = subprocess.check_output(["adb", "devices", "-l"], text=True, timeout=5)
    except Exception:
        return []
    targets = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serial = parts[0]
            model = ""
            product = ""
            for tok in parts[2:]:
                if tok.startswith("model:"):
                    model = tok.split(":", 1)[1]
                elif tok.startswith("product:"):
                    product = tok.split(":", 1)[1]
            targets.append({"serial": serial, "model": model or product or serial, "product": product})
    return targets


def push_pack_adb(packs_dir: Path, name: str, serial: str, slot: str) -> dict:
    pj = packs_dir / f"{name}.parallax.json"
    if not pj.is_file():
        raise FileNotFoundError(f"Pack not found: {name}")
    meta = json.loads(pj.read_text(encoding="utf-8"))
    color_p = packs_dir / meta["color"]
    depth_p = packs_dir / meta["depth_rg8"]

    if slot in ("display_0", "display_1"):
        # Multi-monitor desktop Android (/sdcard/Lilith4D/)
        dst_dir = "/sdcard/Lilith4D"
        subprocess.run(["adb", "-s", serial, "shell", f"mkdir -p {dst_dir}/depth"], check=True, timeout=15)
        subprocess.run(["adb", "-s", serial, "push", str(color_p), f"{dst_dir}/{slot}.png"], check=True, timeout=60)
        subprocess.run(["adb", "-s", serial, "push", str(depth_p), f"{dst_dir}/depth/{slot}.depth_rg8.png"], check=True, timeout=60)
        subprocess.run(["adb", "-s", serial, "push", str(pj), f"{dst_dir}/{slot}.parallax.json"], check=True, timeout=15)
        return {"ok": True, "serial": serial, "dest": f"{dst_dir}/{slot}.png"}
    else:
        # Mobile Android app-private packs dir (flat sibling .depth_rg8.png for Android 17 compatibility)
        dst_dir = "/sdcard/Android/data/org.lilithos.depthwallpaper/files/packs"
        subprocess.run(["adb", "-s", serial, "shell", f"mkdir -p {dst_dir}"], check=True, timeout=15)
        subprocess.run(["adb", "-s", serial, "push", str(color_p), f"{dst_dir}/{name}.png"], check=True, timeout=60)
        subprocess.run(["adb", "-s", serial, "push", str(depth_p), f"{dst_dir}/{name}.depth_rg8.png"], check=True, timeout=60)
        subprocess.run(["adb", "-s", serial, "push", str(pj), f"{dst_dir}/{name}.parallax.json"], check=True, timeout=15)
        return {"ok": True, "serial": serial, "dest": f"{dst_dir}/{name}.png"}


class PhotoLabHandler(BaseHTTPRequestHandler):
    server_version = "Lilith4DPhotoLab/1.0"

    def log_message(self, fmt, *args):
        sys.stderr.write(f"[PhotoLab] {self.address_string()} - {fmt % args}\n")

    @property
    def cfg(self) -> dict:
        return self.server.app_cfg  # type: ignore[attr-defined]

    def _send_json(self, obj: dict | list, status: int = 200):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _send_file(self, path: Path, download_name: str | None = None, content_type: str | None = None):
        if not path.is_file():
            self.send_error(HTTPStatus.NOT_FOUND, "Not found")
            return
        ctype = content_type or mimetypes.guess_type(str(path))[0] or "application/octet-stream"
        size = path.stat().st_size
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(size))
        if download_name:
            self.send_header("Content-Disposition", f'attachment; filename="{download_name}"')
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        with path.open("rb") as f:
            shutil.copyfileobj(f, self.wfile, length=1 << 16)

    def _safe_child(self, root: Path, rel: str) -> Path | None:
        try:
            p = (root / rel.lstrip("/")).resolve()
            p.relative_to(root.resolve())
            return p
        except Exception:
            return None

    def do_HEAD(self):
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.end_headers()

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = urllib.parse.unquote(parsed.path)
        web_dir: Path = self.cfg["web_dir"]
        packs_dir: Path = self.cfg["packs_dir"]
        exports_dir: Path = self.cfg["exports_dir"]

        if path in ("/", "/index.html", "/viewer", "/viewer/", "/viewer/index.html", "/studio", "/studio/"):
            return self._send_file(web_dir / "index.html", content_type="text/html; charset=utf-8")
        if path == "/manifest.json":
            return self._send_file(web_dir / "manifest.json", content_type="application/manifest+json")
        if path == "/icon.png":
            return self._send_file(REPO_ROOT / "android/res/mipmap-xxxhdpi/ic_launcher.png", content_type="image/png")

        if path == "/api/packs":
            return self._send_json({
                "packs": list_packs(packs_dir),
                "adb_enabled": self.cfg["enable_adb"],
                "adb_targets": discover_adb_targets() if self.cfg["enable_adb"] else [],
                "cuda": torch.cuda.is_available(),
            })

        if path.startswith("/out/"):
            fp = self._safe_child(packs_dir, path[len("/out/"):])
            if fp:
                return self._send_file(fp)
            return self.send_error(HTTPStatus.NOT_FOUND)

        if path.startswith("/exports/"):
            fp = self._safe_child(exports_dir, path[len("/exports/"):])
            if fp:
                return self._send_file(fp, download_name=fp.name)
            return self.send_error(HTTPStatus.NOT_FOUND)

        return self.send_error(HTTPStatus.NOT_FOUND)

    def do_DELETE(self):
        parsed = urllib.parse.urlparse(self.path)
        path = urllib.parse.unquote(parsed.path)
        if not path.startswith("/api/packs/"):
            return self.send_error(HTTPStatus.NOT_FOUND)
        stem = sanitize_stem(path[len("/api/packs/"):])
        packs_dir: Path = self.cfg["packs_dir"]
        removed = 0
        for p in (
            packs_dir / f"{stem}.parallax.json",
            packs_dir / f"{stem}.png",
            packs_dir / "depth" / f"{stem}.depth.png",
            packs_dir / "depth" / f"{stem}.depth_rg8.png",
            packs_dir / "depth" / f"{stem}.depth_preview8.png",
        ):
            if p.is_file():
                p.unlink()
                removed += 1
        return self._send_json({"ok": True, "removed": removed, "name": stem})

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        path = urllib.parse.unquote(parsed.path)
        qs = urllib.parse.parse_qs(parsed.query)
        packs_dir: Path = self.cfg["packs_dir"]
        exports_dir: Path = self.cfg["exports_dir"]

        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length > 150 * 1024 * 1024:
            return self._send_json({"error": "File exceeds 150 MB limit"}, status=413)

        if path == "/api/convert":
            raw_bytes = self.rfile.read(length)
            if not raw_bytes:
                return self._send_json({"error": "Empty upload"}, status=400)
            orig_name = qs.get("filename", ["camera-photo.jpg"])[0]
            scene = qs.get("scene", ["auto"])[0]
            if scene not in ("auto", "indoor"):
                scene = "auto"
            resolution = max(504, min(2016, int(qs.get("resolution", ["1512"])[0])))
            strength = max(0.005, min(0.10, float(qs.get("strength", ["0.042"])[0])))
            focus = max(0.0, min(1.0, float(qs.get("focus", ["0.52"])[0])))
            max_dim = max(720, min(4096, int(qs.get("max_dim", ["3840"])[0])))

            suffix = Path(orig_name).suffix.lower() or ".jpg"
            if len(suffix) > 8 or not suffix.startswith("."):
                suffix = ".jpg"

            tmp_upload = None
            try:
                fd, tmp_name = tempfile.mkstemp(suffix=suffix, prefix="lilith-upload-")
                os.close(fd)
                tmp_upload = Path(tmp_name)
                tmp_upload.write_bytes(raw_bytes)

                stem = unique_stem(packs_dir, sanitize_stem(orig_name))
                t0 = time.time()
                with GPU_LOCK:
                    pil_img = build_depth.load_camera_image(tmp_upload, max_dim=max_dim)
                    raw_d, sky_p = build_depth.run_comfy_da3_depth_and_sky(
                        pil_img,
                        self.cfg["comfy_host"],
                        self.cfg["comfy_root"],
                        resolution=resolution,
                        tag=stem[:12],
                    )
                    tiled = False
                    if pil_img.width / float(pil_img.height) > 2.1:
                        raw_d, sky_p = build_depth.fuse_tiled_span(
                            pil_img, raw_d, sky_p,
                            self.cfg["comfy_host"], self.cfg["comfy_root"],
                            resolution=resolution, model_name=build_depth.DEFAULT_MODEL,
                        )
                        tiled = True
                    refined = build_depth.refine_depth(
                        pil_img, raw_d, sky_p,
                        dilate_px=2, guide_radius=6, use_sky_mask=(scene != "indoor"),
                    )
                    meta = build_depth.save_outputs(
                        tmp_upload, pil_img, refined, packs_dir, stem,
                        build_depth.DEFAULT_MODEL, resolution, tiled,
                        strength=strength, focus=focus,
                    )
                meta["scene"] = scene
                meta["elapsed_sec"] = round(time.time() - t0, 2)
                (packs_dir / f"{stem}.parallax.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
                return self._send_json({"ok": True, "pack": meta})
            except Exception as e:
                return self._send_json({"error": str(e)}, status=500)
            finally:
                if tmp_upload is not None and tmp_upload.exists():
                    tmp_upload.unlink()

        if path == "/api/export/facebook":
            payload = json.loads(self.rfile.read(length) or b"{}")
            name = sanitize_stem(payload.get("name", ""))
            pj = packs_dir / f"{name}.parallax.json"
            if not pj.is_file():
                return self._send_json({"error": "Pack not found"}, status=404)
            try:
                device = torch.device("cpu")
                _, _, _, color_pil, d01 = export_social.load_pack_tensors(pj, device)
                fb_tmp = exports_dir / "fb-tmp"
                jpg, dpng = export_social.export_facebook_3d(color_pil, d01, fb_tmp, name)
                zip_path = exports_dir / f"{name}_facebook_3d_photo.zip"
                with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as zf:
                    zf.write(jpg, jpg.name)
                    zf.write(dpng, dpng.name)
                jpg.unlink(missing_ok=True)
                dpng.unlink(missing_ok=True)
                return self._send_json({"ok": True, "url": f"/exports/{zip_path.name}", "filename": zip_path.name})
            except Exception as e:
                return self._send_json({"error": str(e)}, status=500)

        if path == "/api/export/video":
            payload = json.loads(self.rfile.read(length) or b"{}")
            name = sanitize_stem(payload.get("name", ""))
            preset = payload.get("preset", "reel")
            strength = max(0.005, min(0.10, float(payload.get("strength", 0.044))))
            focus = max(0.0, min(1.0, float(payload.get("focus", 0.52))))
            pj = packs_dir / f"{name}.parallax.json"
            if not pj.is_file():
                return self._send_json({"error": "Pack not found"}, status=404)

            dims = {"reel": (1080, 1920), "feed": (1080, 1350), "wide": (1920, 1080)}.get(preset, (1080, 1920))
            out_mp4 = exports_dir / f"{name}_4d_{preset}.mp4"
            try:
                t0 = time.time()
                with GPU_LOCK:
                    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
                    c_t, d_t, _, _, _ = export_social.load_pack_tensors(pj, device)
                    export_social.render_loop_mp4(
                        c_t, d_t, out_mp4, dims[0], dims[1],
                        strength=strength, focus=focus, fps=60, loop_sec=4.5, loops=2,
                    )
                return self._send_json({
                    "ok": True,
                    "url": f"/exports/{out_mp4.name}",
                    "filename": out_mp4.name,
                    "elapsed_sec": round(time.time() - t0, 1),
                })
            except Exception as e:
                return self._send_json({"error": str(e)}, status=500)

        if path == "/api/push":
            if not self.cfg["enable_adb"]:
                return self._send_json({"error": "ADB push is disabled on this server"}, status=403)
            payload = json.loads(self.rfile.read(length) or b"{}")
            name = sanitize_stem(payload.get("name", ""))
            serial = str(payload.get("serial", "")).strip()
            slot = str(payload.get("slot", "mobile")).strip()
            if not serial:
                return self._send_json({"error": "Missing target ADB serial"}, status=400)
            try:
                res = push_pack_adb(packs_dir, name, serial, slot)
                return self._send_json(res)
            except Exception as e:
                return self._send_json({"error": str(e)}, status=500)

        return self.send_error(HTTPStatus.NOT_FOUND)


def main():
    ap = argparse.ArgumentParser(description="Run Lilith 4D Photo Lab local GPU web app.")
    ap.add_argument("--bind", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=18404)
    ap.add_argument("--packs-dir", type=Path, default=Path("./out"))
    ap.add_argument("--exports-dir", type=Path, default=Path("./exports"))
    ap.add_argument("--comfy-host", default=os.environ.get("COMFY_HOST", "http://127.0.0.1:8188"))
    ap.add_argument("--comfy-root", type=Path, default=Path(os.environ.get("COMFY_ROOT", "./ComfyUI")))
    ap.add_argument("--enable-adb", action="store_true", help="Allow 1-click ADB push to connected Android devices")
    args = ap.parse_args()

    args.packs_dir.mkdir(parents=True, exist_ok=True)
    args.exports_dir.mkdir(parents=True, exist_ok=True)

    srv = ThreadingHTTPServer((args.bind, args.port), PhotoLabHandler)
    srv.app_cfg = {  # type: ignore[attr-defined]
        "web_dir": Path(__file__).resolve().parent / "web",
        "packs_dir": args.packs_dir.resolve(),
        "exports_dir": args.exports_dir.resolve(),
        "comfy_host": args.comfy_host,
        "comfy_root": args.comfy_root.resolve(),
        "enable_adb": args.enable_adb,
    }
    print(f"Lilith 4D Photo Lab running on http://{args.bind}:{args.port}/ (packs={args.packs_dir.resolve()}, cuda={torch.cuda.is_available()})")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
