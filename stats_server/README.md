# UiAM P5G Statistics Server

The server stores QoS sessions and samples, plus QoE test results, in a local
SQLite database and provides a browser dashboard. Statistics are sent only
when the user starts a sync from the app's History screen.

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

## API

- `GET /health` — health check
- `POST /api/sync` — replace the sending device's QoS sessions, measurement samples, and QoE results
- `GET /api/stats` — read all device statistics
