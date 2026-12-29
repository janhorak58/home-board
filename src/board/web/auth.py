"""Settings, signed-cookie session and login rate limit."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, field
import hashlib
import os
from pathlib import Path
import re
import threading
import time

from argon2 import PasswordHasher, extract_parameters
from argon2.exceptions import InvalidHashError, VerificationError
from itsdangerous import BadData, TimestampSigner, URLSafeTimedSerializer

from board.db import db_path

SESSION_MAX_AGE = 30 * 24 * 3600
COOKIE_NAME = "board_session"
DEFAULT_FORWARDED_ALLOW_IPS = "127.0.0.1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16"

HASH_ERROR = "DASHBOARD_PASSWORD_HASH missing or mangled; in .env wrap it in single quotes"
SECRET_ERROR = "SESSION_SECRET missing or shorter than 32 characters"


class ConfigError(Exception):
    pass


@dataclass(slots=True)
class Settings:
    password_hash: str
    session_secret: str
    db_path: Path = field(default_factory=db_path)
    timezone: str = "Europe/Warsaw"
    clock: Callable[[], float] = time.time

    @classmethod
    def from_env(cls) -> Settings:
        env = os.environ
        return cls(
            password_hash=env.get("DASHBOARD_PASSWORD_HASH", ""),
            session_secret=env.get("SESSION_SECRET", ""),
            db_path=db_path(),
            timezone=env.get("DISPLAY_TIMEZONE") or "Europe/Warsaw",
        )

    def validate(self) -> None:
        try:
            extract_parameters(self.password_hash)
        except (InvalidHashError, ValueError):
            raise ConfigError(HASH_ERROR) from None
        if len(self.session_secret) < 32:
            raise ConfigError(SECRET_ERROR)


class _ClockSigner(TimestampSigner):
    clock: Callable[[], float] = time.time

    def get_timestamp(self) -> int:
        return int(self.clock())


class Sessions:
    def __init__(self, settings: Settings) -> None:
        self._fingerprint = hashlib.sha256(settings.password_hash.encode()).hexdigest()[:16]
        signer = type("Signer", (_ClockSigner,), {"clock": staticmethod(settings.clock)})
        self._ser = URLSafeTimedSerializer(
            settings.session_secret, salt="board-session", signer=signer
        )

    def issue(self) -> str:
        return self._ser.dumps({"v": self._fingerprint})

    def valid(self, token: str | None) -> bool:
        if not token:
            return False
        try:
            data = self._ser.loads(token, max_age=SESSION_MAX_AGE)
        except BadData:
            return False
        return isinstance(data, dict) and data.get("v") == self._fingerprint


_hasher = PasswordHasher()


def verify_password(password_hash: str, password: str) -> bool:
    try:
        return _hasher.verify(password_hash, password)
    except (VerificationError, InvalidHashError):
        return False


_PREFIX_RE = re.compile(r"^/[A-Za-z0-9._/-]*$")


def cookie_path(forwarded_prefix: str | None) -> str:
    if forwarded_prefix and _PREFIX_RE.match(forwarded_prefix):
        return forwarded_prefix.rstrip("/") or "/"
    return "/"


class LoginLimiter:
    """Per-IP lockout: MAX_FAILS wrong passwords lock the IP for LOCK_SECONDS."""

    MAX_FAILS = 5
    LOCK_SECONDS = 15 * 60
    MAX_ENTRIES = 10_000

    def __init__(self, clock: Callable[[], float]) -> None:
        self._clock = clock
        self._lock = threading.Lock()
        # ip -> (failure timestamps, locked_until)
        self._state: dict[str, tuple[list[float], float]] = {}

    def locked(self, ip: str) -> bool:
        with self._lock:
            entry = self._state.get(ip)
            return entry is not None and entry[1] > self._clock()

    def failure(self, ip: str) -> None:
        with self._lock:
            now = self._clock()
            fails, until = self._state.get(ip, ([], 0.0))
            fails = [t for t in fails if now - t < self.LOCK_SECONDS]
            fails.append(now)
            if len(fails) >= self.MAX_FAILS:
                fails, until = [], now + self.LOCK_SECONDS
            self._state[ip] = (fails, until)
            if len(self._state) > self.MAX_ENTRIES:
                self._prune(now)

    def success(self, ip: str) -> None:
        with self._lock:
            self._state.pop(ip, None)

    def _prune(self, now: float) -> None:
        self._state = {
            ip: (f, u)
            for ip, (f, u) in self._state.items()
            if u > now or any(now - t < self.LOCK_SECONDS for t in f)
        }
        while len(self._state) > self.MAX_ENTRIES:
            self._state.pop(next(iter(self._state)))
