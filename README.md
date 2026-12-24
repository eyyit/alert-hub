# Alert Hub

Self-hosted alert routing hub and companion Android client (`com.impostorlabs.alerthub`).

Alert Hub centralizes webhooks and cron/script alerts (Nagios, Grafana, Graylog, media tools, custom scripts), deduplicates and auto-clears recoveries, holds flapping checks, routes events across dynamic channels and recipients (mobile push, email fallback, SMS, silent tick counters), and verifies phone delivery receipts so unreachable devices degrade safely back to email.

## Layout

- `server/`: Python stdlib-only HTTP server, SQLite WAL storage, routing engine, Web config/status UI (`/config`, `/status`), FCM sender, SMTP fallback, and optional Google Tasks integration.
- `android/`: Native Kotlin/Material 3 Android companion app (`com.impostorlabs.alerthub`) with runtime channel creation, auto-clearing notifications, configurable Gmail-style swipe actions, snooze, delivery receipts, and a periodic watchdog.
- `docs/privacy.html`: Public privacy policy served via GitHub Pages at https://eyyit.github.io/alert-hub/privacy.html.
- `docker-compose.example.yml`: Example Docker Compose configuration.

## Quick Start (Docker)

1. Copy `docker-compose.example.yml` to `docker-compose.yml` and edit `PUBLIC_URL`, `SMTP_HOST`, and `ALERT_EMAIL_FROM`.
2. Copy `server/scripts/default_routing.example.yaml` to `./config/routing.yaml` and create `./config/recipients.yaml`.
3. Run `docker compose up -d --build`.
4. Open `/config` to edit routing rules and `/status` to generate a 10-minute pairing code for the Android app.
5. Put Alert Hub behind a reverse proxy with TLS and authentication (such as oauth2-proxy) while leaving `/api/v1` open for device Bearer-token requests and keeping `/v1/*` restricted to private networks.

## Ingest Endpoints (Private Network Only)

- `POST /v1/events`: Generic normalized event JSON (`source`, `dedup_key`, `state`, `severity`, `title`, `output`, `kpis`, `details`, `deep_link_url`).
- `POST /v1/ingest/grafana`: Grafana alerting webhook payload.
- `POST /v1/ingest/graylog`: Graylog HTTP event notification payload.
- `GET /v1/open-check/<dedup_key>`: Check whether a deduplicated alert is currently open.

## License

Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
