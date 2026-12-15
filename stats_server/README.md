# UiAM P5G Statistics Server

The server stores QoS sessions and samples, plus QoE test results, in a local
SQLite database and provides a browser dashboard. The Android app uploads
statistics automatically (see below); a full manual sync is still available
from the app's History screen.

## Run with Docker Compose

Start the server:

```sh
cd stats_server
docker compose up -d --build
```

The dashboard is available at `http://SERVER_ADDRESS:8090`. The Android app's
**Statistics Server URL** must use the reachable address, for example
`http://192.168.1.20:8090`. Keep port 8090 reachable from the phone's 5G network
(firewall/APN routing may need to be configured).

No API token is required. Any device that can reach the server can send
statistics and read all stored data, including precise GPS coordinates. Only
run it on a trusted local network or private 5G APN, and restrict port 8090
with your firewall. Do not expose this service directly to the public internet.
SQLite data persists in `stats_server/data/`.

## Automatic upload from the app

With **Settings → Statistics Server → Upload measurements automatically**
enabled (the default), each phone pushes its data without user action:

- every *upload interval* (default 30 s) while a QoS session is recording,
- when a QoS session stops, after a QoE test is saved, after importing or
  merging logs,
- whenever the phone gets a network connection (this also covers app start);
  failed uploads are retried with backoff (30 s up to 15 min).

Each upload first asks `GET /api/sync/state` what the server already has and
then sends only the missing sessions, samples and QoE results to
`POST /api/ingest`. Because the server reports its own state, uploads are safe
to retry and a wiped database is refilled automatically. Device model, Android
version and radio firmware are filled in automatically as well.

Automatic upload never deletes anything on the server. Sessions deleted or
merged on the phone stay on the server until the manual **Send statistics to
server** button (a full replace) is used.

## API

- `GET /health` — health check
- `POST /api/sync` — replace the sending device's QoS sessions, measurement samples, and QoE results
- `GET /api/sync/state?device_id=…` — what the server holds for a device (per-session highest sample id, end time, name; QoE ids)
- `POST /api/ingest` — incremental upload: upsert sessions, merge samples by id, upsert QoE results; never deletes
- `GET /api/stats` — read all device statistics
