"""SQLite storage shared by the collector (writer) and web (read-only reader)."""

from __future__ import annotations

from collections.abc import Iterable
from dataclasses import dataclass
import os
from pathlib import Path
import sqlite3

DEFAULT_DB_PATH = "/app/data/db/board.sqlite3"

SCHEMA = """
CREATE TABLE IF NOT EXISTS readings (
    ts          INTEGER NOT NULL,  -- server clock, UTC Unix seconds
    room_id     INTEGER NOT NULL,
    room        TEXT    NOT NULL,
    temperature REAL,              -- NULL when the panel sent none
    target      REAL,              -- NULL when missing
    heating     INTEGER,           -- 1 heating, 0 not heating, NULL unknown
    PRIMARY KEY (room_id, ts)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS readings_ts ON readings (ts);
"""


@dataclass(frozen=True, slots=True)
class Reading:
    room_id: int
    room: str
    temperature: float | None
    target: float | None
    heating: bool | None


def db_path() -> Path:
    return Path(os.environ.get("DB_PATH", DEFAULT_DB_PATH))


def connect_rw(path: Path) -> sqlite3.Connection:
    """Writer connection. Creates the file and schema if needed (idempotent)."""
    conn = sqlite3.connect(path)
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    conn.executescript(SCHEMA)
    return conn


def connect_ro(path: Path) -> sqlite3.Connection:
    """Reader connection. Fails if the file does not exist. Cannot write."""
    conn = sqlite3.connect(f"{path.resolve().as_uri()}?mode=ro", uri=True)
    conn.execute("PRAGMA query_only=ON")
    return conn


def insert_readings(conn: sqlite3.Connection, ts: int, readings: Iterable[Reading]) -> int:
    rows = [
        (
            ts,
            r.room_id,
            r.room,
            r.temperature,
            r.target,
            None if r.heating is None else int(r.heating),
        )
        for r in readings
    ]
    with conn:
        conn.executemany(
            "INSERT OR REPLACE INTO readings (ts, room_id, room, temperature, target, heating)"
            " VALUES (?, ?, ?, ?, ?, ?)",
            rows,
        )
    return len(rows)
