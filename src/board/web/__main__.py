"""CLI: `python -m board.web [serve|hash-password]`."""

from __future__ import annotations

import getpass
import os
import sys

MIN_PASSWORD = 12


def hash_password() -> int:
    from argon2 import PasswordHasher

    first = getpass.getpass("Password: ")
    if len(first) < MIN_PASSWORD:
        print(f"Password must be at least {MIN_PASSWORD} characters.", file=sys.stderr)
        return 1
    if getpass.getpass("Repeat password: ") != first:
        print("Passwords do not match.", file=sys.stderr)
        return 1
    hashed = PasswordHasher().hash(first)
    print(hashed)
    print()
    print(f"DASHBOARD_PASSWORD_HASH='{hashed}'")
    print("Keep the single quotes when pasting this line into .env ($ would be expanded otherwise).")
    return 0


def serve() -> int:
    import uvicorn

    from board.web.app import create_app
    from board.web.auth import ConfigError, Settings

    try:
        app = create_app(Settings.from_env())
    except ConfigError as exc:
        print(f"Configuration error: {exc}", file=sys.stderr)
        return 2
    uvicorn.run(
        app,
        host="0.0.0.0",
        port=int(os.environ.get("PORT", "8000")),
        proxy_headers=True,
        forwarded_allow_ips=os.environ.get("FORWARDED_ALLOW_IPS")
        or "127.0.0.1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16",
        server_header=False,
        workers=1,
    )
    return 0


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    cmd = args[0] if args else "serve"
    if cmd == "serve":
        return serve()
    if cmd == "hash-password":
        return hash_password()
    print("usage: python -m board.web [serve|hash-password]", file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main())
