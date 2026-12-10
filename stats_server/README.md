# UiAM P5G Statistics Server

The server stores QoS sessions and samples, plus QoE test results, in a local
SQLite database and provides a browser dashboard. Statistics are sent only
when the user starts a sync from the app's History screen.

## Run with Docker Compose

Create `stats_server/.env` with a private API token:

```env
P5G_STATS_API_TOKEN=replace-with-a-long-random-secret
```

Then start the server:

```sh
cd stats_server
docker compose up -d --build
```

The dashboard is available at `http://SERVER_ADDRESS:8090`. Enter the same API
token in the dashboard and in the app settings. The Android app's
**Statistics Server URL** must use the reachable address, for example
`http://192.168.1.20:8090`. Keep port 8090 reachable from the phone's 5G network
(firewall/APN routing may need to be configured).

The server requires a token for both reading and writing statistics. The
dashboard itself does not expose stored data until a valid token is entered.
Use HTTPS through a trusted reverse proxy and restrict network access before
exposing the service to the public internet; measurement records may include
precise GPS coordinates. SQLite data persists in `stats_server/data/`.

## API

- `GET /health` — health check
- `POST /api/sync` — replace the sending device's QoS sessions, measurement
  samples, and QoE results (`Authorization: Bearer <token>`)
- `GET /api/stats` — read all device statistics (`Authorization: Bearer <token>`)
