# P5G iperf3 Server (Containerized)

Crash-resistant, auto-restarting `iperf3` server for throughput benchmarking with `UiAM_P5G`.

## Resilience Features
- **In-container supervisor** (`entrypoint.sh` + `tini`): Automatically restarts `iperf3` within 1 second if the process exits or crashes, while handling `SIGTERM`/`SIGINT` cleanly.
- **Container restart policy**: `restart: unless-stopped` recovers from container failures and host/Docker daemon restarts.
- **Healthcheck**: Probes TCP port `5201` every 15 seconds.
- **Resource & log bounds**: Capped at 256 MB RAM, 1 CPU, 64 PIDs, and rotating 10 MB × 3 log files.

## Usage
```bash
cd iperf_server
docker compose up -d --build
```

Check status and logs:
```bash
docker compose ps
docker compose logs -f
```

Stop the server:
```bash
docker compose down
```

## Connecting from `UiAM_P5G`
- **Android Emulator**: Set Server IP to `10.0.2.2` and Port to `5201` in **Settings**.
- **Physical Device (LAN / 5G Lab)**: Set Server IP to the host machine's reachable IPv4 address and Port to `5201` (ensure firewall allows TCP/UDP `5201`).
