"""SQLite WAL storage for Home Alerts Hub."""

from __future__ import annotations

import hashlib
import hmac
import json
from pathlib import Path
import secrets
import sqlite3
import threading
import time
from typing import Any

from routing import humanize_channel

PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"


def hash_secret(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def normalize_pair_code(raw: str) -> str:
    return "".join(ch for ch in (raw or "").upper() if ch.isalnum())


def generate_pair_code() -> str:
    chars = "".join(secrets.choice(PAIR_ALPHABET) for _ in range(8))
    return f"{chars[:4]}-{chars[4:]}"


def _json_dumps(value: Any) -> str:
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False)


def _json_loads(raw: str | None, fallback: Any) -> Any:
    if not raw:
        return fallback
    try:
        return json.loads(raw)
    except ValueError:
        return fallback


SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS incidents (
    incident_id TEXT PRIMARY KEY,
    dedup_key TEXT NOT NULL UNIQUE,
    source TEXT NOT NULL,
    channel_id TEXT NOT NULL,
    channel_label TEXT NOT NULL,
    tier TEXT NOT NULL,
    severity TEXT NOT NULL,
    state TEXT NOT NULL,
    title TEXT NOT NULL,
    host TEXT NOT NULL DEFAULT '',
    address TEXT NOT NULL DEFAULT '',
    check_name TEXT NOT NULL DEFAULT '',
    output TEXT NOT NULL DEFAULT '',
    kpis_json TEXT NOT NULL DEFAULT '[]',
    details_json TEXT NOT NULL DEFAULT '[]',
    deep_link_url TEXT NOT NULL DEFAULT '',
    html_body TEXT NOT NULL DEFAULT '',
    plain_body TEXT NOT NULL DEFAULT '',
    latest_event_id TEXT NOT NULL DEFAULT '',
    opened_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    resolved_at INTEGER,
    duration_sec INTEGER,
    snoozed_until INTEGER,
    acked_at INTEGER,
    ack_latency_ms INTEGER,
    held_until INTEGER,
    push_dispatched_at INTEGER,
    push_suppressed_reason TEXT NOT NULL DEFAULT '',
    legacy_notified INTEGER NOT NULL DEFAULT 1,
    recipients_json TEXT NOT NULL DEFAULT '[]',
    timeline_json TEXT NOT NULL DEFAULT '[]',
    is_tick INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_incidents_state ON incidents(is_tick, state, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_incidents_channel ON incidents(channel_id, state);
CREATE INDEX IF NOT EXISTS idx_incidents_updated ON incidents(updated_at DESC);

CREATE TABLE IF NOT EXISTS events (
    event_id TEXT PRIMARY KEY,
    incident_id TEXT NOT NULL,
    dedup_key TEXT NOT NULL,
    source TEXT NOT NULL,
    channel_id TEXT NOT NULL,
    channel_label TEXT NOT NULL,
    tier TEXT NOT NULL,
    severity TEXT NOT NULL,
    state TEXT NOT NULL,
    title TEXT NOT NULL,
    host TEXT NOT NULL DEFAULT '',
    address TEXT NOT NULL DEFAULT '',
    check_name TEXT NOT NULL DEFAULT '',
    output TEXT NOT NULL DEFAULT '',
    kpis_json TEXT NOT NULL DEFAULT '[]',
    details_json TEXT NOT NULL DEFAULT '[]',
    deep_link_url TEXT NOT NULL DEFAULT '',
    html_body TEXT NOT NULL DEFAULT '',
    plain_body TEXT NOT NULL DEFAULT '',
    legacy_notified INTEGER NOT NULL DEFAULT 1,
    disposition TEXT NOT NULL,
    rule_id TEXT NOT NULL,
    occurred_at INTEGER NOT NULL,
    received_at INTEGER NOT NULL,
    FOREIGN KEY (incident_id) REFERENCES incidents(incident_id)
);

CREATE INDEX IF NOT EXISTS idx_events_received ON events(received_at DESC);
CREATE INDEX IF NOT EXISTS idx_events_incident ON events(incident_id);
CREATE INDEX IF NOT EXISTS idx_events_channel ON events(channel_id, received_at DESC);

CREATE TABLE IF NOT EXISTS devices (
    device_id TEXT PRIMARY KEY,
    device_name TEXT NOT NULL,
    token_sha256 TEXT NOT NULL UNIQUE,
    app_version TEXT NOT NULL DEFAULT '',
    fcm_token TEXT NOT NULL DEFAULT '',
    battery_pct INTEGER,
    power_save_mode INTEGER,
    unrestricted_battery INTEGER,
    created_at INTEGER NOT NULL,
    last_seen_at INTEGER NOT NULL,
    last_ack_latency_ms INTEGER,
    is_admin INTEGER NOT NULL DEFAULT 0,
    revoked_at INTEGER
);

CREATE TABLE IF NOT EXISTS pair_codes (
    code_hash TEXT PRIMARY KEY,
    created_by TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    used_at INTEGER,
    used_device_id TEXT
);

CREATE TABLE IF NOT EXISTS receipts (
    event_id TEXT NOT NULL,
    device_id TEXT NOT NULL,
    sent_at INTEGER NOT NULL,
    acked_at INTEGER,
    ack_latency_ms INTEGER,
    client_action TEXT NOT NULL DEFAULT '',
    battery_pct INTEGER,
    power_save_mode INTEGER,
    unrestricted_battery INTEGER,
    PRIMARY KEY (event_id, device_id)
);

CREATE TABLE IF NOT EXISTS timers (
    timer_id TEXT PRIMARY KEY,
    timer_type TEXT NOT NULL,
    incident_id TEXT NOT NULL,
    event_id TEXT NOT NULL DEFAULT '',
    fire_at REAL NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending',
    payload_json TEXT NOT NULL DEFAULT '{}',
    created_at REAL NOT NULL,
    resolved_at REAL
);

CREATE INDEX IF NOT EXISTS idx_timers_due ON timers(status, fire_at);
CREATE INDEX IF NOT EXISTS idx_timers_inc ON timers(incident_id, timer_type, status);

CREATE TABLE IF NOT EXISTS mutes (
    scope_type TEXT NOT NULL,
    scope_key TEXT NOT NULL,
    muted_until INTEGER NOT NULL,
    reason TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL,
    PRIMARY KEY (scope_type, scope_key)
);

CREATE TABLE IF NOT EXISTS delivery_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts INTEGER NOT NULL,
    kind TEXT NOT NULL,
    event_id TEXT NOT NULL DEFAULT '',
    incident_id TEXT NOT NULL DEFAULT '',
    recipient_key TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL,
    detail TEXT NOT NULL DEFAULT ''
);

CREATE INDEX IF NOT EXISTS idx_delivery_ts ON delivery_log(ts DESC);

CREATE TABLE IF NOT EXISTS channels_meta (
    channel_id TEXT PRIMARY KEY,
    label TEXT NOT NULL,
    tier TEXT NOT NULL,
    updated_at INTEGER NOT NULL
);
"""


SEVERITY_ORDER = {"critical": 0, "warning": 1, "unknown": 2, "info": 3, "recovery": 4}


class AlertStorage:
    """Thread-safe SQLite WAL repository for Alert Hub state."""

    def __init__(self, db_path: str | Path) -> None:
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(
            str(self.db_path), check_same_thread=False, isolation_level=None
        )
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL;")
            self._conn.execute("PRAGMA synchronous=NORMAL;")
            self._conn.execute("PRAGMA foreign_keys=ON;")
            self._conn.execute("PRAGMA busy_timeout=5000;")
            self._conn.executescript(SCHEMA_SQL)
            dev_cols = {
                row["name"]
                for row in self._conn.execute("PRAGMA table_info(devices)").fetchall()
            }
            if "is_admin" not in dev_cols:
                self._conn.execute(
                    "ALTER TABLE devices ADD COLUMN is_admin INTEGER NOT NULL DEFAULT 0"
                )

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def _row_to_incident(
        self, row: sqlite3.Row, *, include_bodies: bool = False
    ) -> dict[str, Any]:
        obj: dict[str, Any] = {
            "incident_id": row["incident_id"],
            "latest_event_id": row["latest_event_id"],
            "dedup_key": row["dedup_key"],
            "source": row["source"],
            "channel_id": row["channel_id"],
            "channel_label": row["channel_label"],
            "tier": row["tier"],
            "severity": row["severity"],
            "state": row["state"],
            "title": row["title"],
            "host": row["host"],
            "address": row["address"],
            "check_name": row["check_name"],
            "output": row["output"],
            "kpis": _json_loads(row["kpis_json"], []),
            "details": _json_loads(row["details_json"], []),
            "deep_link_url": row["deep_link_url"],
            "opened_at": row["opened_at"],
            "updated_at": row["updated_at"],
            "resolved_at": row["resolved_at"],
            "duration_sec": row["duration_sec"],
            "snoozed_until": row["snoozed_until"],
            "acked_at": row["acked_at"],
            "ack_latency_ms": row["ack_latency_ms"],
            "timeline": _json_loads(row["timeline_json"], []),
        }
        if include_bodies:
            obj["html_body"] = row["html_body"]
            obj["plain_body"] = row["plain_body"]
            obj["recipients"] = _json_loads(row["recipients_json"], [])
            obj["legacy_notified"] = bool(row["legacy_notified"])
            obj["held_until"] = row["held_until"]
            obj["push_dispatched_at"] = row["push_dispatched_at"]
            obj["push_suppressed_reason"] = row["push_suppressed_reason"]
        return obj

    def upsert_channel_meta(self, channel_id: str, label: str, tier: str, now: int | None = None) -> None:
        ts = int(time.time() if now is None else now)
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO channels_meta (channel_id, label, tier, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(channel_id) DO UPDATE SET
                    label=excluded.label,
                    tier=excluded.tier,
                    updated_at=excluded.updated_at
                """,
                (channel_id, label, tier, ts),
            )

    def is_muted(self, channel_id: str, dedup_key: str, now: int | None = None) -> tuple[bool, str]:
        ts = int(time.time() if now is None else now)
        with self._lock:
            row = self._conn.execute(
                """
                SELECT scope_type, scope_key, muted_until FROM mutes
                WHERE muted_until > ?
                  AND ((scope_type='channel' AND scope_key=?)
                       OR (scope_type='dedup_key' AND scope_key=?))
                LIMIT 1
                """,
                (ts, channel_id, dedup_key),
            ).fetchone()
        if row:
            return True, f"muted_{row['scope_type']}"
        return False, ""

    def set_mute(
        self, scope_type: str, scope_key: str, minutes: int, reason: str = "", now: int | None = None
    ) -> int | None:
        ts = int(time.time() if now is None else now)
        with self._lock:
            if minutes <= 0:
                self._conn.execute(
                    "DELETE FROM mutes WHERE scope_type=? AND scope_key=?",
                    (scope_type, scope_key),
                )
                return None
            muted_until = ts + int(minutes) * 60
            self._conn.execute(
                """
                INSERT INTO mutes (scope_type, scope_key, muted_until, reason, created_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(scope_type, scope_key) DO UPDATE SET
                    muted_until=excluded.muted_until,
                    reason=excluded.reason,
                    created_at=excluded.created_at
                """,
                (scope_type, scope_key, muted_until, reason[:200], ts),
            )
            return muted_until

    def create_timer(
        self,
        timer_type: str,
        incident_id: str,
        event_id: str,
        fire_at: float,
        payload: dict[str, Any] | None = None,
        now: float | None = None,
    ) -> str:
        ts = time.time() if now is None else float(now)
        timer_id = f"tmr_{secrets.token_hex(8)}"
        with self._lock:
            # Replace any prior pending timer of same type for this incident.
            self._conn.execute(
                """
                UPDATE timers SET status='cancelled', resolved_at=?
                WHERE incident_id=? AND timer_type=? AND status='pending'
                """,
                (ts, incident_id, timer_type),
            )
            self._conn.execute(
                """
                INSERT INTO timers (timer_id, timer_type, incident_id, event_id, fire_at, status, payload_json, created_at)
                VALUES (?, ?, ?, ?, ?, 'pending', ?, ?)
                """,
                (
                    timer_id,
                    timer_type,
                    incident_id,
                    event_id,
                    float(fire_at),
                    _json_dumps(payload or {}),
                    ts,
                ),
            )
        return timer_id

    def cancel_timers(
        self, incident_id: str, timer_types: tuple[str, ...] | None = None, now: float | None = None
    ) -> int:
        ts = time.time() if now is None else float(now)
        with self._lock:
            if timer_types:
                placeholders = ",".join("?" for _ in timer_types)
                cur = self._conn.execute(
                    f"""
                    UPDATE timers SET status='cancelled', resolved_at=?
                    WHERE incident_id=? AND status='pending' AND timer_type IN ({placeholders})
                    """,
                    (ts, incident_id, *timer_types),
                )
            else:
                cur = self._conn.execute(
                    """
                    UPDATE timers SET status='cancelled', resolved_at=?
                    WHERE incident_id=? AND status='pending'
                    """,
                    (ts, incident_id),
                )
            return cur.rowcount

    def has_pending_timer(self, incident_id: str, timer_type: str) -> bool:
        with self._lock:
            row = self._conn.execute(
                "SELECT 1 FROM timers WHERE incident_id=? AND timer_type=? AND status='pending' LIMIT 1",
                (incident_id, timer_type),
            ).fetchone()
        return row is not None

    def claim_due_timers(self, now: float | None = None) -> list[dict[str, Any]]:
        ts = time.time() if now is None else float(now)
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                rows = self._conn.execute(
                    """
                    SELECT * FROM timers
                    WHERE status='pending' AND fire_at <= ?
                    ORDER BY fire_at ASC
                    LIMIT 100
                    """,
                    (ts,),
                ).fetchall()
                claimed = []
                for row in rows:
                    self._conn.execute(
                        "UPDATE timers SET status='fired', resolved_at=? WHERE timer_id=?",
                        (ts, row["timer_id"]),
                    )
                    claimed.append(
                        {
                            "timer_id": row["timer_id"],
                            "timer_type": row["timer_type"],
                            "incident_id": row["incident_id"],
                            "event_id": row["event_id"],
                            "fire_at": row["fire_at"],
                            "payload": _json_loads(row["payload_json"], {}),
                        }
                    )
                self._conn.execute("COMMIT")
                return claimed
            except BaseException:
                self._conn.execute("ROLLBACK")
                raise

    def log_delivery(
        self,
        kind: str,
        status: str,
        *,
        event_id: str = "",
        incident_id: str = "",
        recipient_key: str = "",
        detail: str = "",
        now: int | None = None,
    ) -> None:
        ts = int(time.time() if now is None else now)
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO delivery_log (ts, kind, event_id, incident_id, recipient_key, status, detail)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (ts, kind, event_id, incident_id, recipient_key, status, detail[:300]),
            )

    def create_pair_code(self, created_by: str, ttl_sec: int = 600, now: int | None = None) -> tuple[str, int]:
        ts = int(time.time() if now is None else now)
        code = generate_pair_code()
        code_hash = hash_secret(normalize_pair_code(code))
        expires_at = ts + ttl_sec
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO pair_codes (code_hash, created_by, created_at, expires_at)
                VALUES (?, ?, ?, ?)
                """,
                (code_hash, created_by[:128], ts, expires_at),
            )
        return code, expires_at

    def redeem_pair_code(
        self, raw_code: str, device_name: str, app_version: str = "", now: int | None = None
    ) -> tuple[str, str] | None:
        ts = int(time.time() if now is None else now)
        normalized = normalize_pair_code(raw_code)
        if len(normalized) < 6:
            return None
        candidate_hash = hash_secret(normalized)
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                rows = self._conn.execute(
                    "SELECT code_hash, expires_at, used_at FROM pair_codes WHERE used_at IS NULL AND expires_at >= ?",
                    (ts,),
                ).fetchall()
                matched_hash = None
                for row in rows:
                    if hmac.compare_digest(row["code_hash"], candidate_hash):
                        matched_hash = row["code_hash"]
                        break
                if matched_hash is None:
                    self._conn.execute("ROLLBACK")
                    return None
                clean_name = (device_name or "Android Device").strip()[:80]
                device_id = f"dev_{secrets.token_hex(6)}"
                device_token = secrets.token_hex(32)  # 64 hex chars
                token_hash = hash_secret(device_token)
                self._conn.execute(
                    "UPDATE pair_codes SET used_at=?, used_device_id=? WHERE code_hash=?",
                    (ts, device_id, matched_hash),
                )
                # Revoke any superseded pre-FCM pairing row for the same device name
                # so re-pairing after enabling FCM does not leave duplicate rows.
                self._conn.execute(
                    """
                    UPDATE devices
                    SET revoked_at=?
                    WHERE revoked_at IS NULL
                      AND device_name=?
                      AND (fcm_token='' OR fcm_token IS NULL)
                    """,
                    (ts, clean_name),
                )
                self._conn.execute(
                    """
                    INSERT INTO devices (device_id, device_name, token_sha256, app_version, created_at, last_seen_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    (
                        device_id,
                        clean_name,
                        token_hash,
                        (app_version or "").strip()[:32],
                        ts,
                        ts,
                    ),
                )
                self._conn.execute("COMMIT")
                return device_id, device_token
            except BaseException:
                self._conn.execute("ROLLBACK")
                raise

    def verify_device_token(self, token: str, now: int | None = None) -> dict[str, Any] | None:
        if not token:
            return None
        ts = int(time.time() if now is None else now)
        candidate = hash_secret(token)
        matched_row = None
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM devices WHERE revoked_at IS NULL"
            ).fetchall()
            for row in rows:
                if hmac.compare_digest(row["token_sha256"], candidate):
                    matched_row = row
            if matched_row is None:
                return None
            self._conn.execute(
                "UPDATE devices SET last_seen_at=? WHERE device_id=?",
                (ts, matched_row["device_id"]),
            )
            result = dict(matched_row)
            result["is_admin"] = bool(result.get("is_admin"))
            return result

    def update_device_fcm(
        self,
        device_id: str,
        *,
        fcm_token: str | None = None,
        battery_pct: int | None = None,
        power_save_mode: bool | None = None,
        unrestricted_battery: bool | None = None,
        now: int | None = None,
    ) -> None:
        ts = int(time.time() if now is None else now)
        sets = ["last_seen_at=?"]
        params: list[Any] = [ts]
        clean_fcm = fcm_token.strip()[:4096] if fcm_token is not None else None
        if clean_fcm is not None:
            sets.append("fcm_token=?")
            params.append(clean_fcm)
        if battery_pct is not None:
            sets.append("battery_pct=?")
            params.append(max(0, min(100, int(battery_pct))))
        if power_save_mode is not None:
            sets.append("power_save_mode=?")
            params.append(1 if power_save_mode else 0)
        if unrestricted_battery is not None:
            sets.append("unrestricted_battery=?")
            params.append(1 if unrestricted_battery else 0)
        params.append(device_id)
        with self._lock:
            self._conn.execute(
                f"UPDATE devices SET {', '.join(sets)} WHERE device_id=?",
                params,
            )
            if clean_fcm:
                self._conn.execute(
                    """
                    UPDATE devices
                    SET revoked_at=?
                    WHERE revoked_at IS NULL AND device_id!=? AND fcm_token=?
                    """,
                    (ts, device_id, clean_fcm),
                )

    def revoke_device(self, device_id: str, now: int | None = None) -> bool:
        ts = int(time.time() if now is None else now)
        with self._lock:
            cur = self._conn.execute(
                "UPDATE devices SET revoked_at=? WHERE device_id=? AND revoked_at IS NULL",
                (ts, device_id),
            )
            return cur.rowcount > 0

    def set_device_admin(self, device_id: str, is_admin: bool) -> bool:
        with self._lock:
            cur = self._conn.execute(
                "UPDATE devices SET is_admin=? WHERE device_id=? AND revoked_at IS NULL",
                (1 if is_admin else 0, device_id),
            )
            return cur.rowcount > 0

    def list_devices(self, *, active_only: bool = False) -> list[dict[str, Any]]:
        query = "SELECT * FROM devices"
        if active_only:
            query += " WHERE revoked_at IS NULL"
        query += " ORDER BY last_seen_at DESC"
        with self._lock:
            rows = self._conn.execute(query).fetchall()
        out = []
        now = int(time.time())
        for row in rows:
            out.append(
                {
                    "device_id": row["device_id"],
                    "device_name": row["device_name"],
                    "app_version": row["app_version"],
                    "has_fcm_token": bool(row["fcm_token"]),
                    "fcm_token": row["fcm_token"],
                    "battery_pct": row["battery_pct"],
                    "power_save_mode": (
                        None if row["power_save_mode"] is None else bool(row["power_save_mode"])
                    ),
                    "unrestricted_battery": (
                        None
                        if row["unrestricted_battery"] is None
                        else bool(row["unrestricted_battery"])
                    ),
                    "created_at": row["created_at"],
                    "last_seen_at": row["last_seen_at"],
                    "online": (now - int(row["last_seen_at"] or 0)) <= 900,
                    "last_ack_latency_ms": row["last_ack_latency_ms"],
                    "is_admin": bool(row["is_admin"]),
                    "revoked_at": row["revoked_at"],
                }
            )
        return out

    def record_receipt_sent(self, event_id: str, device_id: str, now: int | None = None) -> None:
        ts = int(time.time() if now is None else now)
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO receipts (event_id, device_id, sent_at)
                VALUES (?, ?, ?)
                ON CONFLICT(event_id, device_id) DO NOTHING
                """,
                (event_id, device_id, ts),
            )

    def ack_receipt(
        self,
        event_id: str,
        device_id: str,
        *,
        client_action: str = "displayed",
        battery_pct: int | None = None,
        power_save_mode: bool | None = None,
        unrestricted_battery: bool | None = None,
        now_ms: int | None = None,
    ) -> dict[str, Any] | None:
        cur_ms = int(time.time() * 1000) if now_ms is None else int(now_ms)
        cur_sec = cur_ms // 1000
        with self._lock:
            evt = self._conn.execute(
                "SELECT incident_id, received_at FROM events WHERE event_id=?",
                (event_id,),
            ).fetchone()
            if evt is None:
                return None
            rec = self._conn.execute(
                "SELECT sent_at, acked_at FROM receipts WHERE event_id=? AND device_id=?",
                (event_id, device_id),
            ).fetchone()
            sent_ms = int((rec["sent_at"] if rec else evt["received_at"]) * 1000)
            latency_ms = max(0, cur_ms - sent_ms)
            self._conn.execute(
                """
                INSERT INTO receipts (event_id, device_id, sent_at, acked_at, ack_latency_ms, client_action, battery_pct, power_save_mode, unrestricted_battery)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(event_id, device_id) DO UPDATE SET
                    acked_at=COALESCE(receipts.acked_at, excluded.acked_at),
                    ack_latency_ms=COALESCE(receipts.ack_latency_ms, excluded.ack_latency_ms),
                    client_action=excluded.client_action,
                    battery_pct=COALESCE(excluded.battery_pct, receipts.battery_pct),
                    power_save_mode=COALESCE(excluded.power_save_mode, receipts.power_save_mode),
                    unrestricted_battery=COALESCE(excluded.unrestricted_battery, receipts.unrestricted_battery)
                """,
                (
                    event_id,
                    device_id,
                    sent_ms // 1000,
                    cur_sec,
                    latency_ms,
                    (client_action or "displayed")[:32],
                    None if battery_pct is None else max(0, min(100, int(battery_pct))),
                    None if power_save_mode is None else (1 if power_save_mode else 0),
                    None if unrestricted_battery is None else (1 if unrestricted_battery else 0),
                ),
            )
            self._conn.execute(
                "UPDATE incidents SET ack_latency_ms=COALESCE(ack_latency_ms, ?) WHERE incident_id=?",
                (latency_ms, evt["incident_id"]),
            )
            self._conn.execute(
                "UPDATE devices SET last_ack_latency_ms=? WHERE device_id=?",
                (latency_ms, device_id),
            )
        self.update_device_fcm(
            device_id,
            battery_pct=battery_pct,
            power_save_mode=power_save_mode,
            unrestricted_battery=unrestricted_battery,
            now=cur_sec,
        )
        cancelled = self.cancel_timers(evt["incident_id"], ("receipt_ack_timeout",), now=cur_sec)
        return {
            "incident_id": evt["incident_id"],
            "event_id": event_id,
            "ack_latency_ms": latency_ms,
            "cancelled_fallback": cancelled > 0,
        }

    def has_acked_receipt(self, event_id: str) -> bool:
        with self._lock:
            row = self._conn.execute(
                "SELECT 1 FROM receipts WHERE event_id=? AND acked_at IS NOT NULL LIMIT 1",
                (event_id,),
            ).fetchone()
        return row is not None

    def append_timeline(self, incident_id: str, label: str, ts: int | None = None) -> None:
        epoch = int(time.time() if ts is None else ts)
        with self._lock:
            row = self._conn.execute(
                "SELECT timeline_json FROM incidents WHERE incident_id=?",
                (incident_id,),
            ).fetchone()
            if row is None:
                return
            timeline = _json_loads(row["timeline_json"], [])
            timeline.append({"ts": epoch, "label": label[:200]})
            timeline = timeline[-30:]
            self._conn.execute(
                "UPDATE incidents SET timeline_json=? WHERE incident_id=?",
                (_json_dumps(timeline), incident_id),
            )

    def open_check(self, dedup_key: str) -> dict[str, Any]:
        with self._lock:
            row = self._conn.execute(
                """
                SELECT incident_id, opened_at FROM incidents
                WHERE dedup_key=? AND is_tick=0 AND state='firing'
                LIMIT 1
                """,
                (dedup_key,),
            ).fetchone()
        if row:
            return {
                "open": True,
                "incident_id": row["incident_id"],
                "opened_at": row["opened_at"],
            }
        return {"open": False, "incident_id": None, "opened_at": None}

    def get_incident_by_any_id(
        self, incident_or_event_id: str, *, include_bodies: bool = False
    ) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM incidents WHERE incident_id=?",
                (incident_or_event_id,),
            ).fetchone()
            if row is None:
                evt = self._conn.execute(
                    "SELECT incident_id FROM events WHERE event_id=?",
                    (incident_or_event_id,),
                ).fetchone()
                if evt is None:
                    return None
                row = self._conn.execute(
                    "SELECT * FROM incidents WHERE incident_id=?",
                    (evt["incident_id"],),
                ).fetchone()
        if row is None:
            return None
        return self._row_to_incident(row, include_bodies=include_bodies)

    def sync_payload(
        self,
        channel_defaults: dict[str, dict[str, Any]],
        *,
        since: int = 0,
        limit: int = 200,
        now: int | None = None,
    ) -> dict[str, Any]:
        ts = int(time.time() if now is None else now)
        capped = max(1, min(500, int(limit)))
        cutoff_7d = ts - 7 * 86400
        with self._lock:
            active_rows = self._conn.execute(
                """
                SELECT * FROM incidents
                WHERE is_tick=0 AND state='firing'
                  AND (snoozed_until IS NULL OR snoozed_until <= ?)
                ORDER BY updated_at DESC
                LIMIT ?
                """,
                (ts, capped),
            ).fetchall()
            snoozed_rows = self._conn.execute(
                """
                SELECT * FROM incidents
                WHERE is_tick=0 AND state='firing'
                  AND snoozed_until > ?
                ORDER BY snoozed_until ASC
                LIMIT ?
                """,
                (ts, capped),
            ).fetchall()
            tick_rows = self._conn.execute(
                """
                SELECT * FROM incidents
                WHERE (is_tick=1 OR state='resolved')
                  AND updated_at >= ?
                ORDER BY updated_at DESC
                LIMIT ?
                """,
                (int(since), capped),
            ).fetchall()

            ch_rows = self._conn.execute("SELECT * FROM channels_meta").fetchall()
            active_counts = {
                r["channel_id"]: r["cnt"]
                for r in self._conn.execute(
                    "SELECT channel_id, COUNT(*) AS cnt FROM incidents WHERE is_tick=0 AND state='firing' GROUP BY channel_id"
                ).fetchall()
            }
            tick_counts = {
                r["channel_id"]: r["cnt"]
                for r in self._conn.execute(
                    "SELECT channel_id, COUNT(*) AS cnt FROM incidents WHERE is_tick=1 AND updated_at >= ? GROUP BY channel_id",
                    (cutoff_7d,),
                ).fetchall()
            }
            mute_rows = {
                r["scope_key"]: r["muted_until"]
                for r in self._conn.execute(
                    "SELECT scope_key, muted_until FROM mutes WHERE scope_type='channel' AND muted_until > ?",
                    (ts,),
                ).fetchall()
            }

        channels_map: dict[str, dict[str, Any]] = {}
        for cid, meta in channel_defaults.items():
            channels_map[cid] = {
                "id": cid,
                "label": meta.get("label", humanize_channel(cid)),
                "tier": meta.get("tier", "silent_tick"),
                "fallback_mode": str(meta.get("fallback_mode") or "inherit"),
                "active_count": int(active_counts.get(cid, 0)),
                "tick_count_7d": int(tick_counts.get(cid, 0)),
                "muted_until": mute_rows.get(cid),
            }
        for row in ch_rows:
            cid = row["channel_id"]
            if cid not in channels_map:
                channels_map[cid] = {
                    "id": cid,
                    "label": row["label"],
                    "tier": row["tier"],
                    "fallback_mode": "inherit",
                    "active_count": int(active_counts.get(cid, 0)),
                    "tick_count_7d": int(tick_counts.get(cid, 0)),
                    "muted_until": mute_rows.get(cid),
                }

        active = [self._row_to_incident(r) for r in active_rows]
        active.sort(
            key=lambda x: (SEVERITY_ORDER.get(x["severity"], 9), -int(x["updated_at"]))
        )
        return {
            "channels": sorted(channels_map.values(), key=lambda c: c["id"]),
            "active": active,
            "snoozed": [self._row_to_incident(r) for r in snoozed_rows],
            "ticks": [self._row_to_incident(r) for r in tick_rows],
        }

    def list_recent_events(self, limit: int = 100) -> list[dict[str, Any]]:
        capped = max(1, min(500, int(limit)))
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT e.*,
                       (SELECT MIN(r.ack_latency_ms) FROM receipts r WHERE r.event_id = e.event_id AND r.acked_at IS NOT NULL) AS ack_latency_ms,
                       (SELECT COUNT(*) FROM receipts r WHERE r.event_id = e.event_id AND r.acked_at IS NOT NULL) AS receipt_acks,
                       (SELECT COUNT(*) FROM receipts r WHERE r.event_id = e.event_id) AS receipt_total
                FROM events e
                ORDER BY e.received_at DESC
                LIMIT ?
                """,
                (capped,),
            ).fetchall()
        out = []
        for row in rows:
            out.append(
                {
                    "event_id": row["event_id"],
                    "incident_id": row["incident_id"],
                    "dedup_key": row["dedup_key"],
                    "source": row["source"],
                    "channel_id": row["channel_id"],
                    "channel_label": row["channel_label"],
                    "tier": row["tier"],
                    "severity": row["severity"],
                    "state": row["state"],
                    "title": row["title"],
                    "host": row["host"],
                    "address": row["address"],
                    "check_name": row["check_name"],
                    "output": row["output"],
                    "deep_link_url": row["deep_link_url"],
                    "disposition": row["disposition"],
                    "rule_id": row["rule_id"],
                    "occurred_at": row["occurred_at"],
                    "received_at": row["received_at"],
                    "ack_latency_ms": row["ack_latency_ms"],
                    "receipt_acks": int(row["receipt_acks"] or 0),
                    "receipt_total": int(row["receipt_total"] or 0),
                }
            )
        return out

    def stats_7d(self, now: int | None = None) -> dict[str, Any]:
        ts = int(time.time() if now is None else now)
        cutoff = ts - 7 * 86400
        with self._lock:
            disp_rows = {
                r["disposition"]: int(r["cnt"])
                for r in self._conn.execute(
                    "SELECT disposition, COUNT(*) AS cnt FROM events WHERE received_at >= ? GROUP BY disposition",
                    (cutoff,),
                ).fetchall()
            }
            deliv_rows = {
                r["status"]: int(r["cnt"])
                for r in self._conn.execute(
                    "SELECT status, COUNT(*) AS cnt FROM delivery_log WHERE ts >= ? GROUP BY status",
                    (cutoff,),
                ).fetchall()
            }
            avg_row = self._conn.execute(
                "SELECT AVG(ack_latency_ms) AS avg_ms FROM receipts WHERE acked_at IS NOT NULL AND acked_at >= ?",
                (cutoff,),
            ).fetchone()
        return {
            "window_days": 7,
            "total_events": sum(disp_rows.values()),
            "pushed": disp_rows.get("pushed", 0),
            "held": disp_rows.get("held", 0),
            "auto_cleared": disp_rows.get("auto_cleared", 0),
            "tick_stored": disp_rows.get("tick_stored", 0),
            "suppressed": disp_rows.get("suppressed", 0),
            "shadow_suppressed": deliv_rows.get("SHADOW_SUPPRESSED", 0),
            "email_sent": deliv_rows.get("sent", 0),
            "email_failed": deliv_rows.get("error", 0),
            "fcm_unconfigured": deliv_rows.get("fcm_unconfigured", 0),
            "avg_ack_latency_ms": (
                None if avg_row is None or avg_row["avg_ms"] is None else int(avg_row["avg_ms"])
            ),
        }

    def ingest_event(
        self,
        normalized: dict[str, Any],
        match,
        *,
        now: int | None = None,
    ) -> dict[str, Any]:
        """Persist event + incident state transition inside one IMMEDIATE transaction."""
        ts = int(time.time() if now is None else now)
        occurred_at = int(normalized.get("occurred_at") or ts)
        event_id = f"evt_{secrets.token_hex(8)}"
        source = normalized["source"]
        state = normalized["state"]
        severity = normalized["severity"]
        title = normalized["title"]
        host = normalized["host"]
        address = normalized["address"]
        check_name = normalized["check_name"]
        output = normalized["output"]
        kpis = normalized["kpis"]
        details = normalized["details"]
        deep_link_url = normalized["deep_link_url"]
        html_body = normalized["html_body"]
        plain_body = normalized["plain_body"]
        legacy_notified = 1 if normalized["legacy_notified"] else 0

        dedup_key = normalized["dedup_key"]
        if not dedup_key:
            if state == "tick":
                dedup_key = f"{source}:tick:{event_id}"
            else:
                base = ":".join(part for part in (source, host, check_name or title) if part)
                dedup_key = base.lower()[:240]

        muted, mute_reason = self.is_muted(match.channel_id, dedup_key, now=ts)
        self.upsert_channel_meta(match.channel_id, match.channel_label, match.tier, now=ts)

        actions: dict[str, Any] = {
            "send_fcm": False,
            "push_action": "notify",
            "schedule_flap_hold": False,
            "schedule_ack_timeout": False,
            "send_urgent_external": False,
            "cancel_timers": (),
        }

        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                existing = self._conn.execute(
                    "SELECT * FROM incidents WHERE dedup_key=?",
                    (dedup_key,),
                ).fetchone()

                if state == "tick":
                    incident_id = f"inc_{secrets.token_hex(8)}"
                    timeline = [{"ts": occurred_at, "label": f"Tick stored ({match.channel_label})"}]
                    disposition = "suppressed" if muted else "tick_stored"
                    self._conn.execute(
                        """
                        INSERT INTO incidents (
                            incident_id, dedup_key, source, channel_id, channel_label, tier, severity, state,
                            title, host, address, check_name, output, kpis_json, details_json, deep_link_url,
                            html_body, plain_body, latest_event_id, opened_at, updated_at, resolved_at,
                            duration_sec, snoozed_until, acked_at, ack_latency_ms, held_until,
                            push_dispatched_at, push_suppressed_reason, legacy_notified, recipients_json,
                            timeline_json, is_tick
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, 'tick', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL, NULL, NULL, NULL, NULL, ?, ?, ?, ?, ?, 1)
                        """,
                        (
                            incident_id, dedup_key, source, match.channel_id, match.channel_label,
                            match.tier, severity, title, host, address, check_name, output,
                            _json_dumps(kpis), _json_dumps(details), deep_link_url,
                            html_body, plain_body, event_id, occurred_at, ts,
                            None if muted else ts, mute_reason, legacy_notified,
                            _json_dumps(list(match.recipients)), _json_dumps(timeline),
                        ),
                    )
                    if not muted:
                        actions["send_fcm"] = True
                        actions["push_action"] = "tick"

                elif state == "firing":
                    if existing is None or existing["state"] == "resolved":
                        is_reopen = existing is not None
                        incident_id = existing["incident_id"] if is_reopen else f"inc_{secrets.token_hex(8)}"
                        timeline = _json_loads(existing["timeline_json"], []) if is_reopen else []
                        timeline.append(
                            {
                                "ts": occurred_at,
                                "label": ("Re-opened: " if is_reopen else "Opened: ") + f"{severity.upper()}",
                            }
                        )
                        if muted:
                            disposition = "suppressed"
                            held_until = None
                            push_dispatched_at = None
                            suppressed_reason = mute_reason
                        elif match.flap_hold_sec > 0:
                            disposition = "held"
                            held_until = ts + match.flap_hold_sec
                            push_dispatched_at = None
                            suppressed_reason = "flap_hold"
                            actions["schedule_flap_hold"] = True
                        else:
                            disposition = "pushed"
                            held_until = None
                            push_dispatched_at = ts
                            suppressed_reason = ""
                            actions["send_fcm"] = True
                            actions["push_action"] = "notify"
                            actions["schedule_ack_timeout"] = True
                            if match.tier == "urgent":
                                actions["send_urgent_external"] = True

                        timeline = timeline[-30:]
                        if is_reopen:
                            self._conn.execute(
                                """
                                UPDATE incidents SET
                                    source=?, channel_id=?, channel_label=?, tier=?, severity=?, state='firing',
                                    title=?, host=?, address=?, check_name=?, output=?, kpis_json=?, details_json=?,
                                    deep_link_url=?, html_body=?, plain_body=?, latest_event_id=?, opened_at=?,
                                    updated_at=?, resolved_at=NULL, duration_sec=NULL, snoozed_until=NULL,
                                    acked_at=NULL, ack_latency_ms=NULL, held_until=?, push_dispatched_at=?,
                                    push_suppressed_reason=?, legacy_notified=?, recipients_json=?, timeline_json=?, is_tick=0
                                WHERE incident_id=?
                                """,
                                (
                                    source, match.channel_id, match.channel_label, match.tier, severity,
                                    title, host, address, check_name, output, _json_dumps(kpis), _json_dumps(details),
                                    deep_link_url, html_body, plain_body, event_id, occurred_at, ts,
                                    held_until, push_dispatched_at, suppressed_reason, legacy_notified,
                                    _json_dumps(list(match.recipients)), _json_dumps(timeline), incident_id,
                                ),
                            )
                        else:
                            self._conn.execute(
                                """
                                INSERT INTO incidents (
                                    incident_id, dedup_key, source, channel_id, channel_label, tier, severity, state,
                                    title, host, address, check_name, output, kpis_json, details_json, deep_link_url,
                                    html_body, plain_body, latest_event_id, opened_at, updated_at, resolved_at,
                                    duration_sec, snoozed_until, acked_at, ack_latency_ms, held_until,
                                    push_dispatched_at, push_suppressed_reason, legacy_notified, recipients_json,
                                    timeline_json, is_tick
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, 'firing', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL, NULL, NULL, NULL, ?, ?, ?, ?, ?, ?, 0)
                                """,
                                (
                                    incident_id, dedup_key, source, match.channel_id, match.channel_label,
                                    match.tier, severity, title, host, address, check_name, output,
                                    _json_dumps(kpis), _json_dumps(details), deep_link_url,
                                    html_body, plain_body, event_id, occurred_at, ts,
                                    held_until, push_dispatched_at, suppressed_reason, legacy_notified,
                                    _json_dumps(list(match.recipients)), _json_dumps(timeline),
                                ),
                            )
                    else:
                        # Already firing incident: update metadata, respect snooze/flap-hold/mute.
                        incident_id = existing["incident_id"]
                        timeline = _json_loads(existing["timeline_json"], [])
                        timeline.append({"ts": occurred_at, "label": f"Updated: {severity.upper()}"})
                        timeline = timeline[-30:]
                        snoozed_active = existing["snoozed_until"] is not None and existing["snoozed_until"] > ts
                        held_active = existing["held_until"] is not None and existing["held_until"] > ts
                        push_dispatched_at = existing["push_dispatched_at"]
                        if muted:
                            disposition = "suppressed"
                            suppressed_reason = mute_reason
                        elif snoozed_active:
                            disposition = "held"
                            suppressed_reason = "snoozed"
                        elif held_active and push_dispatched_at is None:
                            disposition = "held"
                            suppressed_reason = "flap_hold"
                        else:
                            disposition = "pushed"
                            push_dispatched_at = ts
                            suppressed_reason = ""
                            actions["send_fcm"] = True
                            actions["push_action"] = "notify"
                            actions["schedule_ack_timeout"] = True
                        self._conn.execute(
                            """
                            UPDATE incidents SET
                                channel_id=?, channel_label=?, tier=?, severity=?, title=?, host=?, address=?,
                                check_name=?, output=?, kpis_json=?, details_json=?, deep_link_url=?,
                                html_body=?, plain_body=?, latest_event_id=?, updated_at=?,
                                push_dispatched_at=?, push_suppressed_reason=?, legacy_notified=?,
                                recipients_json=?, timeline_json=?
                            WHERE incident_id=?
                            """,
                            (
                                match.channel_id, match.channel_label, match.tier, severity, title, host,
                                address, check_name, output, _json_dumps(kpis), _json_dumps(details),
                                deep_link_url, html_body, plain_body, event_id, ts,
                                push_dispatched_at, suppressed_reason, legacy_notified,
                                _json_dumps(list(match.recipients)), _json_dumps(timeline), incident_id,
                            ),
                        )

                else:  # resolved
                    disposition = "auto_cleared"
                    if existing is None:
                        incident_id = f"inc_{secrets.token_hex(8)}"
                        timeline = [{"ts": occurred_at, "label": "Resolved (no active incident)"}]
                        self._conn.execute(
                            """
                            INSERT INTO incidents (
                                incident_id, dedup_key, source, channel_id, channel_label, tier, severity, state,
                                title, host, address, check_name, output, kpis_json, details_json, deep_link_url,
                                html_body, plain_body, latest_event_id, opened_at, updated_at, resolved_at,
                                duration_sec, snoozed_until, acked_at, ack_latency_ms, held_until,
                                push_dispatched_at, push_suppressed_reason, legacy_notified, recipients_json,
                                timeline_json, is_tick
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, 'resolved', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, NULL, NULL, NULL, NULL, NULL, 'no_open_incident', ?, ?, ?, 0)
                            """,
                            (
                                incident_id, dedup_key, source, match.channel_id, match.channel_label,
                                match.tier, severity, title, host, address, check_name, output,
                                _json_dumps(kpis), _json_dumps(details), deep_link_url,
                                html_body, plain_body, event_id, occurred_at, ts, occurred_at,
                                legacy_notified, _json_dumps(list(match.recipients)), _json_dumps(timeline),
                            ),
                        )
                    else:
                        incident_id = existing["incident_id"]
                        timeline = _json_loads(existing["timeline_json"], [])
                        duration_sec = max(0, int(occurred_at - int(existing["opened_at"])))
                        was_unpushed_hold = (
                            existing["held_until"] is not None
                            and existing["push_dispatched_at"] is None
                        )
                        was_snoozed = (
                            existing["snoozed_until"] is not None
                            and existing["snoozed_until"] > ts
                        )
                        if was_unpushed_hold:
                            timeline.append(
                                {"ts": occurred_at, "label": "Auto-cleared during flap hold (no push sent)"}
                            )
                            suppressed_reason = "flap_hold_cleared"
                        elif was_snoozed:
                            timeline.append(
                                {"ts": occurred_at, "label": "Resolved while snoozed (snooze cancelled quietly)"}
                            )
                            suppressed_reason = "snooze_cleared"
                            actions["send_fcm"] = True
                            actions["push_action"] = "cancel"
                        else:
                            timeline.append({"ts": occurred_at, "label": "Recovered and auto-cleared"})
                            suppressed_reason = ""
                            if existing["push_dispatched_at"] is not None:
                                actions["send_fcm"] = True
                                actions["push_action"] = "cancel"
                        timeline = timeline[-30:]
                        actions["cancel_timers"] = ("flap_hold", "receipt_ack_timeout", "snooze_until")
                        self._conn.execute(
                            """
                            UPDATE incidents SET
                                severity=?, state='resolved', title=?, output=?, kpis_json=?,
                                details_json=?, deep_link_url=?, html_body=?, plain_body=?,
                                latest_event_id=?, updated_at=?, resolved_at=?, duration_sec=?,
                                snoozed_until=NULL, held_until=NULL, push_suppressed_reason=?,
                                timeline_json=?
                            WHERE incident_id=?
                            """,
                            (
                                severity, title, output, _json_dumps(kpis), _json_dumps(details),
                                deep_link_url, html_body, plain_body, event_id, ts, occurred_at,
                                duration_sec, suppressed_reason, _json_dumps(timeline), incident_id,
                            ),
                        )

                self._conn.execute(
                    """
                    INSERT INTO events (
                        event_id, incident_id, dedup_key, source, channel_id, channel_label,
                        tier, severity, state, title, host, address, check_name, output,
                        kpis_json, details_json, deep_link_url, html_body, plain_body,
                        legacy_notified, disposition, rule_id, occurred_at, received_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        event_id, incident_id, dedup_key, source, match.channel_id,
                        match.channel_label, match.tier, severity, state, title, host,
                        address, check_name, output, _json_dumps(kpis), _json_dumps(details),
                        deep_link_url, html_body, plain_body, legacy_notified, disposition,
                        match.rule_id, occurred_at, ts,
                    ),
                )
                inc_row = self._conn.execute(
                    "SELECT * FROM incidents WHERE incident_id=?", (incident_id,)
                ).fetchone()
                self._conn.execute("COMMIT")
            except BaseException:
                self._conn.execute("ROLLBACK")
                raise

        return {
            "event_id": event_id,
            "incident_id": incident_id,
            "dedup_key": dedup_key,
            "channel_id": match.channel_id,
            "channel_label": match.channel_label,
            "tier": match.tier,
            "disposition": disposition,
            "incident": self._row_to_incident(inc_row, include_bodies=True),
            "actions": actions,
        }

    def mark_incident_dispatched(self, incident_id: str, label: str, now: int | None = None) -> dict[str, Any] | None:
        ts = int(time.time() if now is None else now)
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM incidents WHERE incident_id=?", (incident_id,)
            ).fetchone()
            if row is None:
                return None
            timeline = _json_loads(row["timeline_json"], [])
            timeline.append({"ts": ts, "label": label[:200]})
            timeline = timeline[-30:]
            self._conn.execute(
                """
                UPDATE incidents SET
                    push_dispatched_at=?, held_until=NULL, snoozed_until=NULL,
                    push_suppressed_reason='', updated_at=?, timeline_json=?
                WHERE incident_id=?
                """,
                (ts, ts, _json_dumps(timeline), incident_id),
            )
            updated = self._conn.execute(
                "SELECT * FROM incidents WHERE incident_id=?", (incident_id,)
            ).fetchone()
        return self._row_to_incident(updated, include_bodies=True)

    def perform_action(
        self, incident_or_event_id: str, action: str, *, snooze_minutes: int = 60, now: int | None = None
    ) -> dict[str, Any] | None:
        ts = int(time.time() if now is None else now)
        inc = self.get_incident_by_any_id(incident_or_event_id, include_bodies=True)
        if inc is None:
            return None
        incident_id = inc["incident_id"]
        with self._lock:
            if action in ("ack", "task"):
                self._conn.execute(
                    "UPDATE incidents SET acked_at=?, snoozed_until=NULL, updated_at=? WHERE incident_id=?",
                    (ts, ts, incident_id),
                )
            elif action == "unack":
                self._conn.execute(
                    "UPDATE incidents SET acked_at=NULL, updated_at=? WHERE incident_id=?",
                    (ts, incident_id),
                )
            elif action == "snooze":
                mins = max(5, min(10080, int(snooze_minutes)))
                snoozed_until = ts + mins * 60
                self._conn.execute(
                    "UPDATE incidents SET snoozed_until=?, updated_at=? WHERE incident_id=?",
                    (snoozed_until, ts, incident_id),
                )
            elif action == "unsnooze":
                self._conn.execute(
                    "UPDATE incidents SET snoozed_until=NULL, updated_at=? WHERE incident_id=?",
                    (ts, incident_id),
                )
            elif action == "silence_30m":
                self._conn.execute(
                    "UPDATE incidents SET acked_at=?, snoozed_until=NULL, updated_at=? WHERE incident_id=?",
                    (ts, ts, incident_id),
                )
        if action == "ack":
            self.cancel_timers(incident_id, ("receipt_ack_timeout", "snooze_until", "flap_hold"), now=ts)
            self.append_timeline(incident_id, "Acknowledged from phone", ts=ts)
        elif action == "unack":
            self.append_timeline(incident_id, "Ack undone from phone", ts=ts)
        elif action == "snooze":
            mins = max(5, min(10080, int(snooze_minutes)))
            self.cancel_timers(incident_id, ("receipt_ack_timeout", "flap_hold"), now=ts)
            self.create_timer(
                "snooze_until",
                incident_id,
                inc["latest_event_id"],
                ts + mins * 60,
                payload={"snooze_minutes": mins},
                now=ts,
            )
            self.append_timeline(incident_id, f"Snoozed for {mins}m", ts=ts)
        elif action == "unsnooze":
            self.cancel_timers(incident_id, ("snooze_until",), now=ts)
            self.append_timeline(incident_id, "Snooze cleared", ts=ts)
        elif action == "silence_30m":
            self.set_mute("dedup_key", inc["dedup_key"], 30, reason="silence_30m", now=ts)
            self.cancel_timers(incident_id, ("receipt_ack_timeout", "snooze_until", "flap_hold"), now=ts)
            self.append_timeline(incident_id, "Silenced rule key for 30m and acknowledged", ts=ts)
        elif action == "task":
            self.cancel_timers(incident_id, ("receipt_ack_timeout", "snooze_until", "flap_hold"), now=ts)
            self.append_timeline(incident_id, "Sent to Google Tasks and acknowledged", ts=ts)

        return self.get_incident_by_any_id(incident_id, include_bodies=True)
