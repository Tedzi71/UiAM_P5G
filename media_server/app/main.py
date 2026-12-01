import asyncio
import json
import os
import shutil
import subprocess
import threading
import time
import uuid
from pathlib import Path
from typing import Any

from fastapi import BackgroundTasks, FastAPI, File, HTTPException, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, Response

DATA_DIR = Path(os.environ.get("P5G_DATA_DIR", "/app/data"))
ORIGINALS_DIR = DATA_DIR / "originals"
STREAMS_DIR = DATA_DIR / "streams"
METADATA_FILE = DATA_DIR / "metadata.json"

ORIGINALS_DIR.mkdir(parents=True, exist_ok=True)
STREAMS_DIR.mkdir(parents=True, exist_ok=True)

_meta_lock = threading.Lock()

ABR_LADDER = [
    {"name": "2160p", "height": 2160, "bitrate_kbps": 20000, "maxrate_kbps": 24000, "bufsize_kbps": 40000},
    {"name": "1080p", "height": 1080, "bitrate_kbps": 6000, "maxrate_kbps": 7500, "bufsize_kbps": 12000},
    {"name": "720p", "height": 720, "bitrate_kbps": 3000, "maxrate_kbps": 3800, "bufsize_kbps": 6000},
    {"name": "480p", "height": 480, "bitrate_kbps": 1200, "maxrate_kbps": 1600, "bufsize_kbps": 2400},
]


def detect_nvenc() -> bool:
    """Test whether h264_nvenc is usable on this host (not just compiled in)."""
    try:
        res = subprocess.run(
            [
                "ffmpeg", "-y", "-f", "lavfi", "-i", "color=c=black:s=128x128:d=0.1",
                "-c:v", "h264_nvenc", "-f", "null", "-",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=8,
        )
        return res.returncode == 0
    except Exception:
        return False


NVENC_AVAILABLE = detect_nvenc()

app = FastAPI(title="UiAM P5G QoE Streaming Server", version="1.0.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


def _load_metadata() -> dict[str, Any]:
    with _meta_lock:
        if not METADATA_FILE.exists():
            return {}
        try:
            return json.loads(METADATA_FILE.read_text(encoding="utf-8"))
        except Exception:
            return {}


def _save_metadata(data: dict[str, Any]) -> None:
    with _meta_lock:
        tmp = METADATA_FILE.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, indent=2), encoding="utf-8")
        tmp.replace(METADATA_FILE)


def _update_video_entry(video_id: str, updates: dict[str, Any]) -> None:
    with _meta_lock:
        data = {}
        if METADATA_FILE.exists():
            try:
                data = json.loads(METADATA_FILE.read_text(encoding="utf-8"))
            except Exception:
                data = {}
        if video_id in data:
            data[video_id].update(updates)
            tmp = METADATA_FILE.with_suffix(".tmp")
            tmp.write_text(json.dumps(data, indent=2), encoding="utf-8")
            tmp.replace(METADATA_FILE)


def probe_video(file_path: Path) -> dict[str, Any]:
    """Extract resolution, fps, codec, bitrate, duration, and audio presence via ffprobe."""
    cmd = [
        "ffprobe", "-v", "quiet", "-print_format", "json",
        "-show_format", "-show_streams", str(file_path),
    ]
    res = subprocess.run(cmd, capture_output=True, text=True, check=True)
    info = json.loads(res.stdout)

    video_stream = next((s for s in info.get("streams", []) if s.get("codec_type") == "video"), None)
    audio_stream = next((s for s in info.get("streams", []) if s.get("codec_type") == "audio"), None)
    if not video_stream:
        raise ValueError("Uploaded file contains no video stream")

    width = int(video_stream.get("width", 0))
    height = int(video_stream.get("height", 0))
    codec = str(video_stream.get("codec_name", "unknown"))

    fps = 30.0
    rate_str = video_stream.get("avg_frame_rate") or video_stream.get("r_frame_rate") or "30/1"
    if "/" in rate_str:
        num, den = rate_str.split("/", 1)
        if float(den) > 0:
            fps = round(float(num) / float(den), 2)
    else:
        fps = round(float(rate_str), 2)

    fmt = info.get("format", {})
    duration_sec = round(float(fmt.get("duration", 0.0)), 2)
    bit_rate = int(fmt.get("bit_rate") or video_stream.get("bit_rate") or 0)
    bitrate_kbps = max(1, bit_rate // 1000) if bit_rate > 0 else 0

    return {
        "width": width,
        "height": height,
        "fps": fps,
        "codec": codec,
        "bitrate_kbps": bitrate_kbps,
        "duration_sec": duration_sec,
        "has_audio": audio_stream is not None,
    }


def package_video_hls(video_id: str, original_path: Path, meta: dict[str, Any]) -> None:
    """Create fast source.m3u8 passthrough + ABR HLS ladder (master.m3u8)."""
    out_dir = STREAMS_DIR / video_id
    out_dir.mkdir(parents=True, exist_ok=True)

    try:
        # 1. Fast source passthrough HLS (no re-encoding, preserves 8K/4K original quality)
        source_cmd = [
            "ffmpeg", "-y", "-i", str(original_path),
            "-c", "copy",
            "-hls_time", "2",
            "-hls_list_size", "0",
            "-hls_segment_filename", str(out_dir / "source_%04d.ts"),
            str(out_dir / "source.m3u8"),
        ]
        subprocess.run(source_cmd, capture_output=True, text=True, check=True)

        # 2. Build ABR ladder <= source height (never upscale)
        src_height = meta.get("height", 1080) or 1080
        variants = [v for v in ABR_LADDER if v["height"] <= src_height]
        if not variants:
            variants = [ABR_LADDER[-1]]

        has_audio = meta.get("has_audio", False)
        master_lines = ["#EXTM3U", "#EXT-X-VERSION:3"]

        encoder = "h264_nvenc" if NVENC_AVAILABLE else "libx264"
        preset = "p4" if NVENC_AVAILABLE else "veryfast"

        for v in variants:
            v_name = v["name"]
            v_playlist = f"{v_name}.m3u8"
            cmd = [
                "ffmpeg", "-y", "-i", str(original_path),
                "-vf", f"scale=-2:{v['height']}",
                "-c:v", encoder, "-preset", preset,
                "-b:v", f"{v['bitrate_kbps']}k",
                "-maxrate", f"{v['maxrate_kbps']}k",
                "-bufsize", f"{v['bufsize_kbps']}k",
                "-g", "60", "-keyint_min", "60",
            ]
            if has_audio:
                cmd += ["-c:a", "aac", "-b:a", "128k", "-ac", "2"]
            else:
                cmd += ["-an"]

            cmd += [
                "-hls_time", "2",
                "-hls_list_size", "0",
                "-hls_segment_filename", str(out_dir / f"{v_name}_%04d.ts"),
                str(out_dir / v_playlist),
            ]
            subprocess.run(cmd, capture_output=True, text=True, check=True)

            est_width = int(round((meta.get("width", 1920) or 1920) * (v["height"] / src_height)))
            if est_width % 2 != 0:
                est_width += 1
            bandwidth = (v["bitrate_kbps"] + (128 if has_audio else 0)) * 1000
            master_lines.append(
                f"#EXT-X-STREAM-INF:BANDWIDTH={bandwidth},RESOLUTION={est_width}x{v['height']}"
            )
            master_lines.append(v_playlist)

        (out_dir / "master.m3u8").write_text("\n".join(master_lines) + "\n", encoding="utf-8")
        _update_video_entry(video_id, {"status": "ready", "error": None})
    except subprocess.CalledProcessError as exc:
        err = exc.stderr[-500:] if exc.stderr else str(exc)
        _update_video_entry(video_id, {"status": "error", "error": err})
    except Exception as exc:
        _update_video_entry(video_id, {"status": "error", "error": str(exc)})


@app.get("/health")
def health() -> dict[str, Any]:
    return {
        "status": "ok",
        "nvenc_available": NVENC_AVAILABLE,
    }


@app.get("/api/videos")
def list_videos() -> dict[str, Any]:
    data = _load_metadata()
    videos = sorted(data.values(), key=lambda x: x.get("uploaded_at", 0), reverse=True)
    return {"videos": videos}


@app.post("/api/videos/upload")
async def upload_video(
    background_tasks: BackgroundTasks,
    file: UploadFile = File(...),
) -> dict[str, Any]:
    if not file.filename:
        raise HTTPException(status_code=400, detail="Missing filename")

    video_id = uuid.uuid4().hex[:12]
    safe_name = Path(file.filename).name.replace(" ", "_")
    original_path = ORIGINALS_DIR / f"{video_id}_{safe_name}"

    size_bytes = 0
    with original_path.open("wb") as out_f:
        while chunk := await file.read(1024 * 1024):
            out_f.write(chunk)
            size_bytes += len(chunk)

    try:
        probe = await asyncio.to_thread(probe_video, original_path)
    except Exception as exc:
        original_path.unlink(missing_ok=True)
        raise HTTPException(status_code=400, detail=f"Invalid video file: {exc}")

    entry = {
        "id": video_id,
        "filename": safe_name,
        "size_bytes": size_bytes,
        "uploaded_at": int(time.time() * 1000),
        "status": "processing",
        "error": None,
        "width": probe["width"],
        "height": probe["height"],
        "fps": probe["fps"],
        "codec": probe["codec"],
        "bitrate_kbps": probe["bitrate_kbps"],
        "duration_sec": probe["duration_sec"],
        "abr_url": f"/streams/{video_id}/master.m3u8",
        "source_url": f"/streams/{video_id}/source.m3u8",
        "download_url": f"/api/videos/{video_id}/download",
        "original_path": str(original_path),
    }

    data = _load_metadata()
    data[video_id] = entry
    _save_metadata(data)

    background_tasks.add_task(package_video_hls, video_id, original_path, probe)
    return entry


@app.get("/api/videos/{video_id}/download")
def download_video(video_id: str) -> FileResponse:
    data = _load_metadata()
    entry = data.get(video_id)
    if not entry:
        raise HTTPException(status_code=404, detail="Video not found")
    path = Path(entry["original_path"])
    if not path.exists():
        raise HTTPException(status_code=404, detail="Original file missing")
    return FileResponse(
        path=path,
        filename=entry["filename"],
        media_type="application/octet-stream",
    )


@app.delete("/api/videos/{video_id}")
def delete_video(video_id: str) -> dict[str, str]:
    data = _load_metadata()
    entry = data.pop(video_id, None)
    if not entry:
        raise HTTPException(status_code=404, detail="Video not found")
    _save_metadata(data)

    Path(entry["original_path"]).unlink(missing_ok=True)
    stream_dir = STREAMS_DIR / video_id
    if stream_dir.exists():
        shutil.rmtree(stream_dir, ignore_errors=True)
    return {"status": "deleted", "id": video_id}


@app.get("/streams/{video_id}/{file_path:path}")
def serve_stream_file(video_id: str, file_path: str) -> Response:
    target = (STREAMS_DIR / video_id / file_path).resolve()
    base = (STREAMS_DIR / video_id).resolve()
    if not str(target).startswith(str(base)) or not target.is_file():
        raise HTTPException(status_code=404, detail="Stream segment not found")

    media_type = "application/vnd.apple.mpegurl" if target.suffix == ".m3u8" else "video/mp2t"
    content = target.read_bytes()
    return Response(
        content=content,
        media_type=media_type,
        headers={
            "Cache-Control": "no-store, no-cache, must-revalidate, max-age=0",
            "Pragma": "no-cache",
        },
    )
