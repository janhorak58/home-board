# home-board

View-only dashboard for a Danfoss Link CC heating panel. Two containers share one SQLite file:

| Container | Job | Has the panel key |
|---|---|---|
| `home-board-collector` | Reads `GET /api/rooms` every 60 s, writes `data/db/board.sqlite3` | yes (`data/secrets/identity.json`) |
| `home-board` | Login, page and JSON API on port 8000, opens the database read-only | no |

The Danfoss client in `src/board/_vendor/danfoss_api/` is copied unchanged from
[Ole-JH/ha-danfoss-link](https://github.com/Ole-JH/ha-danfoss-link) tag `v0.5.1`
(commit `08509550c3d442d14934253166a1d6208d2da166`, MIT, see `LICENSE` and `NOTICE.md` there).
To update it, copy `custom_components/danfoss_link/api/*.py` from a newer tag and run the tests.

## Android app

Download: <https://janhorak58.github.io/home-board/> (page source in `docs/`, the APK is a GitHub Release asset).

`android/` is a small app that shows the pages of your server and adds two home screen widgets, **All rooms** and
**Room**. The server address is typed in on first start. The widgets reuse the sign-in of the app.

```sh
cd android
export ANDROID_HOME=~/Android/Sdk
./gradlew testReleaseUnitTest lintRelease assembleRelease   # app/build/outputs/apk/release/app-release.apk
```

New version: raise `versionCode` and `versionName` in `android/app/build.gradle.kts`, build, then
`cp app/build/outputs/apk/release/app-release.apk home-board.apk && gh release create v<version> home-board.apk`.

Releases are signed with `~/.config/home-board/release.jks` (passwords in `signing.properties` next to it, path can be
changed with `HOMEBOARD_SIGNING`). **Back up that folder.** Without it, phones refuse updates and the app must be
uninstalled first.

## Settings

All settings are environment variables, listed with comments in `.env.example`.
Required: `DASHBOARD_PASSWORD_HASH`, `SESSION_SECRET`. Without them `home-board` refuses to start.

## Local preview (demo data, no Danfoss contact)

```sh
uv run python -m board.web hash-password        # prints DASHBOARD_PASSWORD_HASH='...'
cp .env.example .env                            # paste the hash (keep the single quotes) and a SESSION_SECRET
docker network create web 2>/dev/null; mkdir -p data/db data/secrets
docker compose -f compose.yml -f compose.dev.yml up --build
```

Open <http://localhost:8000/> (another port: `DEV_PORT=8077 docker compose ...`). Tests: `uv run pytest`.

## Server (homeserver)

App name `home-board`, container port `8000`, routing mode **strip**. Deploy is `git push homeserver main`.
Everything below runs on the server in `~/apps/home-board/` unless noted.

| Task | How |
|---|---|
| Start, stop, logs | Admin UI, or `docker compose up -d` / `docker compose stop` / `docker compose logs -f` |
| Update | `git push homeserver main` from the laptop. Data in `data/` stays. |
| Change the password | Laptop: `uv run python -m board.web hash-password`. Put the hash into `DASHBOARD_PASSWORD_HASH` in the admin UI and restart. All sessions end. |
| Back up the database | `docker compose exec home-board-collector python -c "import sqlite3; sqlite3.connect('/app/data/db/board.sqlite3').backup(sqlite3.connect('/app/data/db/backup.sqlite3'))" && mv data/db/backup.sqlite3 ~/board-$(date +%F).sqlite3` (safe while running). Back up `data/secrets/identity.json` separately and keep it private. |
| Pair again | `docker compose stop home-board-collector`, start remote pairing on the panel, then `docker compose run --rm home-board-collector pair --force` and type the code. Then `docker compose start home-board-collector`. Remove the old "Heating dashboard" app on the panel. |

`data/secrets/identity.json` gives **full control of the heating**. It must stay mode 0600, only on the
server, never in git, chat or logs. Do not use the same file anywhere else at the same time: two collectors
with one identity disconnect each other.

The containers run as user `1000:1000`. If `id -u` on the server prints something else, set `APP_UID` and
`APP_GID` in the admin UI and `chown` the `data/` folders to that user.
