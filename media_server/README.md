# UiAM P5G QoE Video Streaming Server

Dockerized FastAPI + FFmpeg HLS ABR server for private 5G video QoE testing.

## Quick Start

```bash
docker compose up -d --build
```

The server listens on port `8080`. Verify health:

```bash
curl http://localhost:8080/health
```

## Enabling NVIDIA NVENC (RTX 3060)

If your Docker host has the NVIDIA Container Toolkit installed, uncomment the `deploy.resources.reservations.devices` block in `docker-compose.yml` before running `docker compose up -d --build`.
If no GPU is detected at runtime, the server automatically falls back to `libx264` CPU encoding.

## Endpoints

- `GET /health` — Server status & NVENC availability
- `GET /api/videos` — List uploaded test videos & HLS stream URLs
- `POST /api/videos/upload` — Upload a video (`multipart/form-data`, field `file`), probe metadata, and package into HLS ABR + source passthrough
- `GET /api/videos/{video_id}/download` — Download original reference file
- `DELETE /api/videos/{video_id}` — Delete a video and its HLS segments
- `GET /streams/{video_id}/{file_path}` — Serve HLS `.m3u8` and `.ts` segments (`Cache-Control: no-store`)
