"""FastAPI app: login, dashboard page and read-only JSON API."""

from __future__ import annotations

import hashlib
from html import escape
import mimetypes
import re
import sqlite3
from typing import Annotated

from fastapi import FastAPI, Form, Query, Request
from fastapi.responses import FileResponse, JSONResponse, PlainTextResponse, Response
from starlette.responses import RedirectResponse

from board.web import data
from board.web.auth import (
    COOKIE_NAME,
    SESSION_MAX_AGE,
    LoginLimiter,
    Sessions,
    Settings,
    cookie_path,
    verify_password,
)
from board.web.static_dir import STATIC_DIR

SECURITY_HEADERS = {
    "X-Robots-Tag": "noindex, nofollow",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Content-Security-Policy": (
        "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; "
        "frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
    ),
}
LOGIN_POST_PATHS = {"/login", "/logout"}
PUBLIC_STATIC = {"base.css"}


def _page(name: str) -> str:
    """HTML page whose static links carry a content hash, so no cache can pair it with old files."""

    def versioned(m: re.Match[str]) -> str:
        digest = hashlib.sha256((STATIC_DIR / m[1]).read_bytes()).hexdigest()[:12]
        return f'"static/{m[1]}?v={digest}"'

    return re.sub(r'"static/([^"?]+)"', versioned, (STATIC_DIR / name).read_text())


def create_app(settings: Settings) -> FastAPI:
    settings.validate()
    sessions = Sessions(settings)
    limiter = LoginLimiter(settings.clock)
    login_html = _page("login.html")
    index_html = _page("index.html")

    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)

    @app.middleware("http")
    async def guard(request: Request, call_next):
        method = request.method
        if method not in ("GET", "HEAD") and not (
            method == "POST" and request.url.path in LOGIN_POST_PATHS
        ):
            response: Response = PlainTextResponse(
                "Method Not Allowed", status_code=405, headers={"Allow": "GET, HEAD"}
            )
        else:
            response = await call_next(request)
        for k, v in SECURITY_HEADERS.items():
            response.headers[k] = v
        return response

    def authed(request: Request) -> bool:
        return sessions.valid(request.cookies.get(COOKIE_NAME))

    def unauthorized() -> JSONResponse:
        return JSONResponse(
            {"error": "unauthorized"}, status_code=401, headers={"Cache-Control": "no-store"}
        )

    def json_ok(payload: dict) -> JSONResponse:
        return JSONResponse(payload, headers={"Cache-Control": "no-store"})

    def unavailable() -> JSONResponse:
        return JSONResponse(
            {"error": "unavailable"}, status_code=503, headers={"Cache-Control": "no-store"}
        )

    def login_page(status: int = 200, error: str = "") -> Response:
        body = login_html.replace("{{error}}", escape(error))
        return Response(
            body, status_code=status, media_type="text/html", headers={"Cache-Control": "no-store"}
        )

    @app.get("/login")
    def login_form() -> Response:
        return login_page()

    @app.post("/login")
    def login(request: Request, password: Annotated[str, Form()] = "") -> Response:
        ip = request.client.host if request.client else "unknown"
        if limiter.locked(ip):
            return login_page(429, "Too many attempts. Try again later.")
        if not verify_password(settings.password_hash, password):
            limiter.failure(ip)
            return login_page(401, "Wrong password.")
        limiter.success(ip)
        response = RedirectResponse("./", status_code=303)
        response.set_cookie(
            COOKIE_NAME,
            sessions.issue(),
            max_age=SESSION_MAX_AGE,
            path=cookie_path(request.headers.get("x-forwarded-prefix")),
            secure=True,
            httponly=True,
            samesite="lax",
        )
        return response

    @app.post("/logout")
    def logout(request: Request) -> Response:
        if not authed(request):
            return Response("Unauthorized", status_code=401)
        response = RedirectResponse("login", status_code=303)
        response.delete_cookie(
            COOKIE_NAME,
            path=cookie_path(request.headers.get("x-forwarded-prefix")),
            secure=True,
            httponly=True,
            samesite="lax",
        )
        return response

    @app.get("/")
    def index(request: Request) -> Response:
        if not authed(request):
            return RedirectResponse("login", status_code=303)
        return Response(index_html, media_type="text/html", headers={"Cache-Control": "no-store"})

    @app.get("/api/rooms")
    def api_rooms(request: Request) -> Response:
        if not authed(request):
            return unauthorized()
        now = int(settings.clock())
        try:
            newest, rooms = data.latest_rooms(settings.db_path, now)
        except sqlite3.Error:
            return unavailable()
        return json_ok(
            {"now": now, "timezone": settings.timezone, "last_update": newest, "rooms": rooms}
        )

    @app.get("/api/history")
    def api_history(
        request: Request, room: str = "", range: Annotated[str, Query()] = "24h"
    ) -> Response:
        # Params are parsed by hand so that an anonymous request gets 401, never a 422.
        if not authed(request):
            return unauthorized()
        if range not in data.RANGES:
            return JSONResponse({"error": "bad range"}, status_code=400)
        if not room.isascii() or not room.isdigit() or len(room) > 9:
            return JSONResponse({"error": "bad room"}, status_code=400)
        try:
            result = data.history(settings.db_path, int(room), range, int(settings.clock()))
        except sqlite3.Error:
            return unavailable()
        if result is None:
            return JSONResponse({"error": "unknown room"}, status_code=404)
        return json_ok(result)

    @app.get("/healthz")
    def healthz() -> Response:
        if data.healthy(settings.db_path):
            return PlainTextResponse("ok", headers={"Cache-Control": "no-store"})
        return PlainTextResponse("not ok", status_code=503, headers={"Cache-Control": "no-store"})

    @app.get("/robots.txt")
    def robots() -> Response:
        return PlainTextResponse("User-agent: *\nDisallow: /")

    @app.get("/static/{name}")
    def static(request: Request, name: str) -> Response:
        if name not in PUBLIC_STATIC and not authed(request):
            return Response("Unauthorized", status_code=401)
        path = STATIC_DIR / name
        if name.startswith(".") or name.endswith(".html") or not path.is_file():
            return Response("Not Found", status_code=404)
        media = mimetypes.guess_type(name)[0] or "application/octet-stream"
        # "private": a CDN in front would otherwise store these and serve them without a login.
        return FileResponse(
            path, media_type=media, headers={"Cache-Control": "private, no-cache"}
        )

    return app


_app: FastAPI | None = None


def __getattr__(name: str):
    """Lazy `app` so importing the module never builds (or runs) an unconfigured app."""
    global _app
    if name == "app":
        if _app is None:
            _app = create_app(Settings.from_env())
        return _app
    raise AttributeError(name)
