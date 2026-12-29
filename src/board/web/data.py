"""Read-only queries behind the JSON API."""

from __future__ import annotations

from pathlib import Path
import sqlite3

from board.db import connect_ro

FRESH_WINDOW = 3600
# range -> (window seconds, bucket seconds). Averaging several polls per point hides the
# panel's 0.1 degree rounding steps and poll jitter, and keeps every range near 300 points.
RANGES = {"24h": (86400, 300), "7d": (604800, 1800), "30d": (2592000, 7200)}


def healthy(path: Path) -> bool:
    try:
        conn = connect_ro(path)
        try:
            conn.execute("SELECT 1 FROM readings LIMIT 1").fetchall()
        finally:
            conn.close()
    except sqlite3.Error:
        return False
    return True


def latest_rooms(path: Path, now: int) -> tuple[int | None, list[dict]]:
    conn = connect_ro(path)
    try:
        (newest,) = conn.execute("SELECT MAX(ts) FROM readings").fetchone()
        if newest is None:
            return None, []
        rows = conn.execute(
            "SELECT room_id, room, temperature, target, heating, MAX(ts)"
            " FROM readings WHERE ts >= ? GROUP BY room_id ORDER BY room_id",
            (newest - FRESH_WINDOW,),
        ).fetchall()
    finally:
        conn.close()
    rooms = [
        {
            "id": rid,
            "name": name,
            "temperature": temp,
            "target": target,
            "heating": None if heating is None else bool(heating),
            "ts": ts,
            "age": now - ts,
        }
        for rid, name, temp, target, heating, ts in rows
    ]
    return newest, rooms


def history(path: Path, room_id: int, range_key: str, now: int) -> dict | None:
    """Bucketed series; None when the room has never been seen."""
    window, b = RANGES[range_key]
    end = now // b * b
    start = end - window + b
    conn = connect_ro(path)
    try:
        latest = conn.execute(
            "SELECT room FROM readings WHERE room_id = ? ORDER BY ts DESC LIMIT 1",
            (room_id,),
        ).fetchone()
        if latest is None:
            return None
        rows = conn.execute(
            "SELECT ts / ?1, AVG(temperature), target, AVG(heating), MAX(ts)"
            " FROM readings WHERE room_id = ?2 AND ts >= ?3 AND ts < ?4"
            " GROUP BY ts / ?1",
            (b, room_id, start, end + b),
        ).fetchall()
    finally:
        conn.close()
    by_bucket = {k: (t, tg, h) for k, t, tg, h, _ in rows}
    ts_list, temps, targets, heats = [], [], [], []
    for bt in range(start, end + 1, b):
        ts_list.append(bt)
        t, tg, h = by_bucket.get(bt // b, (None, None, None))
        temps.append(None if t is None else round(t, 2))
        targets.append(tg)
        heats.append(None if h is None else round(h, 2))
    return {
        "room": room_id,
        "name": latest[0],
        "range": range_key,
        "bucket": b,
        "t": ts_list,
        "temperature": temps,
        "target": targets,
        "heating": heats,
    }
