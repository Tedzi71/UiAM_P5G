import hmac
import json
import os
import sqlite3
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Iterator

from fastapi import Depends, FastAPI, HTTPException
from fastapi.responses import FileResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, Field

DATA_DIR = Path(os.environ.get("P5G_STATS_DATA_DIR", "/app/data"))
DATABASE_PATH = DATA_DIR / "statistics.db"
API_TOKEN = os.environ.get("P5G_STATS_API_TOKEN", "")
APP_DIR = Path(__file__).parent

app = FastAPI(title="UiAM P5G Statistics Server", version="1.0.0")
bearer_scheme = HTTPBearer(auto_error=False)


class SessionData(BaseModel):
    session: dict[str, Any]
    samples: list[dict[str, Any]] = Field(default_factory=list)


class SyncData(BaseModel):
    device_id: str = Field(min_length=1, max_length=128)
    sessions: list[SessionData] = Field(default_factory=list)
    qoe_results: list[dict[str, Any]] = Field(default_factory=list)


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
        connection.execute("PRAGMA journal_mode = WAL")
        connection.executescript(
            """
            CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                last_sync INTEGER NOT NULL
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
            """
        )


def require_token(
    credentials: HTTPAuthorizationCredentials | None = Depends(bearer_scheme),
) -> None:
    if not API_TOKEN:
        raise HTTPException(status_code=503, detail="Server API token is not configured")
    if credentials is None or credentials.scheme.lower() != "bearer":
        raise HTTPException(status_code=401, detail="Bearer token required")
    if not hmac.compare_digest(credentials.credentials, API_TOKEN):
        raise HTTPException(status_code=401, detail="Invalid API token")


@app.on_event("startup")
def startup() -> None:
    initialize_database()


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok"}


@app.get("/")
def dashboard() -> FileResponse:
    return FileResponse(APP_DIR / "index.html")


@app.post("/api/sync", dependencies=[Depends(require_token)])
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
        connection.execute(
            """
            INSERT INTO devices (device_id, last_sync) VALUES (?, strftime('%s', 'now') * 1000)
            ON CONFLICT(device_id) DO UPDATE SET last_sync = excluded.last_sync
            """,
            (payload.device_id,),
        )

    return {
        "status": "ok",
        "sessions": len(session_rows),
        "samples": sample_count,
        "qoe_results": len(qoe_rows),
    }


@app.get("/api/stats", dependencies=[Depends(require_token)])
def get_statistics() -> dict[str, list[dict[str, Any]]]:
    with get_connection() as connection:
        devices = [
            dict(row)
            for row in connection.execute(
                "SELECT device_id, last_sync FROM devices ORDER BY last_sync DESC"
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
    return {"devices": devices, "sessions": sessions, "qoe_results": qoe_results}
