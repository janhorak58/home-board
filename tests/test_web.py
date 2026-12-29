from __future__ import annotations

import re

from argon2 import PasswordHasher
from fastapi.testclient import TestClient
import pytest

from board.db import Reading, connect_rw, insert_readings
from board.web.app import create_app
from board.web.auth import ConfigError, Settings

PASSWORD = "correct horse battery"
HASH = PasswordHasher().hash(PASSWORD)
SECRET = "s" * 40
NOW = 1_800_000_000  # multiple of 7200 -> aligned with every bucket size


class Clock:
    def __init__(self, t: float = NOW + 100) -> None:
        self.t = t

    def __call__(self) -> float:
        return self.t


def seed(path):
    conn = connect_rw(path)
    # room 1: every 60 s for the last 30 min, then a gap, then older rows
    for i in range(30):
        ts = NOW - 1800 + 60 * i  # five rows per 300 s bucket
        insert_readings(conn, ts, [Reading(1, "Living", 20.0 + i / 10, 21.0, i % 2 == 0)])
    insert_readings(conn, NOW + 30, [Reading(1, "Living room", 22.0, 23.0, True)])
    insert_readings(conn, NOW + 50, [Reading(1, "Living room", 23.0, 24.0, False)])
    insert_readings(conn, NOW + 60, [Reading(2, "Bedroom", None, None, None)])
    # room 3 is stale (> 1 h older than newest)
    insert_readings(conn, NOW - 7200, [Reading(3, "Old", 18.0, 18.0, False)])
    conn.close()


@pytest.fixture
def clock():
    return Clock()


@pytest.fixture
def settings(tmp_path, clock):
    db = tmp_path / "board.sqlite3"
    seed(db)
    return Settings(
        password_hash=HASH, session_secret=SECRET, db_path=db, timezone="Europe/Warsaw", clock=clock
    )


@pytest.fixture
def client(settings):
    return TestClient(create_app(settings), base_url="https://testserver")


def login(c, password=PASSWORD, **kw):
    return c.post("/login", data={"password": password}, follow_redirects=False, **kw)


def test_config_validation(tmp_path):
    ok = dict(password_hash=HASH, session_secret=SECRET, db_path=tmp_path / "x")
    create_app(Settings(**ok))
    for bad in (
        dict(ok, password_hash=""),
        dict(ok, password_hash="$argon2id$mangled"),
        dict(ok, password_hash="plain"),
        dict(ok, session_secret=""),
        dict(ok, session_secret="short"),
    ):
        with pytest.raises(ConfigError):
            create_app(Settings(**bad))


def test_cli_serve_refuses_bad_config(monkeypatch):
    from board.web.__main__ import main

    monkeypatch.delenv("DASHBOARD_PASSWORD_HASH", raising=False)
    monkeypatch.setenv("SESSION_SECRET", SECRET)
    assert main(["serve"]) == 2
    monkeypatch.setenv("DASHBOARD_PASSWORD_HASH", HASH)
    monkeypatch.setenv("SESSION_SECRET", "short")
    assert main(["serve"]) == 2


def test_unauthenticated(client):
    r = client.get("/", follow_redirects=False)
    assert r.status_code in (302, 303)
    assert r.headers["location"] == "login"
    assert client.get("/api/rooms").status_code == 401
    assert client.get("/api/history?room=1&range=24h").status_code == 401
    assert client.get("/api/history").status_code == 401
    assert client.get("/static/app.js").status_code == 401
    assert client.get("/static/uPlot.iife.min.js").status_code == 401
    assert client.post("/logout").status_code == 401
    assert client.get("/healthz").text == "ok"
    assert client.get("/static/base.css").status_code == 200
    assert client.get("/robots.txt").text == "User-agent: *\nDisallow: /"
    assert client.get("/docs").status_code == 404
    assert client.get("/openapi.json").status_code == 404


def test_login_flow(client):
    page = client.get("/login")
    assert page.status_code == 200
    low = page.text.lower()
    assert "<title>board</title>" in low
    assert "heating" not in low and "temperature" not in low and "danfoss" not in low

    r = login(client)
    assert r.status_code == 303
    assert r.headers["location"] == "./"
    cookie = r.headers["set-cookie"]
    assert "board_session=" in cookie
    for attr in ("HttpOnly", "Secure", "SameSite=lax", "Max-Age=2592000", "Path=/"):
        assert attr.lower() in cookie.lower()

    assert client.get("/").status_code == 200
    assert client.get("/static/app.js").status_code == 200
    assert "javascript" in client.get("/static/app.js").headers["content-type"]
    assert client.get("/static/index.html").status_code == 404
    # A CDN must neither store the files nor pair a new page with an old script.
    assert client.get("/static/app.js").headers["cache-control"] == "private, no-cache"
    links = re.findall(r'"(static/[^"]+)"', client.get("/").text)
    assert any(link.startswith("static/app.js?v=") for link in links)
    for link in links:
        assert re.search(r"\?v=[0-9a-f]{12}$", link)
        assert client.get("/" + link).status_code == 200

    api = client.get("/api/rooms")
    assert api.status_code == 200
    assert api.headers["cache-control"] == "no-store"
    body = api.json()
    assert body["now"] == NOW + 100
    assert body["timezone"] == "Europe/Warsaw"
    assert body["last_update"] == NOW + 60
    assert body["rooms"] == [
        {"id": 1, "name": "Living room", "temperature": 23.0, "target": 24.0,
         "heating": False, "ts": NOW + 50, "age": 50},
        {"id": 2, "name": "Bedroom", "temperature": None, "target": None,
         "heating": None, "ts": NOW + 60, "age": 40},
    ]

    out = client.post("/logout", follow_redirects=False)
    assert out.status_code == 303
    assert out.headers["location"] == "login"
    assert "max-age=0" in out.headers["set-cookie"].lower()
    assert client.get("/api/rooms").status_code == 401


def test_session_invalidation(settings, client):
    login(client)
    token = client.cookies.get("board_session")
    assert token

    other = Settings(**{**{f: getattr(settings, f) for f in settings.__slots__},
                        "password_hash": PasswordHasher().hash("another password!!")})
    c2 = TestClient(create_app(other), base_url="https://testserver")
    c2.cookies.set("board_session", token)
    assert c2.get("/api/rooms").status_code == 401

    c3 = TestClient(create_app(settings), base_url="https://testserver")
    c3.cookies.set("board_session", token[:-2] + ("aa" if token[-2:] != "aa" else "bb"))
    assert c3.get("/api/rooms").status_code == 401
    c3.cookies.set("board_session", token)
    assert c3.get("/api/rooms").status_code == 200


def test_session_expiry(settings, client, clock):
    login(client)
    clock.t += 30 * 86400 - 10
    assert client.get("/api/rooms").status_code == 200
    clock.t += 20
    assert client.get("/api/rooms").status_code == 401


def test_rate_limit(client, clock):
    for _ in range(5):
        r = login(client, "wrong")
        assert r.status_code == 401
        assert "password" in r.text.lower()
    assert login(client, PASSWORD).status_code == 429  # correct one is not even checked
    assert login(client, "wrong").status_code == 429
    clock.t += 15 * 60 - 1
    assert login(client, PASSWORD).status_code == 429
    clock.t += 2
    assert login(client, PASSWORD).status_code == 303


def test_rate_limit_resets_on_success_and_expires(client, clock):
    for _ in range(4):
        login(client, "wrong")
    assert login(client).status_code == 303
    for _ in range(4):
        login(client, "wrong")
    clock.t += 16 * 60  # old failures expire
    assert login(client, "wrong").status_code == 401
    assert login(client).status_code == 303


@pytest.mark.parametrize("path", ["/", "/api/rooms", "/api/history", "/healthz", "/nonexistent", "/logout"])
@pytest.mark.parametrize("method", ["POST", "PUT", "PATCH", "DELETE"])
def test_method_guard(client, path, method):
    if method == "POST" and path == "/logout":
        pytest.skip("allowed")
    assert client.request(method, path).status_code == 405


def test_method_guard_login_and_logout(client):
    assert client.put("/login").status_code == 405
    assert client.delete("/login").status_code == 405
    assert client.get("/logout").status_code == 405


def test_security_headers(client):
    login(client)
    for path in ("/login", "/api/rooms", "/healthz", "/", "/nope", "/static/base.css"):
        r = client.get(path)
        assert r.headers["x-robots-tag"] == "noindex, nofollow", path
        assert r.headers["x-content-type-options"] == "nosniff"
        assert r.headers["referrer-policy"] == "no-referrer"
        assert "default-src 'self'" in r.headers["content-security-policy"]
    assert client.post("/x").headers["x-robots-tag"] == "noindex, nofollow"


def test_history(client):
    login(client)
    r = client.get("/api/history?room=1&range=24h")
    assert r.status_code == 200
    h = r.json()
    assert h["room"] == 1 and h["name"] == "Living room" and h["range"] == "24h"
    assert h["bucket"] == 300
    end = (NOW + 100) // 300 * 300
    assert len(h["t"]) == 288
    assert h["t"][-1] == end and h["t"][0] == end - 86400 + 300
    assert all(b - a == 300 for a, b in zip(h["t"], h["t"][1:]))
    # rows 0-4 and 5-9 average into two buckets, heating is the share of "on" polls
    i = h["t"].index(NOW - 1800)
    assert h["temperature"][i] == 20.2 and h["heating"][i] == 0.6
    assert h["temperature"][i + 1] == 20.7 and h["heating"][i + 1] == 0.4
    assert h["target"][i] == 21.0
    # NOW+30 and NOW+50 share bucket NOW: average temp, latest target, heating share
    j = h["t"].index(NOW)
    assert h["temperature"][j] == 22.5
    assert h["target"][j] == 24.0
    assert h["heating"][j] == 0.5
    # gaps stay null
    k = h["t"].index(NOW - 1800 - 600)
    assert h["temperature"][k] is None and h["target"][k] is None and h["heating"][k] is None

    assert len(client.get("/api/history?room=1&range=7d").json()["t"]) == 336
    # 30d: bucket 7200 aggregates the 30 rows of the half hour before NOW
    h30 = client.get("/api/history?room=1&range=30d").json()
    assert len(h30["t"]) == 360
    m = h30["t"].index(NOW - 7200)
    assert h30["temperature"][m] == round(sum(20.0 + i / 10 for i in range(30)) / 30, 2)
    assert h30["heating"][m] == 0.5
    # room with null readings gives all-null series
    h2 = client.get("/api/history?room=2").json()
    assert set(h2["temperature"]) == {None} and h2["name"] == "Bedroom"


def test_history_errors(client):
    login(client)
    assert client.get("/api/history?room=1&range=1y").status_code == 400
    assert client.get("/api/history?room=99&range=24h").status_code == 404
    assert client.get("/api/history?room=abc&range=24h").status_code in (400, 422)
    assert client.get("/api/history?range=24h").status_code in (400, 422)
    # stale room is known, just empty in the window
    assert client.get("/api/history?room=3&range=24h").status_code == 200


def test_missing_db(settings, tmp_path):
    settings.db_path = tmp_path / "nope.sqlite3"
    c = TestClient(create_app(settings), base_url="https://testserver")
    login(c)
    assert c.get("/api/rooms").status_code == 503
    assert c.get("/api/history?room=1").status_code == 503
    assert c.get("/healthz").status_code == 503
    assert c.get("/healthz").text == "not ok"


def test_cookie_path_prefix(client):
    r = login(client, headers={"X-Forwarded-Prefix": "/board/"})
    assert "path=/board;" in r.headers["set-cookie"].lower()
    client.cookies.clear()
    r = login(client, headers={"X-Forwarded-Prefix": "/b;evil"})
    assert "path=/;" in r.headers["set-cookie"].lower()
    r = login(client, headers={"X-Forwarded-Prefix": "evil"})
    assert "path=/;" in r.headers["set-cookie"].lower()
