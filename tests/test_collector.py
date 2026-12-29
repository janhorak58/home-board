import json
import logging
import sqlite3
import stat
import threading
import time

import pytest

from board import collector
from board._vendor import danfoss_api
from board._vendor.danfoss_api import CannotConnect, DanfossLinkClient, PeerNotAvailable
from board._vendor.danfoss_api.credentials import generate_certificate
from board.collector import RoomsReader, main, parse_rooms, run_loop
from board.db import connect_rw

PEER = "ab" * 20

SAMPLE = {
    "id": 0,
    "name": "Living room",
    "ambientTemperature": 20.6,
    "setpoint": {"temperature": 21.0, "type": "Adjustable"},
    "regulation": {},
    "regulationState": "Heating",
    "state": "Normal",
}


@pytest.fixture(scope="module")
def identity():
    cert, key = generate_certificate()
    return danfoss_api.AppIdentity.from_pem(cert, key, PEER)


def count(conn):
    return conn.execute("SELECT COUNT(*) FROM readings").fetchone()[0]


def test_only_get_api_rooms(monkeypatch, tmp_path, identity):
    calls = []

    def fake_request(self, method, uri, content=None):
        calls.append((method, uri, content))
        return [SAMPLE]

    monkeypatch.setattr(DanfossLinkClient, "request", fake_request)
    monkeypatch.setattr(DanfossLinkClient, "connect", lambda self: None)
    monkeypatch.setattr(DanfossLinkClient, "close", lambda self: None)
    conn = connect_rw(tmp_path / "db.sqlite3")
    reader = RoomsReader(identity)
    ticks = iter(range(1_000, 1_100))
    monkeypatch.setattr(collector.time, "time", lambda: next(ticks))
    run_loop(reader, conn, 60, sleep=lambda s: None, max_polls=3)
    assert calls == [("GET", "/api/rooms", None)] * 3
    assert count(conn) == 3
    for name in ("get", "patch", "put", "request"):
        assert not hasattr(reader, name)
    assert [n for n in dir(reader) if not n.startswith("_")] == ["close", "read_rooms"]


def test_parse_sample():
    [r] = parse_rooms([SAMPLE])
    assert (r.room_id, r.room, r.temperature, r.target, r.heating) == (0, "Living room", 20.6, 21.0, True)


def test_parse_edges():
    raw = [
        {"id": 1, "name": "A", "ambientTemperature": None, "regulationState": "Deadband"},
        {"id": 2, "setpoint": "x", "regulationState": "Idle", "ambientTemperature": 19},
        {"id": 3, "name": "C"},
        {"name": "no id"},
        {"id": True, "name": "bool"},
        "junk",
    ]
    r1, r2, r3 = parse_rooms(raw)
    assert (r1.temperature, r1.target, r1.heating) == (None, None, False)
    assert (r2.room, r2.temperature, r2.target, r2.heating) == ("Room 2", 19.0, None, False)
    assert r3.heating is None


class Flaky:
    def __init__(self, outcomes):
        self.outcomes = list(outcomes)
        self.closed = 0

    def read_rooms(self):
        o = self.outcomes.pop(0)
        if isinstance(o, Exception):
            raise o
        return o

    def close(self):
        self.closed += 1


def test_failures_do_not_stop_loop(tmp_path, caplog):
    conn = connect_rw(tmp_path / "db.sqlite3")
    src = Flaky([PeerNotAvailable("off"), CannotConnect("nope"), RuntimeError("boom"), [SAMPLE]])
    sleeps = []
    with caplog.at_level(logging.INFO):
        run_loop(src, conn, 60, sleep=sleeps.append, max_polls=4)
    assert sleeps[:3] == [15, 15, 15]
    assert count(conn) == 1
    assert src.closed == 3
    assert "Panel offline, retrying in 15 s" in caplog.text
    assert "CannotConnect: nope" in caplog.text


def test_polls_scheduled_on_interval(tmp_path):
    conn = connect_rw(tmp_path / "db.sqlite3")
    now = [100.0]
    sleeps = []

    def sleep(s):
        sleeps.append(s)
        now[0] += s

    run_loop(Flaky([[SAMPLE]] * 3), conn, 60, sleep=sleep, clock=lambda: now[0], max_polls=3)
    assert sleeps == [60, 60]


def test_stop_event_ends_loop(tmp_path):
    conn = connect_rw(tmp_path / "db.sqlite3")
    stop = threading.Event()
    stop.set()
    src = Flaky([])
    run_loop(src, conn, 60, stop=stop)
    assert count(conn) == 0


def test_poll_interval_19_refused(monkeypatch, capsys):
    monkeypatch.setenv("POLL_INTERVAL", "19")
    assert main(["run"]) == 2
    assert "at least 20" in capsys.readouterr().err


def test_run_without_identity_waits(monkeypatch, tmp_path, caplog):
    class StopOnWait(threading.Event):
        def wait(self, timeout=None):  # simulates SIGTERM while waiting for pairing
            return True

    monkeypatch.delenv("DEMO", raising=False)
    monkeypatch.setenv("IDENTITY_PATH", str(tmp_path / "none.json"))
    monkeypatch.setenv("DB_PATH", str(tmp_path / "board.sqlite3"))
    monkeypatch.setattr(collector.threading, "Event", StopOnWait)
    monkeypatch.setattr(collector.signal, "signal", lambda *_: None)
    with caplog.at_level(logging.WARNING):
        assert main(["run"]) == 0
    assert "pair" in caplog.text
    # The web side can already open it and show "No data yet".
    assert count(sqlite3.connect(tmp_path / "board.sqlite3")) == 0


def test_pair(monkeypatch, tmp_path, identity, capsys, caplog):
    path = tmp_path / "identity.json"
    monkeypatch.setenv("IDENTITY_PATH", str(path))
    seen = []
    monkeypatch.setattr(
        danfoss_api, "pair_with_code", lambda code, name: seen.append((code, name)) or identity
    )
    with caplog.at_level(logging.DEBUG):
        assert main(["pair", "123456789012"]) == 0
    assert seen == [("123456789012", "Heating dashboard")]
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    saved = json.loads(path.read_text())
    assert saved["peer_id"] == identity.peer_id
    assert collector.load_identity(path).peer_id == identity.peer_id
    out = capsys.readouterr()
    assert "123456789012" not in out.out + out.err + caplog.text
    assert out.out.strip() == f"Paired. Identity saved to {path} (mode 0600)."

    assert main(["pair", "123456789012"]) == 1
    assert len(seen) == 1
    assert main(["pair", "123456789012", "--force", "--name", "X"]) == 0
    assert seen[-1] == ("123456789012", "X")
    assert [p.name for p in tmp_path.iterdir()] == ["identity.json"]


def test_pair_error_message(monkeypatch, tmp_path, capsys):
    monkeypatch.setenv("IDENTITY_PATH", str(tmp_path / "i.json"))

    def boom(code, name):
        raise danfoss_api.LanPairingNotSupported("x")

    monkeypatch.setattr(danfoss_api, "pair_with_code", boom)
    assert main(["pair", "000012345678"]) == 1
    assert "local pairing code" in capsys.readouterr().err
    assert not (tmp_path / "i.json").exists()


def test_demo_backfill(tmp_path):
    conn = connect_rw(tmp_path / "db.sqlite3")
    now = int(time.time())
    t0 = time.perf_counter()
    n = collector.backfill_demo(conn, 60, now=now)
    assert time.perf_counter() - t0 < 5
    assert n == count(conn) > 150_000
    names = {r[0] for r in conn.execute("SELECT DISTINCT room FROM readings")}
    assert names == {"Living room", "Bedroom", "Kitchen", "Bathroom"}
    tss = [r[0] for r in conn.execute("SELECT DISTINCT ts FROM readings ORDER BY ts")]
    gaps = sorted(b - a for a, b in zip(tss, tss[1:]) if b - a > 60)
    assert gaps == [1260, 6 * 3600 + 60]
    assert collector.backfill_demo(conn, 60, now=now) == 0
