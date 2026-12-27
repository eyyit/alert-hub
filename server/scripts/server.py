#!/usr/bin/env python3
"""Home Alerts Hub HTTP server, routing engine, timer worker, and Web GUI."""

from __future__ import annotations

import argparse
from collections import deque
from dataclasses import dataclass
from datetime import datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
import logging
import os
from pathlib import Path
import re
import signal
import sys
import threading
import time
from typing import Any
import urllib.parse
import urllib.request

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from emailer import AlertEmailer
from fcm import FcmClient
from routing import (
    RoutingEngine,
    VALID_STATES,
    VALID_SEVERITIES,
    summarize_recipients_masked,
)
from storage import AlertStorage
from tasks_api import GoogleTasksClient

LOGGER = logging.getLogger("alert_hub")
UI_HTML_PATH = SCRIPT_DIR / "ui.html"
FAVICON_SVG_PATH = SCRIPT_DIR / "favicon.svg"
FAVICON_ICO_PATH = SCRIPT_DIR / "favicon.ico"
APPLE_TOUCH_ICON_PATH = SCRIPT_DIR / "apple-touch-icon.png"
MAX_BODY_BYTES = 1_048_576  # 1 MiB
PAIR_RATE_LIMIT_MAX = 5
PAIR_RATE_LIMIT_WINDOW_SEC = 60

PRIVATE_NETS = (
    ipaddress.ip_network("127.0.0.0/8"),
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("::1/128"),
)


def _parse_bool(raw: str | None, default: bool) -> bool:
    if raw is None or raw == "":
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def is_private_client_ip(raw_ip: str) -> bool:
    """Strictly verify direct peer IP is private/loopback (never trust X-Forwarded-For)."""
    try:
        addr = ipaddress.ip_address((raw_ip or "").strip())
    except ValueError:
        return False
    if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
        addr = addr.ipv4_mapped
    return any(addr in net for net in PRIVATE_NETS)


def _safe_url(raw: Any) -> str:
    url = str(raw or "").strip()
    if url.startswith(("https://", "http://")):
        return url[:1024]
    return ""


def _parse_epoch(raw: Any, fallback: int) -> int:
    if raw is None or raw == "":
        return fallback
    if isinstance(raw, (int, float)) and not isinstance(raw, bool):
        return int(raw) if raw > 0 else fallback
    text = str(raw).strip()
    try:
        val = float(text)
        return int(val) if val > 0 else fallback
    except ValueError:
        pass
    try:
        iso = text.replace("Z", "+00:00")
        return int(datetime.fromisoformat(iso).timestamp())
    except ValueError:
        return fallback


def _normalize_kpis(raw: Any) -> list[dict[str, str]]:
    if not isinstance(raw, list):
        return []
    out: list[dict[str, str]] = []
    for item in raw[:3]:
        if not isinstance(item, dict):
            continue
        out.append(
            {
                "label": str(item.get("label", "")).strip()[:40],
                "value": str(item.get("value", "")).strip()[:64],
                "sub": str(item.get("sub", "")).strip()[:64],
            }
        )
    return out


def _normalize_details(raw: Any) -> list[dict[str, str]]:
    if not isinstance(raw, list):
        return []
    out: list[dict[str, str]] = []
    for item in raw[:20]:
        if not isinstance(item, dict):
            continue
        out.append(
            {
                "label": str(item.get("label", "")).strip()[:64],
                "value": str(item.get("value", "")).strip()[:500],
            }
        )
    return out


def normalize_event_payload(raw: dict[str, Any], now: int | None = None) -> tuple[dict[str, Any] | None, str]:
    """Validate and normalize a /v1/events JSON payload."""
    if not isinstance(raw, dict):
        return None, "Payload must be a JSON object."
    ts = int(time.time() if now is None else now)
    source = str(raw.get("source", "")).strip().lower()[:64]
    title = str(raw.get("title", "")).strip()[:240]
    if not source:
        return None, "Missing required field: source."
    if not title:
        return None, "Missing required field: title."

    state = str(raw.get("state", "firing")).strip().lower()
    if state not in VALID_STATES:
        return None, f"Invalid state '{state}'. Must be one of: {', '.join(VALID_STATES)}."

    default_sev = "recovery" if state == "resolved" else ("info" if state == "tick" else "warning")
    severity = str(raw.get("severity") or default_sev).strip().lower()
    if severity not in VALID_SEVERITIES:
        return None, f"Invalid severity '{severity}'. Must be one of: {', '.join(VALID_SEVERITIES)}."

    legacy_notified = raw.get("legacy_notified", True)
    if not isinstance(legacy_notified, bool):
        legacy_notified = bool(legacy_notified)

    return (
        {
            "source": source,
            "dedup_key": str(raw.get("dedup_key") or "").strip()[:240],
            "state": state,
            "severity": severity,
            "title": title,
            "host": str(raw.get("host") or "").strip()[:128],
            "check_name": str(raw.get("check_name") or "").strip()[:128],
            "address": str(raw.get("address") or "").strip()[:128],
            "output": str(raw.get("output") or "").strip()[:8000],
            "kpis": _normalize_kpis(raw.get("kpis")),
            "details": _normalize_details(raw.get("details")),
            "deep_link_url": _safe_url(raw.get("deep_link_url")),
            "html_body": str(raw.get("html_body") or "")[:65536],
            "plain_body": str(raw.get("plain_body") or "")[:32768],
            "legacy_notified": legacy_notified,
            "occurred_at": _parse_epoch(raw.get("occurred_at"), ts),
        },
        "",
    )


def normalize_grafana_webhook(payload: dict[str, Any], now: int | None = None) -> list[dict[str, Any]]:
    """Normalize Grafana Unified Alerting webhook payload into /v1/events payloads."""
    ts = int(time.time() if now is None else now)
    top_status = str(payload.get("status", "firing")).strip().lower()
    alerts = payload.get("alerts")
    if not isinstance(alerts, list) or not alerts:
        alerts = [payload]

    events: list[dict[str, Any]] = []
    for alert in alerts:
        if not isinstance(alert, dict):
            continue
        labels = alert.get("labels") if isinstance(alert.get("labels"), dict) else {}
        annotations = alert.get("annotations") if isinstance(alert.get("annotations"), dict) else {}
        raw_status = str(alert.get("status", top_status)).strip().lower()
        state = "resolved" if raw_status == "resolved" else "firing"

        raw_sev = str(labels.get("severity") or ("recovery" if state == "resolved" else "warning")).lower()
        if state == "resolved":
            severity = "recovery"
        elif raw_sev in VALID_SEVERITIES:
            severity = raw_sev
        elif raw_sev in ("error", "page", "high"):
            severity = "critical"
        else:
            severity = "warning"

        alertname = str(labels.get("alertname") or "Grafana Alert").strip()
        fingerprint = str(alert.get("fingerprint") or "").strip()
        dedup_key = f"grafana:{fingerprint or alertname.lower()}"
        title = str(
            annotations.get("summary")
            or annotations.get("subject_value")
            or alertname
        ).strip()[:240]
        host = str(labels.get("instance") or labels.get("host") or labels.get("nodename") or "").strip()
        output = str(
            annotations.get("description")
            or alert.get("valueString")
            or payload.get("message")
            or ""
        ).strip()
        deep_link = _safe_url(
            alert.get("panelURL") or alert.get("dashboardURL") or alert.get("generatorURL") or payload.get("externalURL")
        )

        kpis = [
            {"label": "STATE", "value": "RESOLVED" if state == "resolved" else "FIRING", "sub": severity.upper()},
        ]
        if labels.get("grafana_folder"):
            kpis.append({"label": "FOLDER", "value": str(labels["grafana_folder"])[:24], "sub": "Grafana"})
        if alert.get("values") and isinstance(alert["values"], dict):
            first_k, first_v = next(iter(alert["values"].items()))
            kpis.append({"label": str(first_k).upper()[:16], "value": str(first_v)[:24], "sub": "Metric"})

        details = [{"label": str(k), "value": str(v)} for k, v in sorted(labels.items())[:12]]
        ts_field = alert.get("endsAt") if state == "resolved" else alert.get("startsAt")
        events.append(
            {
                "source": "grafana",
                "dedup_key": dedup_key,
                "state": state,
                "severity": severity,
                "title": title,
                "host": host,
                "check_name": alertname,
                "address": "",
                "output": output,
                "kpis": kpis[:3],
                "details": details,
                "deep_link_url": deep_link,
                "legacy_notified": True,
                "occurred_at": _parse_epoch(ts_field, ts),
            }
        )
    return events


def normalize_graylog_webhook(payload: dict[str, Any], now: int | None = None) -> dict[str, Any]:
    """Normalize Graylog HTTP notification JSON into a /v1/events payload."""
    ts = int(time.time() if now is None else now)
    event_def_id = str(payload.get("event_definition_id") or "unknown").strip()
    event_def_title = str(
        payload.get("event_definition_title") or payload.get("event_definition_description") or "Graylog Event"
    ).strip()
    event = payload.get("event") if isinstance(payload.get("event"), dict) else {}
    group_by = event.get("group_by_fields") if isinstance(event.get("group_by_fields"), dict) else {}
    group_key = (
        "|".join(f"{k}={group_by[k]}" for k in sorted(group_by))
        if group_by
        else str(event.get("source") or event.get("id") or "default")
    )
    host = str(group_by.get("source") or event.get("source") or "graylog").strip()
    app = str(group_by.get("application_name") or "").strip()

    backlog_lines: list[str] = []
    backlog = payload.get("backlog")
    if isinstance(backlog, list):
        for entry in backlog[:5]:
            if isinstance(entry, dict):
                stamp = str(entry.get("timestamp") or "").strip()
                msg = str(entry.get("message") or "").strip()
                line = f"{stamp} {msg}".strip() if stamp else msg
                if line:
                    backlog_lines.append(line[:280])
            elif entry:
                backlog_lines.append(str(entry)[:280])

    msg_summary = str(event.get("message") or "").strip()
    output_parts = [p for p in (msg_summary, "\n".join(backlog_lines)) if p]
    output = "\n".join(output_parts) if output_parts else event_def_title

    kpis = [{"label": "SOURCE", "value": host[:24], "sub": app[:24] or "Graylog"}]
    if backlog_lines:
        kpis.append({"label": "BACKLOG", "value": str(len(backlog or backlog_lines)), "sub": "samples shown"})

    details = [{"label": "Event Definition", "value": event_def_title}]
    for k, v in sorted(group_by.items())[:8]:
        details.append({"label": str(k), "value": str(v)})

    deep_link = _safe_url(
        event.get("replay_info") or payload.get("url") or os.environ.get("GRAYLOG_PUBLIC_URL", "")
    )
    return {
        "source": "graylog",
        "dedup_key": f"graylog:{event_def_id}:{group_key}"[:240],
        "state": "firing",
        "severity": "warning",
        "title": f"{event_def_title} ({host}{'/' + app if app else ''})"[:240],
        "host": host,
        "check_name": app or event_def_title,
        "address": "",
        "output": output,
        "kpis": kpis[:3],
        "details": details,
        "deep_link_url": deep_link,
        "legacy_notified": True,
        "occurred_at": _parse_epoch(event.get("timestamp"), ts),
    }


def normalize_seerr_webhook(payload: dict[str, Any], now: int | None = None) -> dict[str, Any]:
    """Normalize Seerr webhook JSON into a /v1/events payload."""
    ts = int(time.time() if now is None else now)
    notif_type = str(payload.get("notification_type") or "UNKNOWN").strip().upper()
    subject = str(payload.get("subject") or f"Seerr {notif_type}").strip()[:240]
    message = str(payload.get("message") or "").strip()
    is_failed = notif_type == "MEDIA_FAILED"
    media = payload.get("media") if isinstance(payload.get("media"), dict) else {}
    media_type = str(media.get("media_type") or "").strip()
    details = [{"label": "Notification Type", "value": notif_type}]
    if media_type:
        details.append({"label": "Media Type", "value": media_type})
    return {
        "source": "seerr",
        "dedup_key": f"seerr:{notif_type}:{subject.lower()}"[:240] if is_failed else "",
        "state": "firing" if is_failed else "tick",
        "severity": "warning" if is_failed else "info",
        "title": subject,
        "host": "seerr",
        "check_name": notif_type,
        "address": "",
        "output": message or subject,
        "kpis": [{"label": "EVENT", "value": notif_type[:20], "sub": media_type or "Seerr"}],
        "details": details,
        "deep_link_url": _safe_url(os.environ.get("SEERR_PUBLIC_URL", "")),
        "legacy_notified": True,
        "occurred_at": ts,
    }


class SlidingRateLimiter:
    """In-memory per-IP sliding window rate limiter."""

    def __init__(self, max_requests: int = PAIR_RATE_LIMIT_MAX, window_sec: int = PAIR_RATE_LIMIT_WINDOW_SEC) -> None:
        self.max_requests = max_requests
        self.window_sec = window_sec
        self._lock = threading.Lock()
        self._buckets: dict[str, deque[float]] = {}

    def allow(self, key: str, now: float | None = None) -> bool:
        ts = time.time() if now is None else now
        cutoff = ts - self.window_sec
        with self._lock:
            dq = self._buckets.setdefault(key, deque())
            while dq and dq[0] <= cutoff:
                dq.popleft()
            if len(dq) >= self.max_requests:
                return False
            dq.append(ts)
            return True


@dataclass(frozen=True)
class Config:
    listen_host: str = "0.0.0.0"
    listen_port: int = 8080
    data_dir: str = "/data"
    db_path: str = "/data/alert_hub.db"
    routing_path: str = "/config/routing.yaml"
    recipients_path: str = "/config/recipients.yaml"
    public_url: str = "http://localhost:8080"
    require_auth_email: bool = True
    timer_interval_sec: float = 1.0

    @classmethod
    def from_env(cls) -> "Config":
        data_dir = os.environ.get("DATA_DIR", "/data")
        return cls(
            listen_host=os.environ.get("LISTEN_HOST", "0.0.0.0"),
            listen_port=int(os.environ.get("LISTEN_PORT", "8080")),
            data_dir=data_dir,
            db_path=os.environ.get("DB_PATH", os.path.join(data_dir, "alert_hub.db")),
            routing_path=os.environ.get("ROUTING_PATH", "/config/routing.yaml"),
            recipients_path=os.environ.get("RECIPIENTS_PATH", "/config/recipients.yaml"),
            public_url=os.environ.get("PUBLIC_URL", "http://localhost:8080").rstrip("/"),
            require_auth_email=_parse_bool(os.environ.get("REQUIRE_AUTH_EMAIL"), True),
            timer_interval_sec=float(os.environ.get("TIMER_INTERVAL_SEC", "1.0")),
        )


class AlertHubApp:
    """Core orchestration service shared by HTTP handler and timer worker."""

    def __init__(
        self,
        config: Config,
        *,
        routing: RoutingEngine | None = None,
        storage: AlertStorage | None = None,
        fcm: FcmClient | None = None,
        tasks: GoogleTasksClient | None = None,
        emailer: AlertEmailer | None = None,
    ) -> None:
        self.config = config
        self.routing = routing or RoutingEngine(config.routing_path)
        self.storage = storage or AlertStorage(config.db_path)
        self.fcm = fcm or FcmClient()
        self.tasks = tasks or GoogleTasksClient()
        self.emailer = emailer or AlertEmailer(recipients_path=config.recipients_path)
        self.pair_limiter = SlidingRateLimiter()
        self._stop_event = threading.Event()
        self._worker_thread: threading.Thread | None = None

    def start_worker(self) -> None:
        if self._worker_thread is not None and self._worker_thread.is_alive():
            return
        self._stop_event.clear()
        self._worker_thread = threading.Thread(target=self._worker_loop, name="timer-worker", daemon=True)
        self._worker_thread.start()

    def stop_worker(self) -> None:
        self._stop_event.set()
        if self._worker_thread is not None:
            self._worker_thread.join(timeout=5.0)

    def _worker_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                self.process_due_timers()
            except Exception:
                LOGGER.exception("Timer worker cycle failed")
            self._stop_event.wait(self.config.timer_interval_sec)

    def _subtitle_for(self, incident: dict[str, Any]) -> str:
        return str(incident.get("host") or "").strip()

    def _dispatch_fcm_all(
        self, incident: dict[str, Any], event_id: str, push_action: str, *, now: int | None = None
    ) -> list[dict[str, Any]]:
        devices = self.storage.list_devices(active_only=True)
        results: list[dict[str, Any]] = []
        if not devices:
            # Record one unconfigured/no_devices log entry for visibility.
            self.storage.log_delivery(
                "fcm",
                "no_devices" if self.fcm.is_configured() else "fcm_unconfigured",
                event_id=event_id,
                incident_id=incident["incident_id"],
                detail=f"action={push_action}",
                now=now,
            )
            return results
        ch_meta = self.routing.channel_meta().get(incident["channel_id"]) or {}
        group_mode = str(ch_meta.get("group_mode") or "individual")
        for dev in devices:
            res = self.fcm.send_data(
                dev["fcm_token"],
                event_id=event_id,
                incident_id=incident["incident_id"],
                dedup_key=incident["dedup_key"],
                push_action=push_action,
                channel_id=incident["channel_id"],
                channel_label=incident["channel_label"],
                group_mode=group_mode,
                tier=incident["tier"],
                severity=incident["severity"],
                state=incident["state"],
                title=incident["title"],
                subtitle=self._subtitle_for(incident),
                host=incident["host"],
                output=incident["output"],
                deep_link_url=incident["deep_link_url"],
                occurred_at=incident["updated_at"] or incident["opened_at"],
            )
            self.storage.record_receipt_sent(event_id, dev["device_id"], now=now)
            self.storage.log_delivery(
                "fcm",
                res["status"],
                event_id=event_id,
                incident_id=incident["incident_id"],
                recipient_key=dev["device_id"],
                detail=f"action={push_action} priority={res['priority']}",
                now=now,
            )
            results.append(res)
        return results

    def _dispatch_external(
        self,
        incident: dict[str, Any],
        event_id: str,
        *,
        reason: str,
        kinds: tuple[str, ...],
        mode_override: str | None = None,
        now: int | None = None,
    ) -> list[dict[str, Any]]:
        mode = mode_override or self.routing.effective_channel_policy(incident["channel_id"])["hub_external_mode"]
        recipients = incident.get("recipients") or []
        results = self.emailer.dispatch(mode, recipients, incident, reason=reason, kinds=kinds)
        for item in results:
            self.storage.log_delivery(
                "shadow" if item["status"] == "SHADOW_SUPPRESSED" else item["kind"],
                item["status"],
                event_id=event_id,
                incident_id=incident["incident_id"],
                recipient_key=item["recipient_key"],
                detail=item.get("detail", ""),
                now=now,
            )
        return results

    def ingest_normalized(self, normalized: dict[str, Any], now: int | None = None) -> dict[str, Any]:
        ts = int(time.time() if now is None else now)
        match = self.routing.match(normalized)
        policy = self.routing.effective_channel_policy(match.channel_id)
        effective_normalized = (
            {**normalized, "legacy_notified": False}
            if policy["suppress_legacy"] and normalized.get("legacy_notified", True)
            else normalized
        )
        result = self.storage.ingest_event(effective_normalized, match, now=ts)
        incident = result["incident"]
        event_id = result["event_id"]
        actions = result["actions"]

        if actions["cancel_timers"]:
            self.storage.cancel_timers(incident["incident_id"], actions["cancel_timers"], now=ts)

        if actions["schedule_flap_hold"] and match.flap_hold_sec > 0:
            self.storage.create_timer(
                "flap_hold",
                incident["incident_id"],
                event_id,
                ts + match.flap_hold_sec,
                payload={"flap_hold_sec": match.flap_hold_sec},
                now=ts,
            )

        if actions["send_fcm"]:
            self._dispatch_fcm_all(incident, event_id, actions["push_action"], now=ts)

        if actions["send_urgent_external"] and policy["hub_urgent_external"]:
            self._dispatch_external(
                incident,
                event_id,
                reason="urgent_fanout",
                kinds=("email", "sms"),
                mode_override=policy["hub_external_mode"],
                now=ts,
            )

        if actions["schedule_ack_timeout"] and policy["hub_fallback_email"]:
            self.storage.create_timer(
                "receipt_ack_timeout",
                incident["incident_id"],
                event_id,
                ts + self.routing.receipt_ack_timeout_sec,
                payload={"event_id": event_id},
                now=ts,
            )

        return {
            "ok": True,
            "event_id": event_id,
            "incident_id": result["incident_id"],
            "channel_id": result["channel_id"],
            "tier": result["tier"],
            "disposition": result["disposition"],
            "fallback_mode": policy["fallback_mode"],
            "suppress_legacy": policy["suppress_legacy"],
        }

    def process_due_timers(self, now: float | None = None) -> int:
        ts = time.time() if now is None else float(now)
        ts_int = int(ts)
        due = self.storage.claim_due_timers(now=ts)
        handled = 0
        for timer in due:
            handled += 1
            t_type = timer["timer_type"]
            inc = self.storage.get_incident_by_any_id(timer["incident_id"], include_bodies=True)
            if inc is None:
                continue

            if t_type == "flap_hold":
                if inc["state"] != "firing" or inc["acked_at"] is not None:
                    continue
                if inc["snoozed_until"] is not None and inc["snoozed_until"] > ts_int:
                    continue
                muted, _ = self.storage.is_muted(inc["channel_id"], inc["dedup_key"], now=ts_int)
                if muted:
                    continue
                updated = self.storage.mark_incident_dispatched(
                    inc["incident_id"], "Flap hold expired; push dispatched", now=ts_int
                )
                if updated is None:
                    continue
                self._dispatch_fcm_all(updated, updated["latest_event_id"], "notify", now=ts_int)
                if self.routing.effective_channel_policy(updated["channel_id"])["hub_fallback_email"]:
                    self.storage.create_timer(
                        "receipt_ack_timeout",
                        updated["incident_id"],
                        updated["latest_event_id"],
                        ts_int + self.routing.receipt_ack_timeout_sec,
                        payload={"event_id": updated["latest_event_id"]},
                        now=ts_int,
                    )

            elif t_type == "snooze_until":
                if inc["state"] != "firing" or inc["acked_at"] is not None:
                    continue
                updated = self.storage.mark_incident_dispatched(
                    inc["incident_id"], "Snooze expired; resurfaced", now=ts_int
                )
                if updated is None:
                    continue
                self._dispatch_fcm_all(updated, updated["latest_event_id"], "notify", now=ts_int)
                if self.routing.effective_channel_policy(updated["channel_id"])["hub_fallback_email"]:
                    self.storage.create_timer(
                        "receipt_ack_timeout",
                        updated["incident_id"],
                        updated["latest_event_id"],
                        ts_int + self.routing.receipt_ack_timeout_sec,
                        payload={"event_id": updated["latest_event_id"]},
                        now=ts_int,
                    )

            elif t_type == "receipt_ack_timeout":
                if inc["state"] != "firing" or inc["acked_at"] is not None:
                    continue
                if inc["snoozed_until"] is not None and inc["snoozed_until"] > ts_int:
                    continue
                event_id = timer["event_id"] or inc["latest_event_id"]
                if self.storage.has_acked_receipt(event_id):
                    continue
                policy = self.routing.effective_channel_policy(inc["channel_id"])
                if not policy["hub_fallback_email"]:
                    continue
                self._dispatch_external(
                    inc,
                    event_id,
                    reason="receipt_ack_timeout",
                    kinds=("email",),
                    mode_override=policy["hub_external_mode"],
                    now=ts_int,
                )
                self.storage.append_timeline(
                    inc["incident_id"],
                    (
                        "Fallback email shadow-suppressed (no phone ACK)"
                        if policy["hub_external_mode"] != "cutover_live"
                        else "Fallback email sent (no phone ACK)"
                    ),
                    ts=ts_int,
                )
        return handled

    def perform_phone_action(
        self, incident_or_event_id: str, action: str, *, snooze_minutes: int = 60, now: int | None = None
    ) -> dict[str, Any] | None:
        ts = int(time.time() if now is None else now)
        action = action.strip().lower()
        if action not in ("ack", "unack", "snooze", "unsnooze", "silence_30m", "task"):
            raise ValueError(f"Unsupported action '{action}'.")

        extra: dict[str, Any] = {}
        if action == "task":
            inc_pre = self.storage.get_incident_by_any_id(incident_or_event_id, include_bodies=True)
            if inc_pre is None:
                return None
            notes_parts = [
                f"Source: {inc_pre['source']}",
                f"Host: {inc_pre['host']}" if inc_pre["host"] else "",
                f"Output: {inc_pre['output']}" if inc_pre["output"] else "",
                f"Link: {inc_pre['deep_link_url']}" if inc_pre["deep_link_url"] else "",
            ]
            task_result = self.tasks.create_task(
                inc_pre["title"], "\n".join(p for p in notes_parts if p)
            )
            extra.update(task_result)

        updated = self.storage.perform_action(
            incident_or_event_id, action, snooze_minutes=snooze_minutes, now=ts
        )
        if updated is None:
            return None

        if action in ("ack", "snooze", "silence_30m", "task"):
            self._dispatch_fcm_all(updated, updated["latest_event_id"], "cancel", now=ts)

        return {"ok": True, "action": action, "incident": updated, **extra}


def _match_route(path: str, pattern: str) -> re.Match[str] | None:
    return re.fullmatch(pattern, path)


def make_handler(app: AlertHubApp):
    class AlertHubHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt: str, *args: Any) -> None:
            LOGGER.info("%s - %s", self.address_string(), fmt % args)

        def _send_bytes(
            self,
            status: int,
            body: bytes,
            content_type: str,
            *,
            extra_headers: dict[str, str] | None = None,
            cache_control: str = "no-store",
        ) -> None:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("X-Frame-Options", "DENY")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Cache-Control", cache_control)
            if extra_headers:
                for key, val in extra_headers.items():
                    self.send_header(key, val)
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def _send_json(self, status: int, payload: dict[str, Any]) -> None:
            body = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
            self._send_bytes(status, body, "application/json; charset=utf-8")

        def _read_body_json(self) -> tuple[dict[str, Any] | None, str | None, int]:
            raw_len = self.headers.get("Content-Length")
            if raw_len is None:
                return {}, None, 200
            try:
                length = int(raw_len)
            except ValueError:
                return None, "Invalid Content-Length.", HTTPStatus.BAD_REQUEST
            if length < 0 or length > MAX_BODY_BYTES:
                return None, "Request body too large.", HTTPStatus.REQUEST_ENTITY_TOO_LARGE
            raw = self.rfile.read(length) if length > 0 else b""
            if not raw.strip():
                return {}, None, 200
            try:
                parsed = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, ValueError) as exc:
                return None, f"Invalid JSON: {exc}", HTTPStatus.BAD_REQUEST
            if not isinstance(parsed, dict):
                return None, "JSON body must be an object.", HTTPStatus.BAD_REQUEST
            return parsed, None, 200

        def _require_private_peer(self) -> bool:
            peer_ip = self.client_address[0] if self.client_address else ""
            if not is_private_client_ip(peer_ip):
                self._send_json(HTTPStatus.FORBIDDEN, {"ok": False, "error": "Private network only."})
                return False
            return True

        def _client_ip_for_rate_limit(self) -> str:
            peer = self.client_address[0] if self.client_address else "unknown"
            if is_private_client_ip(peer):
                real_ip = (self.headers.get("X-Real-IP") or "").strip()
                if real_ip:
                    return real_ip
            return peer

        def _require_bearer_device(self) -> dict[str, Any] | None:
            auth = self.headers.get("Authorization") or ""
            scheme, _, token = auth.partition(" ")
            if scheme.lower() != "bearer" or not token.strip():
                self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "Missing Bearer token."})
                return None
            device = app.storage.verify_device_token(token.strip())
            if device is None:
                self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "Invalid device token."})
                return None
            return device

        def _require_mobile_admin(self) -> dict[str, Any] | None:
            device = self._require_bearer_device()
            if device is None:
                return None
            if not app.routing.mobile_config_enabled:
                self._send_json(
                    HTTPStatus.FORBIDDEN,
                    {
                        "ok": False,
                        "error": "Mobile configuration is disabled. Enable it in the Alert Hub web UI.",
                    },
                )
                return None
            if not device.get("is_admin"):
                self._send_json(
                    HTTPStatus.FORBIDDEN,
                    {
                        "ok": False,
                        "error": "Mobile Admin is not enabled for this device. Enable it in the Alert Hub web UI.",
                    },
                )
                return None
            return device

        def _send_test_push_kind(self, kind: str) -> None:
            now_ts = int(time.time())
            templates = {
                "urgent": {
                    "source": "app",
                    "dedup_key": "test:alerthub:sample",
                    "state": "firing",
                    "severity": "critical",
                    "title": "Test Urgent Alert - Sample Critical",
                    "host": "srv-01.example.com",
                    "output": "Sample urgent high-priority test push from Alert Hub.",
                    "kpis": [{"label": "LEVEL", "value": "CRIT", "sub": "sample"}],
                    "deep_link_url": f"{app.config.public_url}/status",
                    "occurred_at": now_ts,
                },
                "active_autoclear": {
                    "source": "nagios",
                    "dedup_key": "test:alerthub:sample",
                    "state": "firing",
                    "severity": "warning",
                    "title": "Test Auto-Clear Alert - Sample Check",
                    "host": "srv-01.example.com",
                    "check_name": "TEST_CHECK",
                    "output": "Sample warning alert. Send 'cancel' to verify auto-clear.",
                    "kpis": [{"label": "STATE", "value": "WARNING", "sub": "test"}],
                    "deep_link_url": f"{app.config.public_url}/status",
                    "occurred_at": now_ts,
                },
                "cancel": {
                    "source": "nagios",
                    "dedup_key": "test:alerthub:sample",
                    "state": "resolved",
                    "severity": "recovery",
                    "title": "Test Recovery - Sample Check OK",
                    "host": "srv-01.example.com",
                    "check_name": "TEST_CHECK",
                    "output": "Sample recovery event clearing test notification.",
                    "deep_link_url": f"{app.config.public_url}/status",
                    "occurred_at": now_ts,
                },
                "silent_tick": {
                    "source": "media",
                    "state": "tick",
                    "severity": "info",
                    "title": "Test Silent Tick - Sample Event",
                    "host": "media-01.example.com",
                    "output": "Sample silent tick stored without waking the phone.",
                    "deep_link_url": f"{app.config.public_url}/status",
                    "occurred_at": now_ts,
                },
            }
            sample = templates.get(kind)
            if sample is None:
                self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": f"Unknown kind '{kind}'."})
                return
            normalized, _ = normalize_event_payload(sample, now=now_ts)
            res = app.ingest_normalized(normalized, now=now_ts)
            self._send_json(HTTPStatus.OK, res)

        def _require_admin(self, *, mutating: bool = False) -> str | None:
            email = (
                self.headers.get("X-Forwarded-Email")
                or self.headers.get("X-Email")
                or ""
            ).strip()
            if app.config.require_auth_email and not email:
                self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "Authentication required."})
                return None
            if mutating:
                if (self.headers.get("X-Requested-With") or "").strip() != "alert-hub-ui":
                    self._send_json(HTTPStatus.FORBIDDEN, {"ok": False, "error": "Missing CSRF header."})
                    return None
            return email or "local-dev"

        def do_GET(self) -> None:
            parsed = urllib.parse.urlsplit(self.path)
            path = parsed.path
            query = urllib.parse.parse_qs(parsed.query)

            if path == "/":
                self._send_bytes(
                    HTTPStatus.FOUND,
                    b"",
                    "text/plain; charset=utf-8",
                    extra_headers={"Location": "/config"},
                )
                return

            if path in ("/config", "/status"):
                html_bytes = UI_HTML_PATH.read_bytes()
                self._send_bytes(HTTPStatus.OK, html_bytes, "text/html; charset=utf-8", cache_control="no-cache")
                return

            if path in ("/favicon.svg", "/api/v1/favicon.svg"):
                self._send_bytes(
                    HTTPStatus.OK,
                    FAVICON_SVG_PATH.read_bytes(),
                    "image/svg+xml",
                    cache_control="public, max-age=86400",
                )
                return

            if path == "/favicon.ico":
                self._send_bytes(
                    HTTPStatus.OK,
                    FAVICON_ICO_PATH.read_bytes(),
                    "image/x-icon",
                    cache_control="public, max-age=86400",
                )
                return

            if path == "/apple-touch-icon.png":
                self._send_bytes(
                    HTTPStatus.OK,
                    APPLE_TOUCH_ICON_PATH.read_bytes(),
                    "image/png",
                    cache_control="public, max-age=86400",
                )
                return

            if path == "/api/v1/health":
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "server_time": int(time.time()),
                        "mode": app.routing.mode,
                        "fcm_configured": app.fcm.is_configured(),
                        "tasks_api_configured": app.tasks.is_configured(),
                    },
                )
                return

            if path == "/api/v1/privacy":
                privacy_html = (
                    "<!doctype html>"
                    "<html lang=\"en\"><head><meta charset=\"utf-8\">"
                    "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                    "<title>Alert Hub Privacy Policy</title>"
                    "<link rel=\"icon\" type=\"image/svg+xml\" href=\"/api/v1/favicon.svg\">"
                    "<style>"
                    "body{margin:0;background:#0f172a;color:#e2e8f0;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;line-height:1.6;}"
                    ".wrap{max-width:720px;margin:0 auto;padding:32px 20px;}"
                    ".card{background:#1e293b;border:1px solid #334155;border-left:6px solid #10b981;border-radius:12px;padding:24px;}"
                    "h1{margin:0 0 8px 0;font-size:24px;color:#f8fafc;}"
                    "h2{margin:22px 0 8px 0;font-size:16px;color:#f8fafc;}"
                    "p,li{font-size:14px;color:#cbd5e1;}"
                    ".meta{font-size:12px;color:#94a3b8;margin-bottom:18px;}"
                    "a{color:#38bdf8;}"
                    "code{font-family:ui-monospace,Menlo,Consolas,monospace;background:#0f172a;padding:2px 6px;border-radius:5px;color:#e2e8f0;}"
                    "</style></head><body><div class=\"wrap\"><div class=\"card\">"
                    "<h1>Alert Hub Privacy Policy</h1>"
                    "<div class=\"meta\">Package: <code>com.impostorlabs.alerthub</code> &middot; Developer: Impostor Labs &middot; Contact: <a href=\"mailto:impostor.labs@gmail.com\">impostor.labs@gmail.com</a></div>"
                    "<p>Alert Hub is a companion Android client for a private, self-hosted Alert Hub alert routing server. It connects only to the server you explicitly pair with.</p>"
                    "<h2>Information Processed</h2><ul>"
                    "<li><strong>Pairing credentials:</strong> A short-lived pairing code exchanges for a device Bearer token stored only on your device and your paired self-hosted server.</li>"
                    "<li><strong>Push notification token:</strong> When Firebase Cloud Messaging (FCM) is configured on your server, your device FCM registration token is sent solely to your paired self-hosted server to deliver alert notifications.</li>"
                    "<li><strong>Delivery and health telemetry:</strong> Delivery receipt timestamps, battery percentage, and Android battery optimization status are sent solely to your paired self-hosted server to support dead-man fallback routing.</li>"
                    "<li><strong>Optional Google Tasks handoff:</strong> Only when you explicitly tap a task action does the app send an alert summary to your paired server or open the Google Tasks app on your device via an Android share intent.</li>"
                    "</ul>"
                    "<h2>No Ads, Analytics, or Third-Party Sharing</h2>"
                    "<p>Alert Hub includes no advertising SDKs, no analytics SDKs, and no tracking libraries. Impostor Labs does not sell, rent, or share user data with third parties. Alert payloads stay between your device and your self-hosted Alert Hub server (except transient push transport through Google Firebase Cloud Messaging when enabled).</p>"
                    "<h2>Data Retention and Deletion</h2>"
                    "<p>You can unpair your device and remove local tokens at any time in the app Settings screen. To revoke server-side device records or request deletion, unpair in your Alert Hub status page or email <a href=\"mailto:impostor.labs@gmail.com\">impostor.labs@gmail.com</a>.</p>"
                    "</div></div></body></html>"
                )
                self._send_bytes(
                    HTTPStatus.OK,
                    privacy_html.encode("utf-8"),
                    "text/html; charset=utf-8",
                    cache_control="public, max-age=300",
                )
                return

            if path.startswith("/v1/open-check/"):
                if not self._require_private_peer():
                    return
                dedup_key = urllib.parse.unquote(path[len("/v1/open-check/"):]).strip()
                if not dedup_key:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Missing dedup_key."})
                    return
                self._send_json(HTTPStatus.OK, app.storage.open_check(dedup_key))
                return

            if path.startswith("/v1/"):
                if not self._require_private_peer():
                    return
                self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Not found."})
                return

            if path == "/api/v1/sync":
                device = self._require_bearer_device()
                if device is None:
                    return
                try:
                    since = int((query.get("since") or ["0"])[0])
                    limit = int((query.get("limit") or ["200"])[0])
                except ValueError:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Invalid query params."})
                    return
                payload = app.storage.sync_payload(
                    app.routing.channel_meta(), since=since, limit=limit
                )
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "server_time": int(time.time()),
                        "firebase_config": app.fcm.get_client_config(),
                        "mobile_config_allowed": bool(
                            app.routing.mobile_config_enabled and device.get("is_admin")
                        ),
                        **payload,
                    },
                )
                return

            if path == "/api/v1/config":
                if self._require_mobile_admin() is None:
                    return
                routing_cfg, routing_yaml = app.routing.snapshot()
                sync = app.storage.sync_payload(app.routing.channel_meta(), since=0, limit=1)
                recipients = summarize_recipients_masked(app.emailer.load_recipients())
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "server_time": int(time.time()),
                        "mode": app.routing.mode,
                        "routing": routing_cfg,
                        "routing_yaml": routing_yaml,
                        "channels": sync["channels"],
                        "recipients": recipients,
                        "fcm_configured": app.fcm.is_configured(),
                        "tasks_api_configured": app.tasks.is_configured(),
                    },
                )
                return

            m_evt = _match_route(path, r"/api/v1/events/([^/]+)")
            if m_evt:
                device = self._require_bearer_device()
                if device is None:
                    return
                target_id = urllib.parse.unquote(m_evt.group(1))
                inc = app.storage.get_incident_by_any_id(target_id, include_bodies=True)
                if inc is None:
                    self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Event not found."})
                    return
                self._send_json(HTTPStatus.OK, {"ok": True, **inc})
                return

            if path == "/api/admin/state":
                if self._require_admin(mutating=False) is None:
                    return
                routing_cfg, routing_yaml = app.routing.snapshot()
                sync = app.storage.sync_payload(app.routing.channel_meta(), since=0, limit=1)
                devices_safe = [
                    {k: v for k, v in d.items() if k != "fcm_token"}
                    for d in app.storage.list_devices(active_only=True)
                ]
                recipients = summarize_recipients_masked(app.emailer.load_recipients())
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "server_time": int(time.time()),
                        "mode": app.routing.mode,
                        "routing": routing_cfg,
                        "routing_yaml": routing_yaml,
                        "channels": sync["channels"],
                        "devices": devices_safe,
                        "recipients": recipients,
                        "fcm_configured": app.fcm.is_configured(),
                        "tasks_api_configured": app.tasks.is_configured(),
                        "recent_events": app.storage.list_recent_events(100),
                        "mailgun_7d_stats": app.storage.stats_7d(),
                    },
                )
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Not found."})

        def do_POST(self) -> None:
            parsed = urllib.parse.urlsplit(self.path)
            path = parsed.path

            if path == "/v1/events":
                if not self._require_private_peer():
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                normalized, norm_err = normalize_event_payload(body)
                if norm_err or normalized is None:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": norm_err})
                    return
                res = app.ingest_normalized(normalized)
                self._send_json(HTTPStatus.ACCEPTED, res)
                return

            if path == "/v1/ingest/grafana":
                if not self._require_private_peer():
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                processed = []
                for raw_evt in normalize_grafana_webhook(body):
                    normalized, norm_err = normalize_event_payload(raw_evt)
                    if normalized and not norm_err:
                        processed.append(app.ingest_normalized(normalized))
                self._send_json(
                    HTTPStatus.ACCEPTED,
                    {"ok": True, "count": len(processed), "processed": processed},
                )
                return

            if path == "/v1/ingest/graylog":
                if not self._require_private_peer():
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                normalized, norm_err = normalize_event_payload(normalize_graylog_webhook(body))
                if norm_err or normalized is None:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": norm_err})
                    return
                self._send_json(HTTPStatus.ACCEPTED, app.ingest_normalized(normalized))
                return

            if path == "/v1/ingest/seerr":
                if not self._require_private_peer():
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                normalized, norm_err = normalize_event_payload(normalize_seerr_webhook(body))
                if norm_err or normalized is None:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": norm_err})
                    return
                self._send_json(HTTPStatus.ACCEPTED, app.ingest_normalized(normalized))
                return

            if path.startswith("/v1/"):
                if not self._require_private_peer():
                    return
                self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Not found."})
                return

            if path == "/api/v1/pair":
                rl_key = self._client_ip_for_rate_limit()
                if not app.pair_limiter.allow(rl_key):
                    self._send_json(
                        HTTPStatus.TOO_MANY_REQUESTS,
                        {"ok": False, "error": "Too many pairing attempts. Try again in 1 minute."},
                    )
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                pair_code = str(body.get("pairing_code") or "").strip()
                device_name = str(body.get("device_name") or "Android Device").strip()
                app_version = str(body.get("app_version") or "").strip()
                redeemed = app.storage.redeem_pair_code(pair_code, device_name, app_version)
                if redeemed is None:
                    self._send_json(
                        HTTPStatus.UNAUTHORIZED,
                        {"ok": False, "error": "Invalid or expired pairing code."},
                    )
                    return
                device_id, device_token = redeemed
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "device_id": device_id,
                        "device_token": device_token,
                        "server_url": app.config.public_url,
                        "firebase_config": app.fcm.get_client_config(),
                    },
                )
                return

            if path == "/api/v1/devices/fcm":
                device = self._require_bearer_device()
                if device is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                fcm_token = body.get("fcm_token")
                battery = body.get("battery_pct")
                app.storage.update_device_fcm(
                    device["device_id"],
                    fcm_token=str(fcm_token) if isinstance(fcm_token, str) else None,
                    battery_pct=int(battery) if isinstance(battery, (int, float)) and not isinstance(battery, bool) else None,
                    power_save_mode=body.get("power_save_mode") if isinstance(body.get("power_save_mode"), bool) else None,
                    unrestricted_battery=body.get("unrestricted_battery") if isinstance(body.get("unrestricted_battery"), bool) else None,
                )
                self._send_json(HTTPStatus.OK, {"ok": True, "device_id": device["device_id"]})
                return

            m_rcpt = _match_route(path, r"/api/v1/receipts/([^/]+)")
            if m_rcpt:
                device = self._require_bearer_device()
                if device is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                event_id = urllib.parse.unquote(m_rcpt.group(1))
                battery = body.get("battery_pct")
                ack = app.storage.ack_receipt(
                    event_id,
                    device["device_id"],
                    client_action=str(body.get("client_action") or "displayed"),
                    battery_pct=int(battery) if isinstance(battery, (int, float)) and not isinstance(battery, bool) else None,
                    power_save_mode=body.get("power_save_mode") if isinstance(body.get("power_save_mode"), bool) else None,
                    unrestricted_battery=body.get("unrestricted_battery") if isinstance(body.get("unrestricted_battery"), bool) else None,
                )
                if ack is None:
                    self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Event not found."})
                    return
                self._send_json(HTTPStatus.OK, {"ok": True, **ack})
                return

            m_act = _match_route(path, r"/api/v1/events/([^/]+)/action")
            if m_act:
                device = self._require_bearer_device()
                if device is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                target_id = urllib.parse.unquote(m_act.group(1))
                action = str(body.get("action") or "").strip().lower()
                snooze_minutes = body.get("snooze_minutes", 60)
                try:
                    snooze_int = int(snooze_minutes)
                except (TypeError, ValueError):
                    snooze_int = 60
                try:
                    res = app.perform_phone_action(target_id, action, snooze_minutes=snooze_int)
                except ValueError as exc:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
                    return
                if res is None:
                    self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Incident/event not found."})
                    return
                self._send_json(HTTPStatus.OK, res)
                return

            if path == "/api/v1/config/validate":
                if self._require_mobile_admin() is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                candidate = body["yaml"] if isinstance(body.get("yaml"), str) else body
                norm, norm_yaml, diff, errors = app.routing.validate_candidate(candidate)
                if errors:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"valid": False, "errors": errors})
                    return
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "valid": True,
                        "diff": diff,
                        "normalized_yaml": norm_yaml,
                        "routing": norm,
                    },
                )
                return

            if path == "/api/v1/config/test":
                if self._require_mobile_admin() is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                candidate_cfg = None
                if "yaml" in body and isinstance(body["yaml"], str):
                    norm, _, _, errors = app.routing.validate_candidate(body["yaml"])
                    if errors:
                        self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "errors": errors})
                        return
                    candidate_cfg = norm
                elif "routing" in body and isinstance(body["routing"], dict):
                    norm, _, _, errors = app.routing.validate_candidate(body["routing"])
                    if errors:
                        self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "errors": errors})
                        return
                    candidate_cfg = norm
                if isinstance(body.get("event"), dict):
                    samples = [body["event"]]
                else:
                    samples = app.storage.list_recent_events(25)
                results = []
                for evt in samples:
                    match = app.routing.match(evt, candidate_config=candidate_cfg)
                    results.append(
                        {
                            "title": evt.get("title", ""),
                            "source": evt.get("source", ""),
                            "state": evt.get("state", "firing"),
                            "severity": evt.get("severity", "warning"),
                            "rule_id": match.rule_id,
                            "channel_id": match.channel_id,
                            "channel_label": match.channel_label,
                            "tier": match.tier,
                            "flap_hold_sec": match.flap_hold_sec,
                            "auto_clear_poll_sec": match.auto_clear_poll_sec,
                            "recipients": list(match.recipients),
                        }
                    )
                self._send_json(HTTPStatus.OK, {"ok": True, "matches": results})
                return

            if path == "/api/v1/test-push":
                device = self._require_mobile_admin()
                if device is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                kind = str(body.get("kind") or "active_autoclear").strip().lower()
                app.storage.log_delivery(
                    "audit",
                    "mobile_test_push",
                    recipient_key=device["device_id"],
                    detail=f"kind={kind} device={device['device_name']}",
                )
                self._send_test_push_kind(kind)
                return

            m_mob_mute = _match_route(path, r"/api/v1/channels/([^/]+)/mute")
            if m_mob_mute:
                device = self._require_mobile_admin()
                if device is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                channel_id = urllib.parse.unquote(m_mob_mute.group(1)).strip().lower()
                try:
                    minutes = int(body.get("minutes", 60))
                except (TypeError, ValueError):
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Invalid minutes."})
                    return
                minutes = max(0, min(10080, minutes))
                muted_until = app.storage.set_mute(
                    "channel", channel_id, minutes, reason=f"mobile_admin:{device['device_id']}"
                )
                app.storage.log_delivery(
                    "audit",
                    "mobile_channel_mute",
                    recipient_key=device["device_id"],
                    detail=f"channel={channel_id} minutes={minutes}",
                )
                self._send_json(
                    HTTPStatus.OK,
                    {"ok": True, "channel_id": channel_id, "muted_until": muted_until},
                )
                return

            if path == "/api/admin/routing/validate":
                if self._require_admin(mutating=True) is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                candidate = body["yaml"] if isinstance(body.get("yaml"), str) else body
                norm, norm_yaml, diff, errors = app.routing.validate_candidate(candidate)
                if errors:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"valid": False, "errors": errors})
                    return
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "valid": True,
                        "diff": diff,
                        "normalized_yaml": norm_yaml,
                        "routing": norm,
                    },
                )
                return

            if path == "/api/admin/routing/test":
                if self._require_admin(mutating=True) is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                candidate_cfg = None
                if "yaml" in body and isinstance(body["yaml"], str):
                    norm, _, _, errors = app.routing.validate_candidate(body["yaml"])
                    if errors:
                        self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "errors": errors})
                        return
                    candidate_cfg = norm
                elif "routing" in body and isinstance(body["routing"], dict):
                    norm, _, _, errors = app.routing.validate_candidate(body["routing"])
                    if errors:
                        self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "errors": errors})
                        return
                    candidate_cfg = norm

                if isinstance(body.get("event"), dict):
                    samples = [body["event"]]
                else:
                    samples = app.storage.list_recent_events(25)
                results = []
                for evt in samples:
                    match = app.routing.match(evt, candidate_config=candidate_cfg)
                    results.append(
                        {
                            "title": evt.get("title", ""),
                            "source": evt.get("source", ""),
                            "state": evt.get("state", "firing"),
                            "severity": evt.get("severity", "warning"),
                            "rule_id": match.rule_id,
                            "channel_id": match.channel_id,
                            "channel_label": match.channel_label,
                            "tier": match.tier,
                            "flap_hold_sec": match.flap_hold_sec,
                            "auto_clear_poll_sec": match.auto_clear_poll_sec,
                            "recipients": list(match.recipients),
                        }
                    )
                self._send_json(HTTPStatus.OK, {"ok": True, "matches": results})
                return

            if path == "/api/admin/pair-code":
                admin_email = self._require_admin(mutating=True)
                if admin_email is None:
                    return
                pair_code, expires_at = app.storage.create_pair_code(admin_email, ttl_sec=600)
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "pairing_code": pair_code,
                        "expires_at": expires_at,
                        "server_url": app.config.public_url,
                    },
                )
                return

            if path.startswith("/api/admin/devices/") and path.endswith("/revoke"):
                if self._require_admin(mutating=True) is None:
                    return
                device_id = urllib.parse.unquote(
                    path[len("/api/admin/devices/") : -len("/revoke")]
                ).strip()
                if not device_id or "/" in device_id:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Invalid device_id."})
                    return
                revoked = app.storage.revoke_device(device_id)
                if not revoked:
                    self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Device not found."})
                    return
                self._send_json(HTTPStatus.OK, {"ok": True, "device_id": device_id, "revoked": True})
                return

            if path.startswith("/api/admin/devices/") and path.endswith("/admin"):
                admin_email = self._require_admin(mutating=True)
                if admin_email is None:
                    return
                device_id = urllib.parse.unquote(
                    path[len("/api/admin/devices/") : -len("/admin")]
                ).strip()
                if not device_id or "/" in device_id:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Invalid device_id."})
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                raw_admin = body.get("is_admin")
                if not isinstance(raw_admin, bool):
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "is_admin must be a boolean."})
                    return
                updated = app.storage.set_device_admin(device_id, raw_admin)
                if not updated:
                    self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Device not found."})
                    return
                app.storage.log_delivery(
                    "audit",
                    "device_admin_updated",
                    recipient_key=device_id,
                    detail=f"is_admin={raw_admin} by={admin_email}",
                )
                self._send_json(HTTPStatus.OK, {"ok": True, "device_id": device_id, "is_admin": raw_admin})
                return

            if path == "/api/admin/test-push":
                if self._require_admin(mutating=True) is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                kind = str(body.get("kind") or "active_autoclear").strip().lower()
                self._send_test_push_kind(kind)
                return

            m_mute = _match_route(path, r"/api/admin/channels/([^/]+)/mute")
            if m_mute:
                if self._require_admin(mutating=True) is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                channel_id = urllib.parse.unquote(m_mute.group(1)).strip().lower()
                try:
                    minutes = int(body.get("minutes", 60))
                except (TypeError, ValueError):
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Invalid minutes."})
                    return
                minutes = max(0, min(10080, minutes))
                muted_until = app.storage.set_mute("channel", channel_id, minutes, reason="admin_ui")
                self._send_json(
                    HTTPStatus.OK,
                    {"ok": True, "channel_id": channel_id, "muted_until": muted_until},
                )
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Not found."})

        def do_PUT(self) -> None:
            parsed = urllib.parse.urlsplit(self.path)
            if parsed.path == "/api/v1/config":
                device = self._require_mobile_admin()
                if device is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                candidate: Any = body["yaml"] if isinstance(body.get("yaml"), str) else dict(body)
                if isinstance(candidate, dict):
                    # Master switch is strictly web-controlled; preserve server value.
                    candidate["mobile_config_enabled"] = app.routing.mobile_config_enabled
                norm, norm_yaml, diff, errors = app.routing.validate_candidate(candidate)
                if errors or norm is None or norm_yaml is None:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "errors": errors})
                    return
                if norm.get("mobile_config_enabled") != app.routing.mobile_config_enabled:
                    norm["mobile_config_enabled"] = app.routing.mobile_config_enabled
                    norm, norm_yaml, diff, errors = app.routing.validate_candidate(norm)
                    if errors or norm is None or norm_yaml is None:
                        self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "errors": errors})
                        return
                try:
                    saved_cfg, saved_yaml, saved_diff = app.routing.apply_candidate(norm_yaml, backup=True)
                except (OSError, ValueError) as exc:
                    self._send_json(
                        HTTPStatus.INTERNAL_SERVER_ERROR,
                        {"ok": False, "error": f"Failed to write routing.yaml: {exc}"},
                    )
                    return
                app.storage.log_delivery(
                    "audit",
                    "mobile_config_saved",
                    recipient_key=device["device_id"],
                    detail=f"device={device['device_name']} mode={saved_cfg['mode']}",
                )
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "mode": saved_cfg["mode"],
                        "routing": saved_cfg,
                        "routing_yaml": saved_yaml,
                        "diff": saved_diff,
                    },
                )
                return

            if parsed.path == "/api/admin/routing":
                if self._require_admin(mutating=True) is None:
                    return
                body, err, code = self._read_body_json()
                if err or body is None:
                    self._send_json(code, {"ok": False, "error": err})
                    return
                candidate = body["yaml"] if isinstance(body.get("yaml"), str) else body
                norm, norm_yaml, diff, errors = app.routing.validate_candidate(candidate)
                if errors or norm is None or norm_yaml is None:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "errors": errors})
                    return
                try:
                    saved_cfg, saved_yaml, saved_diff = app.routing.apply_candidate(norm_yaml)
                except (OSError, ValueError) as exc:
                    self._send_json(
                        HTTPStatus.INTERNAL_SERVER_ERROR,
                        {"ok": False, "error": f"Failed to write routing.yaml: {exc}"},
                    )
                    return
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "mode": saved_cfg["mode"],
                        "routing": saved_cfg,
                        "routing_yaml": saved_yaml,
                        "diff": saved_diff,
                    },
                )
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Not found."})

    return AlertHubHandler


def check_health(port: int) -> int:
    url = f"http://127.0.0.1:{port}/api/v1/health"
    try:
        with urllib.request.urlopen(url, timeout=3) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            return 0 if resp.status == 200 and data.get("ok") is True else 1
    except Exception:
        return 1


def main() -> int:
    parser = argparse.ArgumentParser(description="Home Alerts Hub server")
    parser.add_argument("--health", action="store_true", help="Probe local health endpoint")
    args = parser.parse_args()

    config = Config.from_env()
    if args.health:
        return check_health(config.listen_port)

    logging.basicConfig(
        format="%(levelname).1s%(asctime)s %(name)s] %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
        level=logging.INFO,
    )
    app = AlertHubApp(config)
    app.start_worker()
    server = ThreadingHTTPServer((config.listen_host, config.listen_port), make_handler(app))
    server.daemon_threads = True

    def _shutdown(signum, frame):
        LOGGER.info("Shutting down on signal %s", signum)
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _shutdown)
    signal.signal(signal.SIGINT, _shutdown)
    LOGGER.info("Alert Hub listening on %s:%s (mode=%s)", config.listen_host, config.listen_port, app.routing.mode)
    try:
        server.serve_forever()
    finally:
        app.stop_worker()
        server.server_close()
        app.storage.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
