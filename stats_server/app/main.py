import csv
import hashlib
import io
import json
import math
import os
import sqlite3
import time
from contextlib import contextmanager
from datetime import datetime
from pathlib import Path
from typing import Any, Iterator

from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import FileResponse, Response
from pydantic import BaseModel, Field

DATA_DIR = Path(os.environ.get("P5G_STATS_DATA_DIR", "/app/data"))
DATABASE_PATH = DATA_DIR / "statistics.db"
APP_DIR = Path(__file__).parent

app = FastAPI(title="UiAM P5G Distributed QoS/QoE Analytics Hub", version="2.2.1")


class SessionData(BaseModel):
    session: dict[str, Any]
    samples: list[dict[str, Any]] = Field(default_factory=list)


class SyncData(BaseModel):
    device_id: str = Field(min_length=1, max_length=128)
    device_info: dict[str, Any] = Field(default_factory=dict)
    sessions: list[SessionData] = Field(default_factory=list)
    qoe_results: list[dict[str, Any]] = Field(default_factory=list)


class DeviceMetadataUpdate(BaseModel):
    node_name: str = ""
    device_model: str = ""
    os_version: str = ""
    modem_info: str = ""


class GnbStationCreate(BaseModel):
    name: str = Field(min_length=1, max_length=128)
    latitude: float
    longitude: float
    azimuth: float = -1
    pci: int = -1
    band: str = ""
    notes: str = ""


@contextmanager
def get_connection() -> Iterator[sqlite3.Connection]:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    connection = sqlite3.connect(DATABASE_PATH, timeout=30)
    connection.row_factory = sqlite3.Row
    connection.execute("PRAGMA foreign_keys = ON")
    try:
        yield connection
        connection.commit()
    except Exception:
        connection.rollback()
        raise
    finally:
        connection.close()


def initialize_database() -> None:
    with get_connection() as connection:
        try:
            connection.execute("PRAGMA journal_mode = WAL")
        except sqlite3.OperationalError:
            pass
        connection.executescript(
            """
            CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                last_sync INTEGER NOT NULL,
                device_model TEXT DEFAULT '',
                node_name TEXT DEFAULT '',
                os_version TEXT DEFAULT '',
                modem_info TEXT DEFAULT '',
                source_type TEXT DEFAULT 'app_sync'
            );
            CREATE TABLE IF NOT EXISTS qos_sessions (
                device_id TEXT NOT NULL,
                session_id INTEGER NOT NULL,
                start_time INTEGER NOT NULL,
                session_json TEXT NOT NULL,
                samples_json TEXT NOT NULL,
                PRIMARY KEY (device_id, session_id)
            );
            CREATE TABLE IF NOT EXISTS qoe_results (
                device_id TEXT NOT NULL,
                result_id INTEGER NOT NULL,
                timestamp INTEGER NOT NULL,
                result_json TEXT NOT NULL,
                PRIMARY KEY (device_id, result_id)
            );
            CREATE TABLE IF NOT EXISTS gnb_stations (
                station_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                latitude REAL NOT NULL,
                longitude REAL NOT NULL,
                azimuth REAL DEFAULT -1,
                pci INTEGER DEFAULT -1,
                band TEXT DEFAULT '',
                notes TEXT DEFAULT ''
            );
            """
        )
        existing_cols = {
            row["name"] for row in connection.execute("PRAGMA table_info(devices)").fetchall()
        }
        migrations = {
            "device_model": "TEXT DEFAULT ''",
            "node_name": "TEXT DEFAULT ''",
            "os_version": "TEXT DEFAULT ''",
            "modem_info": "TEXT DEFAULT ''",
            "source_type": "TEXT DEFAULT 'app_sync'",
        }
        for col, col_def in migrations.items():
            if col not in existing_cols:
                connection.execute(f"ALTER TABLE devices ADD COLUMN {col} {col_def}")


@app.on_event("startup")
def startup() -> None:
    initialize_database()


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok"}


@app.get("/")
def dashboard() -> FileResponse:
    return FileResponse(APP_DIR / "index.html")


def _extract_rsrp(sample: dict[str, Any]) -> float | None:
    for key in ("displayRsrp", "nrSsRsrp", "lteRsrp", "rsrp"):
        val = sample.get(key)
        if isinstance(val, (int, float)) and -139 < val < -20:
            return float(val)
    return None


def _extract_sinr(sample: dict[str, Any]) -> float | None:
    for key in ("displaySinr", "nrSsSinr", "lteSinr", "sinr"):
        val = sample.get(key)
        if isinstance(val, (int, float)) and -22.5 < val < 60:
            return float(val)
    return None


def _percentile(sorted_vals: list[float], p: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return sorted_vals[0]
    k = (len(sorted_vals) - 1) * (p / 100.0)
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return sorted_vals[int(k)]
    return sorted_vals[f] * (c - k) + sorted_vals[c] * (k - f)


def _metric_summary(values: list[float]) -> dict[str, float]:
    if not values:
        return {"count": 0, "mean": 0.0, "p50": 0.0, "p95": 0.0, "min": 0.0, "max": 0.0}
    s = sorted(values)
    return {
        "count": len(s),
        "mean": round(sum(s) / len(s), 2),
        "p50": round(_percentile(s, 50), 2),
        "p95": round(_percentile(s, 95), 2),
        "min": round(s[0], 2),
        "max": round(s[-1], 2),
    }


def _compute_cdf(values: list[float], max_points: int = 40) -> list[dict[str, float]]:
    if not values:
        return []
    s = sorted(values)
    n = len(s)
    if n <= max_points:
        return [{"x": round(val, 2), "y": round(((idx + 1) / n) * 100, 1)} for idx, val in enumerate(s)]
    points = []
    for step in range(max_points):
        idx = round(step * (n - 1) / (max_points - 1))
        points.append({"x": round(s[idx], 2), "y": round(((idx + 1) / n) * 100, 1)})
    return points


@app.post("/api/sync")
def sync_statistics(payload: SyncData) -> dict[str, int | str]:
    if len(payload.sessions) > 5000 or len(payload.qoe_results) > 5000:
        raise HTTPException(status_code=413, detail="Too many records in one sync")

    session_rows = []
    sample_count = 0
    for item in payload.sessions:
        session = item.session
        samples = item.samples
        session_id = session.get("id")
        if not isinstance(session_id, int):
            raise HTTPException(status_code=422, detail="Each session must have an integer id")
        session_rows.append(
            (
                payload.device_id,
                session_id,
                int(session.get("startTime", 0)),
                json.dumps(session, separators=(",", ":"), allow_nan=False),
                json.dumps(samples, separators=(",", ":"), allow_nan=False),
            )
        )
        sample_count += len(samples)

    qoe_rows = []
    for result in payload.qoe_results:
        result_id = result.get("id")
        if not isinstance(result_id, int):
            raise HTTPException(status_code=422, detail="Each QoE result must have an integer id")
        qoe_rows.append(
            (
                payload.device_id,
                result_id,
                int(result.get("timestamp", 0)),
                json.dumps(result, separators=(",", ":"), allow_nan=False),
            )
        )

    with get_connection() as connection:
        connection.execute("BEGIN IMMEDIATE")
        connection.execute("DELETE FROM qos_sessions WHERE device_id = ?", (payload.device_id,))
        connection.execute("DELETE FROM qoe_results WHERE device_id = ?", (payload.device_id,))
        connection.executemany(
            """
            INSERT INTO qos_sessions (device_id, session_id, start_time, session_json, samples_json)
            VALUES (?, ?, ?, ?, ?)
            """,
            session_rows,
        )
        connection.executemany(
            """
            INSERT INTO qoe_results (device_id, result_id, timestamp, result_json)
            VALUES (?, ?, ?, ?)
            """,
            qoe_rows,
        )
        _upsert_device(connection, payload.device_id, payload.device_info, "app_sync")

    return {
        "status": "ok",
        "sessions": len(session_rows),
        "samples": sample_count,
        "qoe_results": len(qoe_rows),
    }


def _upsert_device(connection: sqlite3.Connection, device_id: str, device_info: dict[str, Any], source_type: str) -> None:
    info = device_info or {}
    device_model = str(info.get("device_model") or info.get("model") or "")
    node_name = str(info.get("node_name") or info.get("location") or "")
    os_version = str(info.get("os_version") or info.get("android_version") or "")
    modem_info = str(info.get("modem_info") or info.get("band") or "")
    connection.execute(
        """
        INSERT INTO devices (device_id, last_sync, device_model, node_name, os_version, modem_info, source_type)
        VALUES (?, strftime('%s', 'now') * 1000, ?, ?, ?, ?, ?)
        ON CONFLICT(device_id) DO UPDATE SET
            last_sync = excluded.last_sync,
            source_type = excluded.source_type,
            device_model = CASE WHEN excluded.device_model != '' THEN excluded.device_model ELSE devices.device_model END,
            node_name = CASE WHEN excluded.node_name != '' THEN excluded.node_name ELSE devices.node_name END,
            os_version = CASE WHEN excluded.os_version != '' THEN excluded.os_version ELSE devices.os_version END,
            modem_info = CASE WHEN excluded.modem_info != '' THEN excluded.modem_info ELSE devices.modem_info END
        """,
        (device_id, device_model, node_name, os_version, modem_info, source_type),
    )


@app.get("/api/sync/state")
def get_sync_state(device_id: str) -> dict[str, Any]:
    """What the server already holds for a device, so clients can upload only the difference."""
    sessions: dict[str, dict[str, Any]] = {}
    with get_connection() as connection:
        for row in connection.execute(
            "SELECT session_id, session_json, samples_json FROM qos_sessions WHERE device_id = ?",
            (device_id,),
        ):
            session = json.loads(row["session_json"])
            samples = json.loads(row["samples_json"])
            sample_ids = [s["id"] for s in samples if isinstance(s.get("id"), int)]
            sessions[str(row["session_id"])] = {
                "max_sample_id": max(sample_ids) if sample_ids else 0,
                "sample_count": len(samples),
                "end_time": int(session.get("endTime") or 0),
                "name": str(session.get("name") or ""),
            }
        qoe_ids = [
            row["result_id"]
            for row in connection.execute("SELECT result_id FROM qoe_results WHERE device_id = ?", (device_id,))
        ]
    return {"device_id": device_id, "sessions": sessions, "qoe_ids": qoe_ids}


@app.post("/api/ingest")
def ingest_statistics(payload: SyncData) -> dict[str, int | str]:
    """Incremental upload used by automatic sync: upserts sessions, merges samples by id, never deletes."""
    if len(payload.sessions) > 5000 or len(payload.qoe_results) > 5000:
        raise HTTPException(status_code=413, detail="Too many records in one upload")

    for item in payload.sessions:
        if not isinstance(item.session.get("id"), int):
            raise HTTPException(status_code=422, detail="Each session must have an integer id")
        if any(not isinstance(s.get("id"), int) for s in item.samples):
            raise HTTPException(status_code=422, detail="Each sample must have an integer id")
    for result in payload.qoe_results:
        if not isinstance(result.get("id"), int):
            raise HTTPException(status_code=422, detail="Each QoE result must have an integer id")

    new_samples = 0
    with get_connection() as connection:
        connection.execute("BEGIN IMMEDIATE")
        for item in payload.sessions:
            session_id = item.session["id"]
            row = connection.execute(
                "SELECT session_json, samples_json FROM qos_sessions WHERE device_id = ? AND session_id = ?",
                (payload.device_id, session_id),
            ).fetchone()
            merged: dict[int, dict[str, Any]] = {}
            session = item.session
            if row is not None:
                merged = {s["id"]: s for s in json.loads(row["samples_json"]) if isinstance(s.get("id"), int)}
                # A metadata-only update must not wipe fields the client didn't resend.
                session = {**json.loads(row["session_json"]), **item.session}
            before = len(merged)
            for sample in item.samples:
                merged[sample["id"]] = sample
            new_samples += len(merged) - before
            samples = sorted(merged.values(), key=lambda s: (int(s.get("timestamp") or 0), s["id"]))
            connection.execute(
                """
                INSERT OR REPLACE INTO qos_sessions (device_id, session_id, start_time, session_json, samples_json)
                VALUES (?, ?, ?, ?, ?)
                """,
                (
                    payload.device_id,
                    session_id,
                    int(session.get("startTime", 0)),
                    json.dumps(session, separators=(",", ":"), allow_nan=False),
                    json.dumps(samples, separators=(",", ":"), allow_nan=False),
                ),
            )
        connection.executemany(
            """
            INSERT OR REPLACE INTO qoe_results (device_id, result_id, timestamp, result_json)
            VALUES (?, ?, ?, ?)
            """,
            [
                (
                    payload.device_id,
                    result["id"],
                    int(result.get("timestamp", 0)),
                    json.dumps(result, separators=(",", ":"), allow_nan=False),
                )
                for result in payload.qoe_results
            ],
        )
        _upsert_device(connection, payload.device_id, payload.device_info, "app_auto")

    return {
        "status": "ok",
        "sessions": len(payload.sessions),
        "samples": new_samples,
        "qoe_results": len(payload.qoe_results),
    }


@app.post("/api/devices/{device_id}/metadata")
def update_device_metadata(device_id: str, meta: DeviceMetadataUpdate) -> dict[str, str]:
    with get_connection() as connection:
        cur = connection.execute(
            """
            UPDATE devices
            SET node_name = ?, device_model = ?, os_version = ?, modem_info = ?
            WHERE device_id = ?
            """,
            (meta.node_name.strip(), meta.device_model.strip(), meta.os_version.strip(), meta.modem_info.strip(), device_id),
        )
        if cur.rowcount == 0:
            raise HTTPException(status_code=404, detail="Device not found")
    return {"status": "ok"}


@app.delete("/api/devices/{device_id}")
def delete_device(device_id: str) -> dict[str, str]:
    with get_connection() as connection:
        connection.execute("DELETE FROM qos_sessions WHERE device_id = ?", (device_id,))
        connection.execute("DELETE FROM qoe_results WHERE device_id = ?", (device_id,))
        connection.execute("DELETE FROM devices WHERE device_id = ?", (device_id,))
    return {"status": "ok"}


@app.post("/api/stations")
def create_station(station: GnbStationCreate) -> dict[str, Any]:
    station_id = hashlib.sha1(f"{station.name}:{station.latitude}:{station.longitude}:{time.time()}".encode()).hexdigest()[:12]
    with get_connection() as connection:
        connection.execute(
            """
            INSERT INTO gnb_stations (station_id, name, latitude, longitude, azimuth, pci, band, notes)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (station_id, station.name.strip(), station.latitude, station.longitude, station.azimuth, station.pci, station.band.strip(), station.notes.strip()),
        )
    return {"status": "ok", "station_id": station_id}


@app.delete("/api/stations/{station_id}")
def delete_station(station_id: str) -> dict[str, str]:
    with get_connection() as connection:
        connection.execute("DELETE FROM gnb_stations WHERE station_id = ?", (station_id,))
    return {"status": "ok"}


def _to_float(val: Any, default: float = 0.0) -> float:
    if val is None:
        return default
    s = str(val).strip().replace(",", ".")
    if not s or s in ("-", "—", "NaN", "nan", "null", "None"):
        return default
    try:
        return float(s)
    except ValueError:
        return default


def _to_int(val: Any, default: int = 0) -> int:
    return int(round(_to_float(val, float(default))))


def _parse_timestamp_ms(val: Any, fallback_ms: int) -> int:
    num = _to_int(val, 0)
    if num > 0:
        return num * 1000 if num < 10_000_000_000 else num
    s = str(val or "").strip()
    if s:
        try:
            return int(datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp() * 1000)
        except ValueError:
            pass
    return fallback_ms


def _pick(row: dict[str, str], aliases: list[str], default: Any = "") -> Any:
    lowered = {k.strip().lower(): v for k, v in row.items() if k is not None}
    for alias in aliases:
        if alias.lower() in lowered and lowered[alias.lower()].strip() != "":
            return lowered[alias.lower()].strip()
    return default


@app.post("/api/import/csv")
async def import_csv(
    file: UploadFile = File(...),
    device_id: str = Form(""),
    node_name: str = Form(""),
    device_model: str = Form(""),
    os_version: str = Form(""),
    modem_info: str = Form(""),
    record_type: str = Form("auto"),
    session_name: str = Form(""),
) -> dict[str, Any]:
    raw_bytes = await file.read()
    if not raw_bytes:
        raise HTTPException(status_code=400, detail="Empty CSV file")

    text = raw_bytes.decode("utf-8-sig", errors="replace")
    first_line = text.splitlines()[0] if text.splitlines() else ""
    delimiter = ";" if first_line.count(";") > first_line.count(",") else ","

    reader = csv.DictReader(io.StringIO(text), delimiter=delimiter)
    rows = [r for r in reader if any(v and v.strip() for v in r.values())]
    if not rows:
        raise HTTPException(status_code=422, detail="No valid rows found in CSV")

    headers_lower = {h.strip().lower() for h in (reader.fieldnames or [])}
    detected_type = record_type
    if detected_type == "auto":
        qoe_hints = {"qoe_id", "videoname", "subjectivemos", "estimatedmos", "startupdelayms", "stallcount", "mos", "video_name", "estimated_mos"}
        detected_type = "qoe" if headers_lower.intersection(qoe_hints) else "qos"

    csv_device_id = _pick(rows[0], ["device_id", "deviceId", "device", "terminal_id", "user_id"], "")
    clean_stem = Path(file.filename or "node").name.replace(".csv.txt", "").replace(".csv", "").replace(".txt", "")
    final_device_id = (device_id.strip() or csv_device_id or f"csv-{clean_stem}")[:128]
    final_model = device_model.strip() or _pick(rows[0], ["device_model", "deviceModel", "model"], "")
    final_node = node_name.strip() or _pick(rows[0], ["node_name", "nodeName", "location", "site", "user_name"], "")
    final_os = os_version.strip() or _pick(rows[0], ["os_version", "osVersion", "android_version"], "")
    final_modem = modem_info.strip() or _pick(rows[0], ["modem_info", "modemInfo", "band", "nr_state"], "")

    now_ms = int(time.time() * 1000)

    with get_connection() as connection:
        connection.execute("BEGIN IMMEDIATE")

        if detected_type == "qoe":
            imported_qoe = 0
            for idx, r in enumerate(rows):
                ts = _parse_timestamp_ms(_pick(r, ["timestamp_epoch", "timestamp", "time", "ts"], ""), now_ms + idx * 1000)
                video_name = _pick(r, ["videoName", "video_name", "video"], f"Video Test #{idx + 1}")
                acc = _to_float(_pick(r, ["accuracy_m", "accuracy", "gps_accuracy"], 0.0))
                lat_coord = _to_float(_pick(r, ["latitude", "lat"], 0.0))
                lon_coord = _to_float(_pick(r, ["longitude", "lon", "lng"], 0.0))
                if acc > 15.0:
                    lat_coord, lon_coord = 0.0, 0.0

                raw_rsrp = _to_float(_pick(r, ["nr_ss_rsrp_dbm", "ss_rsrp_dbm", "rsrp", "rsrp_dbm"], -140.0), -140.0)
                raw_sinr = _to_float(_pick(r, ["nr_ss_sinr_db", "ss_sinr_db", "sinr", "sinr_db"], -23.0), -23.0)

                stable_id = int(hashlib.sha1(f"{final_device_id}:{ts}:{video_name}:{idx}".encode()).hexdigest()[:12], 16)
                result_obj = {
                    "id": stable_id,
                    "videoName": video_name,
                    "networkType": _pick(r, ["networkType", "network_type", "network"], "5G NR"),
                    "timestamp": ts,
                    "latitude": lat_coord,
                    "longitude": lon_coord,
                    "pci": str(_pick(r, ["nr_pci", "pci"], "")).strip(),
                    "videoResolution": _pick(r, ["videoResolution", "video_resolution", "resolution"], "1080p"),
                    "playbackMode": _pick(r, ["playbackMode", "playback_mode"], "DASH"),
                    "streamMode": _pick(r, ["streamMode", "stream_mode"], "5G-P5G"),
                    "subjectiveMos": _to_float(_pick(r, ["subjectiveMos", "subjective_mos", "mos"], 4.0)),
                    "estimatedMos": _to_float(_pick(r, ["estimatedMos", "estimated_mos", "mos"], 4.0)),
                    "startupDelayMs": _to_int(_pick(r, ["startupDelayMs", "startup_delay_ms", "startup"], 250)),
                    "stallCount": _to_int(_pick(r, ["stallCount", "stall_count", "stalls"], 0)),
                    "avgBitrateKbps": _to_float(_pick(r, ["avgBitrateKbps", "avg_bitrate_kbps", "bitrate"], 12000)),
                    "rsrpDbm": raw_rsrp if -139 < raw_rsrp < -20 else None,
                    "sinrDb": raw_sinr if -22.5 < raw_sinr < 60 else None,
                }
                connection.execute(
                    """
                    INSERT OR REPLACE INTO qoe_results (device_id, result_id, timestamp, result_json)
                    VALUES (?, ?, ?, ?)
                    """,
                    (final_device_id, stable_id, ts, json.dumps(result_obj, separators=(",", ":"))),
                )
                imported_qoe += 1

            summary = {"imported_type": "qoe", "qoe_results": imported_qoe, "sessions": 0, "samples": 0}
        else:
            grouped: dict[str, list[dict[str, Any]]] = {}
            default_sess = session_name.strip() or f"CSV: {clean_stem}"
            for idx, r in enumerate(rows):
                s_name = _pick(r, ["sessionName", "session_name", "session"], default_sess)
                ts = _parse_timestamp_ms(_pick(r, ["timestamp_epoch", "timestamp", "time", "ts"], ""), now_ms + idx * 1000)

                acc = _to_float(_pick(r, ["accuracy_m", "accuracy", "gps_accuracy"], 0.0))
                speed = _to_float(_pick(r, ["speed_kmh", "speed"], 0.0))
                lat_coord = _to_float(_pick(r, ["latitude", "lat"], 0.0))
                lon_coord = _to_float(_pick(r, ["longitude", "lon", "lng"], 0.0))
                if acc > 15.0 or (idx == 0 and speed > 80.0):
                    lat_coord, lon_coord = 0.0, 0.0

                rsrp = _to_float(_pick(r, ["ss_rsrp_dbm", "displayRsrp", "nrSsRsrp", "lteRsrp", "rsrp"], -140.0))
                sinr = _to_float(_pick(r, ["ss_sinr_db", "displaySinr", "nrSsSinr", "lteSinr", "sinr"], -23.0))
                lat = _to_float(_pick(r, ["gateway_latency_ms", "gatewayLatencyMs", "latency", "latency_ms", "ping"], 0.0))
                pkt_loss = _to_float(_pick(r, ["packet_loss_pct", "packet_loss", "loss"], 0.0))
                if pkt_loss >= 100.0:
                    lat = 0.0

                dl = _to_float(_pick(r, ["iperf_dl_mbps", "iperfDlMbps", "dl_mbps", "dl", "downlink", "throughput_dl"], 0.0))
                ul = _to_float(_pick(r, ["iperf_ul_mbps", "iperfUlMbps", "ul_mbps", "ul", "uplink", "throughput_ul"], 0.0))

                sample = {
                    "timestamp": ts,
                    "networkType": _pick(r, ["network_type", "networkType", "network"], "5G NR"),
                    "latitude": lat_coord,
                    "longitude": lon_coord,
                    "displayRsrp": rsrp,
                    "nrSsRsrp": rsrp,
                    "displaySinr": sinr,
                    "nrSsSinr": sinr,
                    "gatewayLatencyMs": lat,
                    "iperfDlMbps": dl,
                    "iperfUlMbps": ul,
                    "pci": str(_pick(r, ["nr_pci", "pci", "cellId", "cell_id"], "")).strip(),
                }
                grouped.setdefault(s_name, []).append(sample)

            total_samples = 0
            for s_name, samples in grouped.items():
                rsrps = [x["displayRsrp"] for x in samples if -139 < x["displayRsrp"] < -20]
                sinrs = [x["displaySinr"] for x in samples if -22.5 < x["displaySinr"] < 60]
                lats = [x["gatewayLatencyMs"] for x in samples if x["gatewayLatencyMs"] > 0]
                dls = [x["iperfDlMbps"] for x in samples if x["iperfDlMbps"] > 0]
                nets = [x["networkType"] for x in samples if x["networkType"]]
                dominant_net = max(set(nets), key=nets.count) if nets else "5G NR"
                start_ts = min(x["timestamp"] for x in samples)
                session_id = int(hashlib.sha1(f"{final_device_id}:{s_name}".encode()).hexdigest()[:12], 16)
                session_obj = {
                    "id": session_id,
                    "name": s_name,
                    "dominantNetworkType": dominant_net,
                    "startTime": start_ts,
                    "avgRsrp": round(sum(rsrps) / len(rsrps), 2) if rsrps else 0,
                    "avgSinr": round(sum(sinrs) / len(sinrs), 2) if sinrs else 0,
                    "avgGatewayLatency": round(sum(lats) / len(lats), 2) if lats else 0,
                    "maxDlThroughput": round(max(dls), 2) if dls else 0,
                }
                connection.execute(
                    """
                    INSERT OR REPLACE INTO qos_sessions (device_id, session_id, start_time, session_json, samples_json)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    (
                        final_device_id,
                        session_id,
                        start_ts,
                        json.dumps(session_obj, separators=(",", ":")),
                        json.dumps(samples, separators=(",", ":")),
                    ),
                )
                total_samples += len(samples)

            summary = {"imported_type": "qos", "sessions": len(grouped), "samples": total_samples, "qoe_results": 0}

        connection.execute(
            """
            INSERT INTO devices (device_id, last_sync, device_model, node_name, os_version, modem_info, source_type)
            VALUES (?, ?, ?, ?, ?, ?, 'csv_import')
            ON CONFLICT(device_id) DO UPDATE SET
                last_sync = excluded.last_sync,
                device_model = CASE WHEN excluded.device_model != '' THEN excluded.device_model ELSE devices.device_model END,
                node_name = CASE WHEN excluded.node_name != '' THEN excluded.node_name ELSE devices.node_name END,
                os_version = CASE WHEN excluded.os_version != '' THEN excluded.os_version ELSE devices.os_version END,
                modem_info = CASE WHEN excluded.modem_info != '' THEN excluded.modem_info ELSE devices.modem_info END
            """,
            (final_device_id, now_ms, final_model, final_node, final_os, final_modem),
        )

    return {"status": "ok", "device_id": final_device_id, **summary}


@app.get("/api/stats")
def get_statistics() -> dict[str, list[dict[str, Any]]]:
    with get_connection() as connection:
        devices = [
            dict(row)
            for row in connection.execute(
                """
                SELECT device_id, last_sync, device_model, node_name, os_version, modem_info, source_type
                FROM devices ORDER BY last_sync DESC
                """
            )
        ]
        sessions = []
        for row in connection.execute(
            "SELECT device_id, session_json, samples_json FROM qos_sessions ORDER BY start_time DESC"
        ):
            sessions.append(
                {
                    "device_id": row["device_id"],
                    "session": json.loads(row["session_json"]),
                    "samples": json.loads(row["samples_json"]),
                }
            )
        qoe_results = []
        for row in connection.execute(
            "SELECT device_id, result_json FROM qoe_results ORDER BY timestamp DESC"
        ):
            qoe_results.append(
                {
                    "device_id": row["device_id"],
                    "result": json.loads(row["result_json"]),
                }
            )
        stations = [
            dict(row)
            for row in connection.execute(
                "SELECT station_id, name, latitude, longitude, azimuth, pci, band, notes FROM gnb_stations ORDER BY name ASC"
            )
        ]
    return {"devices": devices, "sessions": sessions, "qoe_results": qoe_results, "stations": stations}


def _filter_sessions(raw_sessions: list[dict[str, Any]], device_id: str | None, session_id: str | None) -> list[dict[str, Any]]:
    out = []
    for s in raw_sessions:
        if device_id and device_id != "ALL" and s["device_id"] != device_id:
            continue
        if session_id and session_id != "ALL" and str(s["session"].get("id")) != str(session_id):
            continue
        out.append(s)
    return out


@app.get("/api/analytics")
def get_analytics(device_id: str | None = None, session_id: str | None = None) -> dict[str, Any]:
    raw = get_statistics()
    devices_map = {d["device_id"]: d for d in raw["devices"]}

    sessions = _filter_sessions(raw["sessions"], device_id, session_id)
    qoe_list = [
        q for q in raw["qoe_results"] if not device_id or device_id == "ALL" or q["device_id"] == device_id
    ]

    rsrp_vals: list[float] = []
    sinr_vals: list[float] = []
    lat_vals: list[float] = []
    dl_vals: list[float] = []
    ul_vals: list[float] = []

    rsrp_grades = {"excellent": 0, "good": 0, "fair": 0, "poor": 0}
    network_counts: dict[str, int] = {}
    per_device: dict[str, dict[str, list[float]]] = {}

    for item in sessions:
        dev = item["device_id"]
        dev_bucket = per_device.setdefault(dev, {"rsrp": [], "sinr": [], "lat": [], "dl": [], "ul": [], "mos": []})
        for s in item["samples"]:
            net = str(s.get("networkType") or "Unknown")
            network_counts[net] = network_counts.get(net, 0) + 1

            r = _extract_rsrp(s)
            if r is not None:
                rsrp_vals.append(r)
                dev_bucket["rsrp"].append(r)
                if r >= -80:
                    rsrp_grades["excellent"] += 1
                elif r >= -90:
                    rsrp_grades["good"] += 1
                elif r >= -100:
                    rsrp_grades["fair"] += 1
                else:
                    rsrp_grades["poor"] += 1

            sn = _extract_sinr(s)
            if sn is not None:
                sinr_vals.append(sn)
                dev_bucket["sinr"].append(sn)

            lat = s.get("gatewayLatencyMs")
            if isinstance(lat, (int, float)) and lat > 0:
                lat_vals.append(float(lat))
                dev_bucket["lat"].append(float(lat))

            dl = s.get("iperfDlMbps")
            if isinstance(dl, (int, float)) and dl > 0:
                dl_vals.append(float(dl))
                dev_bucket["dl"].append(float(dl))

            ul = s.get("iperfUlMbps")
            if isinstance(ul, (int, float)) and ul > 0:
                ul_vals.append(float(ul))
                dev_bucket["ul"].append(float(ul))

    mos_vals: list[float] = []
    startup_vals: list[float] = []
    stall_total = 0
    for item in qoe_list:
        dev = item["device_id"]
        dev_bucket = per_device.setdefault(dev, {"rsrp": [], "sinr": [], "lat": [], "dl": [], "ul": [], "mos": []})
        res = item["result"]
        mos = res.get("estimatedMos") or res.get("subjectiveMos")
        if isinstance(mos, (int, float)) and mos > 0:
            mos_vals.append(float(mos))
            dev_bucket["mos"].append(float(mos))
        st = res.get("startupDelayMs")
        if isinstance(st, (int, float)) and st >= 0:
            startup_vals.append(float(st))
        stalls = res.get("stallCount")
        if isinstance(stalls, (int, float)) and stalls > 0:
            stall_total += int(stalls)

    device_comparison = []
    for dev_id, vals in per_device.items():
        meta = devices_map.get(dev_id, {})
        label = meta.get("node_name") or meta.get("device_model") or dev_id
        device_comparison.append(
            {
                "device_id": dev_id,
                "label": label,
                "rsrp_p50": _metric_summary(vals["rsrp"])["p50"],
                "sinr_p50": _metric_summary(vals["sinr"])["p50"],
                "lat_p50": _metric_summary(vals["lat"])["p50"],
                "dl_mean": _metric_summary(vals["dl"])["mean"],
                "ul_mean": _metric_summary(vals["ul"])["mean"],
                "mos_mean": _metric_summary(vals["mos"])["mean"],
            }
        )

    insights: list[dict[str, str]] = []
    rsrp_stats = _metric_summary(rsrp_vals)
    lat_stats = _metric_summary(lat_vals)
    dl_stats = _metric_summary(dl_vals)
    mos_stats = _metric_summary(mos_vals)

    total_graded = sum(rsrp_grades.values())
    if total_graded > 0:
        poor_pct = round((rsrp_grades["poor"] / total_graded) * 100, 1)
        if poor_pct > 20:
            insights.append(
                {
                    "level": "warn",
                    "title": f"Słaby poziom sygnału RSRP w {poor_pct}% próbek (< -100 dBm)",
                    "detail": "Wykryto strefy brzegowe komórki lub tłumienie wewnątrz budynku. Rozważ zmianę lokalizacji węzła lub weryfikację widoczności anteny gNodeB.",
                }
            )
        else:
            insights.append(
                {
                    "level": "ok",
                    "title": f"Stabilne pokrycie radiowe 5G (mediana RSRP: {rsrp_stats['p50']} dBm)",
                    "detail": f"{100 - poor_pct:.1f}% próbek mieści się w akceptowalnym zakresie 3GPP (>= -100 dBm).",
                }
            )

    if lat_stats["count"] > 0:
        if lat_stats["p95"] > 50:
            insights.append(
                {
                    "level": "warn",
                    "title": f"Podwyższone opóźnienie ogonowe (p95 Latency: {lat_stats['p95']} ms)",
                    "detail": "95. percentyl opóźnień przekracza 50 ms — możliwe buforowanie na styku RDMA/UPF lub interferencje radiowe (sprawdź SINR).",
                }
            )
        else:
            insights.append(
                {
                    "level": "ok",
                    "title": f"Niskie opóźnienia sieci prywatnej (p50: {lat_stats['p50']} ms, p95: {lat_stats['p95']} ms)",
                    "detail": "Parametry opóźnień spełniają wymagania dla usług czasu rzeczywistego w prywatnej sieci 5G.",
                }
            )

    if mos_stats["count"] > 0:
        if mos_stats["mean"] < 3.5 or stall_total > 0:
            insights.append(
                {
                    "level": "warn",
                    "title": f"Degradacja jakości wideo QoE (śr. MOS: {mos_stats['mean']}/5, zacięcia: {stall_total})",
                    "detail": "Wykryto zdarzenia buforowania podczas odtwarzania wideo. Porównaj wyniki na wykresie korelacji SINR vs MOS.",
                }
            )
        else:
            insights.append(
                {
                    "level": "ok",
                    "title": f"Wysoka jakość strumieniowania wideo QoE (śr. MOS: {mos_stats['mean']}/5)",
                    "detail": "Brak zacięć odtwarzania; przepustowość 5G zapewnia płynny odbiór strumienia.",
                }
            )

    if not insights:
        insights.append(
            {
                "level": "info",
                "title": "Oczekiwanie na dane pomiarowe",
                "detail": "Zsynchronizuj aplikację Android (/api/sync) lub zaimportuj plik CSV z pomiarami, aby uruchomić automatyczną analizę.",
            }
        )

    return {
        "kpis": {
            "rsrp": rsrp_stats,
            "sinr": _metric_summary(sinr_vals),
            "latency": lat_stats,
            "dl": dl_stats,
            "ul": _metric_summary(ul_vals),
            "mos": mos_stats,
            "startup": _metric_summary(startup_vals),
            "total_stalls": stall_total,
        },
        "cdf": {
            "latency": _compute_cdf(lat_vals),
            "dl": _compute_cdf(dl_vals),
        },
        "rsrp_grades": rsrp_grades,
        "network_counts": network_counts,
        "device_comparison": device_comparison,
        "insights": insights,
    }


def _summarize_single_session(item: dict[str, Any]) -> dict[str, Any]:
    samples = item["samples"]
    rsrps: list[float] = []
    sinrs: list[float] = []
    lats: list[float] = []
    dls: list[float] = []
    uls: list[float] = []
    handovers = 0
    no_carrier = 0
    prev_pci = None

    for s in samples:
        r = _extract_rsrp(s)
        if r is not None:
            rsrps.append(r)
            pci = str(s.get("pci") or "").strip()
            if pci:
                if prev_pci is not None and prev_pci != pci:
                    handovers += 1
                prev_pci = pci
        else:
            no_carrier += 1

        sn = _extract_sinr(s)
        if sn is not None:
            sinrs.append(sn)

        lat = s.get("gatewayLatencyMs")
        if isinstance(lat, (int, float)) and lat > 0:
            lats.append(float(lat))

        dl = s.get("iperfDlMbps")
        if isinstance(dl, (int, float)) and dl > 0:
            dls.append(float(dl))

        ul = s.get("iperfUlMbps")
        if isinstance(ul, (int, float)) and ul > 0:
            uls.append(float(ul))

    total = len(samples)
    return {
        "device_id": item["device_id"],
        "session_id": item["session"].get("id"),
        "session_name": item["session"].get("name") or "Sesja 5G",
        "sample_count": total,
        "handover_count": handovers,
        "no_carrier_pct": round((no_carrier / total) * 100, 1) if total else 0.0,
        "rsrp": _metric_summary(rsrps),
        "sinr": _metric_summary(sinrs),
        "latency": _metric_summary(lats),
        "dl": _metric_summary(dls),
        "ul": _metric_summary(uls),
    }


@app.get("/api/compare")
def compare_sessions(session_a: str, session_b: str) -> dict[str, Any]:
    raw = get_statistics()
    lookup = {f"{s['device_id']}::{s['session'].get('id')}": s for s in raw["sessions"]}
    if session_a not in lookup or session_b not in lookup:
        raise HTTPException(status_code=404, detail="One or both sessions not found")

    sum_a = _summarize_single_session(lookup[session_a])
    sum_b = _summarize_single_session(lookup[session_b])

    return {
        "a": sum_a,
        "b": sum_b,
        "deltas": {
            "rsrp_p50": round(sum_b["rsrp"]["p50"] - sum_a["rsrp"]["p50"], 2),
            "sinr_p50": round(sum_b["sinr"]["p50"] - sum_a["sinr"]["p50"], 2),
            "lat_p50": round(sum_b["latency"]["p50"] - sum_a["latency"]["p50"], 2),
            "lat_p95": round(sum_b["latency"]["p95"] - sum_a["latency"]["p95"], 2),
            "dl_mean": round(sum_b["dl"]["mean"] - sum_a["dl"]["mean"], 2),
            "ul_mean": round(sum_b["ul"]["mean"] - sum_a["ul"]["mean"], 2),
        },
    }


@app.get("/api/export/geojson")
def export_geojson(device_id: str | None = None, session_id: str | None = None) -> Response:
    raw = get_statistics()
    devices_map = {d["device_id"]: d for d in raw["devices"]}
    sessions = _filter_sessions(raw["sessions"], device_id, session_id)
    features: list[dict[str, Any]] = []

    for item in sessions:
        dev_id = item["device_id"]
        dev = devices_map.get(dev_id, {})
        s_id = item["session"].get("id")
        s_name = item["session"].get("name", "")
        route_coords: list[list[float]] = []
        prev_pci = None

        for s in item["samples"]:
            lat = s.get("latitude")
            lon = s.get("longitude")
            if isinstance(lat, (int, float)) and isinstance(lon, (int, float)) and (abs(lat) > 0.1 or abs(lon) > 0.1):
                coord = [float(lon), float(lat)]
                route_coords.append(coord)
                rsrp = _extract_rsrp(s)
                sinr = _extract_sinr(s)
                pci = str(s.get("pci") or "").strip()
                is_ho = False
                if rsrp is not None and pci:
                    if prev_pci is not None and prev_pci != pci:
                        is_ho = True
                    prev_pci = pci

                features.append(
                    {
                        "type": "Feature",
                        "geometry": {"type": "Point", "coordinates": coord},
                        "properties": {
                            "feature_type": "qos_sample",
                            "device_id": dev_id,
                            "node_name": dev.get("node_name", ""),
                            "session_id": s_id,
                            "session_name": s_name,
                            "timestamp": s.get("timestamp"),
                            "network_type": s.get("networkType", ""),
                            "pci": pci,
                            "handover": is_ho,
                            "rsrp_dbm": rsrp,
                            "sinr_db": sinr,
                            "latency_ms": s.get("gatewayLatencyMs", 0),
                            "dl_mbps": s.get("iperfDlMbps", 0),
                            "ul_mbps": s.get("iperfUlMbps", 0),
                        },
                    }
                )

        if len(route_coords) > 1:
            features.append(
                {
                    "type": "Feature",
                    "geometry": {"type": "LineString", "coordinates": route_coords},
                    "properties": {
                        "feature_type": "route",
                        "device_id": dev_id,
                        "node_name": dev.get("node_name", ""),
                        "session_id": s_id,
                        "session_name": s_name,
                        "point_count": len(route_coords),
                    },
                }
            )

    for item in raw["qoe_results"]:
        dev_id = item["device_id"]
        if device_id and device_id != "ALL" and dev_id != device_id:
            continue
        dev = devices_map.get(dev_id, {})
        r = item["result"]
        lat = r.get("latitude") or r.get("lat")
        lon = r.get("longitude") or r.get("lon") or r.get("lng")
        if isinstance(lat, (int, float)) and isinstance(lon, (int, float)) and (abs(lat) > 0.1 or abs(lon) > 0.1):
            features.append(
                {
                    "type": "Feature",
                    "geometry": {"type": "Point", "coordinates": [float(lon), float(lat)]},
                    "properties": {
                        "feature_type": "qoe_result",
                        "device_id": dev_id,
                        "node_name": dev.get("node_name", ""),
                        "timestamp": r.get("timestamp"),
                        "video_name": r.get("videoName", ""),
                        "resolution": r.get("videoResolution", ""),
                        "estimated_mos": r.get("estimatedMos"),
                        "subjective_mos": r.get("subjectiveMos"),
                        "startup_delay_ms": r.get("startupDelayMs"),
                        "stall_count": r.get("stallCount"),
                        "avg_bitrate_kbps": r.get("avgBitrateKbps"),
                    },
                }
            )

    geojson = {"type": "FeatureCollection", "features": features}
    return Response(
        content=json.dumps(geojson, ensure_ascii=False, indent=2),
        media_type="application/geo+json",
        headers={"Content-Disposition": 'attachment; filename="uiam_p5g_coverage.geojson"'},
    )


@app.get("/api/export/csv")
def export_centralized_csv(kind: str = "qos", device_id: str | None = None, session_id: str | None = None) -> Response:
    raw = get_statistics()
    devices_map = {d["device_id"]: d for d in raw["devices"]}
    buf = io.StringIO()
    writer = csv.writer(buf, delimiter=";")

    if kind == "qoe":
        writer.writerow(
            [
                "device_id",
                "node_name",
                "device_model",
                "modem_info",
                "timestamp",
                "latitude",
                "longitude",
                "videoName",
                "networkType",
                "videoResolution",
                "playbackMode",
                "streamMode",
                "subjectiveMos",
                "estimatedMos",
                "startupDelayMs",
                "stallCount",
                "avgBitrateKbps",
                "rsrp_dbm",
                "sinr_db",
            ]
        )
        for item in raw["qoe_results"]:
            if device_id and device_id != "ALL" and item["device_id"] != device_id:
                continue
            dev = devices_map.get(item["device_id"], {})
            r = item["result"]
            writer.writerow(
                [
                    item["device_id"],
                    dev.get("node_name", ""),
                    dev.get("device_model", ""),
                    dev.get("modem_info", ""),
                    r.get("timestamp", ""),
                    r.get("latitude", ""),
                    r.get("longitude", ""),
                    r.get("videoName", ""),
                    r.get("networkType", ""),
                    r.get("videoResolution", ""),
                    r.get("playbackMode", ""),
                    r.get("streamMode", ""),
                    r.get("subjectiveMos", ""),
                    r.get("estimatedMos", ""),
                    r.get("startupDelayMs", ""),
                    r.get("stallCount", ""),
                    r.get("avgBitrateKbps", ""),
                    r.get("rsrpDbm", ""),
                    r.get("sinrDb", ""),
                ]
            )
        filename = "uian_p5g_centralized_qoe.csv"
    else:
        writer.writerow(
            [
                "device_id",
                "node_name",
                "device_model",
                "os_version",
                "modem_info",
                "session_name",
                "timestamp",
                "networkType",
                "pci",
                "latitude",
                "longitude",
                "rsrp_dbm",
                "sinr_db",
                "latency_ms",
                "dl_mbps",
                "ul_mbps",
            ]
        )
        sessions = _filter_sessions(raw["sessions"], device_id, session_id)
        for item in sessions:
            dev = devices_map.get(item["device_id"], {})
            s_name = item["session"].get("name", "")
            for s in item["samples"]:
                writer.writerow(
                    [
                        item["device_id"],
                        dev.get("node_name", ""),
                        dev.get("device_model", ""),
                        dev.get("os_version", ""),
                        dev.get("modem_info", ""),
                        s_name,
                        s.get("timestamp", ""),
                        s.get("networkType", ""),
                        s.get("pci", ""),
                        s.get("latitude", ""),
                        s.get("longitude", ""),
                        _extract_rsrp(s) or "",
                        _extract_sinr(s) or "",
                        s.get("gatewayLatencyMs", ""),
                        s.get("iperfDlMbps", ""),
                        s.get("iperfUlMbps", ""),
                    ]
                )
        filename = "uian_p5g_centralized_qos.csv"

    return Response(
        content="\ufeff" + buf.getvalue(),
        media_type="text/csv; charset=utf-8",
        headers={"Content-Disposition": f'attachment; filename="{filename}"'},
    )
