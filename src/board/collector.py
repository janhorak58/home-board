"""Collector: the only process that talks to the Danfoss panel. Writes SQLite."""

from __future__ import annotations

import argparse
from collections.abc import Callable
import getpass
import json
import logging
import math
import os
from pathlib import Path
import signal
import sqlite3
import sys
import threading
import time
from typing import Any, Protocol

from board._vendor import danfoss_api
from board._vendor.danfoss_api import (
    AppIdentity,
    DanfossLinkClient,
    DanfossLinkError,
    PeerNotAvailable,
)
from board.db import Reading, connect_rw, db_path, insert_readings

log = logging.getLogger("board.collector")

DEFAULT_IDENTITY_PATH = "/app/data/secrets/identity.json"
DEFAULT_POLL_INTERVAL = 60
MIN_POLL_INTERVAL = 20
RETRY_DELAY = 15
IDENTITY_WAIT = 30
ROOMS_URI = "/api/rooms"
DEFAULT_PAIR_NAME = "Heating dashboard"
PAIR_HINT = "docker compose run --rm home-board-collector pair"


class RoomSource(Protocol):
    def read_rooms(self) -> list[dict]: ...

    def close(self) -> None: ...


# --------------------------------------------------------------------- reader


class RoomsReader:
    """Read-only access to the panel: the single door to Danfoss for this app."""

    __slots__ = ("__client", "__identity")

    def __init__(self, identity: AppIdentity) -> None:
        self.__identity = identity
        self.__client: DanfossLinkClient | None = None

    def read_rooms(self) -> list[dict]:
        if self.__client is None:
            self.__client = DanfossLinkClient(self.__identity)
        try:
            raw = self.__client.get(ROOMS_URI)
            if not isinstance(raw, list):
                raise ValueError(f"{ROOMS_URI} returned {type(raw).__name__}, expected a list")
        except BaseException:
            self.close()
            raise
        return raw

    def close(self) -> None:
        client, self.__client = self.__client, None
        if client is not None:
            try:
                client.close()
            except Exception:  # noqa: BLE001 - closing a broken connection may fail
                pass


# -------------------------------------------------------------------- parsing


def _is_int(v: Any) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def _number(v: Any) -> float | None:
    if isinstance(v, bool) or not isinstance(v, (int, float)):
        return None
    f = float(v)
    return f if math.isfinite(f) else None


def parse_rooms(raw: list) -> list[Reading]:
    out: list[Reading] = []
    for item in raw:
        if not isinstance(item, dict) or not _is_int(item.get("id")):
            continue
        rid = item["id"]
        name = item.get("name")
        if not isinstance(name, str) or not name:
            name = f"Room {rid}"
        setpoint = item.get("setpoint")
        target = _number(setpoint.get("temperature")) if isinstance(setpoint, dict) else None
        state = item.get("regulationState")
        heating = None if state is None else state == "Heating"
        out.append(Reading(rid, name, _number(item.get("ambientTemperature")), target, heating))
    return out


# ----------------------------------------------------------------------- demo

_DEMO_ROOMS = (
    # id, name, day target, night target, phase offset (s)
    (0, "Living room", 21.0, 18.0, 0),
    (1, "Bedroom", 20.0, 17.0, 5400),
    (2, "Kitchen", 21.0, 18.0, 10800),
    (3, "Bathroom", 23.0, 20.0, 16200),
)


def _noise(ts: int, room_id: int) -> float:
    """Deterministic pseudo-noise in [-1, 1]."""
    x = math.sin(ts * 12.9898 + room_id * 78.233) * 43758.5453
    return (x - math.floor(x)) * 2 - 1


def demo_rooms_at(ts: int) -> list[dict]:
    """Fake panel answer at unix time ts, in the Danfoss JSON shape."""
    hour = ((ts + 3600) // 3600) % 24
    daytime = 6 <= hour < 22
    rooms = []
    for rid, name, day, night, phase in _DEMO_ROOMS:
        target = day if daytime else night
        temp: float | None = (
            target
            - 0.1
            + 0.7 * math.sin(2 * math.pi * (ts + phase) / 86400)
            + 0.5 * math.sin(2 * math.pi * (ts + phase) / 5400)
            + 0.1 * _noise(ts, rid)
        )
        if rid == 3 and (ts // 60) % 1009 == 0:
            temp = None
        heating = temp is not None and temp < target - 0.2
        rooms.append(
            {
                "id": rid,
                "name": name,
                "ambientTemperature": None if temp is None else round(temp, 1),
                "setpoint": {"temperature": target, "type": "Adjustable"},
                "regulationState": "Heating" if heating else "Idle",
                "state": "Normal",
            }
        )
    return rooms


class DemoSource:
    def read_rooms(self) -> list[dict]:
        return demo_rooms_at(int(time.time()))

    def close(self) -> None:
        pass


def backfill_demo(conn: sqlite3.Connection, interval: int, now: int | None = None) -> int:
    """Fill an empty readings table with 30 days of fake data, with two gaps."""
    if conn.execute("SELECT 1 FROM readings LIMIT 1").fetchone():
        return 0
    now = int(time.time()) if now is None else now
    gaps = ((now - 3 * 86400 - 6 * 3600, now - 3 * 86400), (now - 5 * 3600 - 1200, now - 5 * 3600))
    rows = []
    for ts in range(now - 30 * 86400, now, interval):
        if any(a <= ts < b for a, b in gaps):
            continue
        for r in parse_rooms(demo_rooms_at(ts)):
            rows.append(
                (ts, r.room_id, r.room, r.temperature, r.target, None if r.heating is None else int(r.heating))
            )
    with conn:
        conn.executemany(
            "INSERT OR REPLACE INTO readings (ts, room_id, room, temperature, target, heating)"
            " VALUES (?, ?, ?, ?, ?, ?)",
            rows,
        )
    log.info("Demo backfill: %d rows", len(rows))
    return len(rows)


# ----------------------------------------------------------------------- loop


def run_loop(
    source: RoomSource,
    conn: sqlite3.Connection,
    interval: float,
    *,
    sleep: Callable[[float], object] | None = None,
    clock: Callable[[], float] = time.monotonic,
    max_polls: int | None = None,
    stop: threading.Event | None = None,
) -> None:
    stop = stop or threading.Event()
    sleep = sleep or stop.wait
    polls = 0
    due = clock()
    while not stop.is_set():
        failed = True
        try:
            ts = int(time.time())  # server clock, never the panel's
            readings = parse_rooms(source.read_rooms())
            insert_readings(conn, ts, readings)
            log.info("Saved %d rooms", len(readings))
            failed = False
        except PeerNotAvailable:
            log.warning("Panel offline, retrying in %d s", RETRY_DELAY)
        except (DanfossLinkError, OSError, ValueError) as err:
            log.error("%s: %s", type(err).__name__, err)
        except Exception:
            log.exception("Unexpected error, retrying in %d s", RETRY_DELAY)
        if failed:
            source.close()
        polls += 1
        if max_polls is not None and polls >= max_polls:
            return
        if failed:
            sleep(RETRY_DELAY)
            due = clock()
        else:
            due += interval
            now = clock()
            if due <= now:  # fell behind (e.g. a long outage): do not burst
                due = now
            sleep(due - now)


# ------------------------------------------------------------------- commands


def parse_interval(value: str | None) -> int:
    raw = DEFAULT_POLL_INTERVAL if value in (None, "") else value
    try:
        n = int(raw)
    except ValueError:
        raise ValueError(f"POLL_INTERVAL must be an integer, got {raw!r}") from None
    if n < MIN_POLL_INTERVAL:
        raise ValueError(f"POLL_INTERVAL must be at least {MIN_POLL_INTERVAL} seconds, got {n}")
    return n


def identity_path() -> Path:
    return Path(os.environ.get("IDENTITY_PATH", DEFAULT_IDENTITY_PATH))


def load_identity(path: Path) -> AppIdentity:
    data = json.loads(path.read_text(encoding="utf-8"))
    if path.stat().st_mode & 0o077:
        log.warning("Identity file %s is accessible by other users; run chmod 600 on it", path)
    return AppIdentity.from_pem(data["cert_pem"], data["key_pem"], data["peer_id"])


def save_identity(path: Path, identity: AppIdentity) -> None:
    payload = json.dumps(
        {"cert_pem": identity.cert_pem, "key_pem": identity.key_pem, "peer_id": identity.peer_id}
    )
    tmp = path.with_name(f".{path.name}.{os.getpid()}.tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(payload)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise


_PAIR_ERRORS: tuple[tuple[type[Exception], str], ...] = (
    (
        danfoss_api.LanPairingNotSupported,
        "Code starts with 0000: that is a local pairing code, start remote pairing on the panel",
    ),
    (danfoss_api.PairingCodeExpired, "Pairing code expired, start pairing on the panel again"),
    (danfoss_api.WrongPairingCode, "Wrong pairing code"),
    (danfoss_api.PairingTimeout, "Pairing timed out, start pairing on the panel again"),
    (danfoss_api.InvalidPairingCode, "Invalid pairing code format"),
)


def cmd_pair(code: str | None, name: str, force: bool) -> int:
    path = identity_path()
    if path.exists() and not force:
        print(f"Identity already exists at {path}; use --force to replace it", file=sys.stderr)
        return 1
    if not code:
        code = getpass.getpass("Pairing code: ").strip()
    try:
        identity = danfoss_api.pair_with_code(code, name=name)
    except DanfossLinkError as err:
        msg = next((m for cls, m in _PAIR_ERRORS if isinstance(err, cls)), None)
        print(f"Pairing failed: {msg or type(err).__name__}", file=sys.stderr)
        return 1
    try:
        save_identity(path, identity)
    except OSError as err:
        print(f"Cannot save identity to {path}: {err.strerror or type(err).__name__}", file=sys.stderr)
        return 1
    print(f"Paired. Identity saved to {path} (mode 0600).")
    return 0


def cmd_run() -> int:
    try:
        interval = parse_interval(os.environ.get("POLL_INTERVAL"))
    except ValueError as err:
        print(f"Error: {err}", file=sys.stderr)
        return 2

    stop = threading.Event()
    for sig in (signal.SIGTERM, signal.SIGINT):
        signal.signal(sig, lambda *_: stop.set())

    # Created before pairing so the page can say "No data yet" instead of an error.
    try:
        conn = connect_rw(db_path())
    except sqlite3.Error as err:
        print(f"Error: cannot open database {db_path()}: {err}", file=sys.stderr)
        return 2
    try:
        return _run(conn, interval, stop)
    finally:
        conn.close()


def _run(conn: sqlite3.Connection, interval: int, stop: threading.Event) -> int:
    demo = os.environ.get("DEMO") == "1"
    source: RoomSource
    if demo:
        source = DemoSource()
        log.info("DEMO mode: fake data, no Danfoss contact")
    else:
        path = identity_path()
        warned = False
        while True:
            try:
                identity = load_identity(path)
                break
            except FileNotFoundError:
                # Not paired yet: wait instead of crash-looping, pick up the file once pairing writes it.
                if not warned:
                    log.warning("No identity at %s. Pair first: %s", path, PAIR_HINT)
                    warned = True
                if stop.wait(IDENTITY_WAIT):
                    return 0
            except (OSError, ValueError, KeyError, DanfossLinkError) as err:
                print(f"Error: cannot load identity {path}: {type(err).__name__}", file=sys.stderr)
                return 2
        source = RoomsReader(identity)

    try:
        if demo:
            backfill_demo(conn, interval)
        run_loop(source, conn, interval, stop=stop)
    finally:
        source.close()
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="board.collector")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("run", help="poll the panel and store readings")
    p = sub.add_parser("pair", help="pair with the panel and save the identity")
    p.add_argument("code", nargs="?", help="pairing code (prompted if omitted)")
    p.add_argument("--name", default=DEFAULT_PAIR_NAME)
    p.add_argument("--force", action="store_true", help="overwrite an existing identity")
    args = parser.parse_args(argv)

    logging.basicConfig(
        level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", stream=sys.stderr
    )
    if args.cmd == "pair":
        return cmd_pair(args.code, args.name, args.force)
    return cmd_run()


if __name__ == "__main__":
    sys.exit(main())
