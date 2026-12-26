"""FCM HTTP v1 data-only push sender with RS256 OAuth2 token caching."""

from __future__ import annotations

import base64
import json
import logging
import os
from pathlib import Path
import threading
import time
from typing import Any
import urllib.error
import urllib.parse
import urllib.request

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding

LOGGER = logging.getLogger("alert_hub.fcm")

FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"
HIGH_PRIORITY_TIERS = frozenset({"urgent", "active_autoclear", "active_warning"})
TOKEN_CACHE_SECONDS = 3000  # 50 minutes


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def priority_for(tier: str, push_action: str) -> str:
    if push_action == "cancel":
        return "HIGH"
    if tier in HIGH_PRIORITY_TIERS:
        return "HIGH"
    return "NORMAL"


def _clip(value: Any, limit: int) -> str:
    text = "" if value is None else str(value)
    if len(text) <= limit:
        return text
    return text[: max(0, limit - 3)] + "..."


def build_fcm_message(
    fcm_token: str,
    *,
    event_id: str,
    incident_id: str,
    dedup_key: str,
    push_action: str,
    channel_id: str,
    channel_label: str,
    tier: str,
    severity: str,
    state: str,
    title: str,
    subtitle: str = "",
    host: str = "",
    output: str = "",
    deep_link_url: str = "",
    occurred_at: int | float = 0,
    group_mode: str = "individual",
) -> dict[str, Any]:
    """Build a data-only FCM HTTP v1 message payload (no notification block)."""
    priority = priority_for(tier, push_action)
    data = {
        "event_id": _clip(event_id, 128),
        "incident_id": _clip(incident_id, 128),
        "dedup_key": _clip(dedup_key, 256),
        "push_action": _clip(push_action, 32),
        "channel_id": _clip(channel_id, 128),
        "channel_label": _clip(channel_label, 128),
        "group_mode": _clip(group_mode or "individual", 32),
        "tier": _clip(tier, 64),
        "severity": _clip(severity, 32),
        "state": _clip(state, 32),
        "title": _clip(title, 200),
        "subtitle": _clip(subtitle, 200),
        "host": _clip(host, 128),
        "output": _clip(output, 1000),
        "deep_link_url": _clip(deep_link_url, 512),
        "occurred_at": str(int(occurred_at or 0)),
    }
    return {
        "message": {
            "token": fcm_token,
            "android": {"priority": priority},
            "data": data,
        }
    }


def _read_json(path: str | Path) -> dict[str, Any] | None:
    p = Path(path)
    if not p.is_file():
        return None
    try:
        raw = json.loads(p.read_text(encoding="utf-8"))
        return raw if isinstance(raw, dict) else None
    except (OSError, ValueError) as exc:
        LOGGER.warning("Unable to read Firebase JSON %s: %s", p, exc)
        return None


def load_firebase_client_config(
    client_path: str | Path | None = None,
    service_account_path: str | Path | None = None,
) -> dict[str, str] | None:
    """Return Android client Firebase config when all four keys are available."""
    c_path = client_path or os.environ.get(
        "FIREBASE_CLIENT_FILE", "/config/firebase_client.json"
    )
    sa_path = service_account_path or os.environ.get(
        "FIREBASE_CREDS_FILE", "/run/secrets/firebase.json"
    )
    client = _read_json(c_path) or {}
    sa = _read_json(sa_path) or {}

    project_id = str(client.get("project_id") or sa.get("project_id") or "").strip()
    app_id = str(
        client.get("app_id")
        or client.get("android_app_id")
        or sa.get("android_app_id")
        or ""
    ).strip()
    api_key = str(
        client.get("api_key")
        or client.get("android_api_key")
        or sa.get("android_api_key")
        or ""
    ).strip()
    sender_id = str(
        client.get("sender_id")
        or client.get("messaging_sender_id")
        or sa.get("messaging_sender_id")
        or ""
    ).strip()
    if not (project_id and app_id and api_key and sender_id):
        return None
    return {
        "project_id": project_id,
        "app_id": app_id,
        "api_key": api_key,
        "sender_id": sender_id,
    }


def _sign_rs256_jwt(service_account: dict[str, Any], scope: str, now: int) -> str:
    header = {"alg": "RS256", "typ": "JWT"}
    token_uri = service_account.get("token_uri") or DEFAULT_TOKEN_URI
    claims = {
        "iss": service_account["client_email"],
        "scope": scope,
        "aud": token_uri,
        "iat": now,
        "exp": now + 3600,
    }
    signing_input = (
        f"{_b64url(json.dumps(header, separators=(',', ':')).encode('utf-8'))}."
        f"{_b64url(json.dumps(claims, separators=(',', ':')).encode('utf-8'))}"
    ).encode("ascii")
    private_key = serialization.load_pem_private_key(
        service_account["private_key"].encode("utf-8"), password=None
    )
    signature = private_key.sign(signing_input, padding.PKCS1v15(), hashes.SHA256())
    return f"{signing_input.decode('ascii')}.{_b64url(signature)}"


class FcmClient:
    """Thread-safe FCM HTTP v1 sender with graceful no-op when unconfigured."""

    def __init__(
        self,
        creds_path: str | Path | None = None,
        client_config_path: str | Path | None = None,
        timeout: float = 8.0,
        http_opener=None,
    ) -> None:
        self.creds_path = Path(
            creds_path or os.environ.get("FIREBASE_CREDS_FILE", "/run/secrets/firebase.json")
        )
        self.client_config_path = Path(
            client_config_path
            or os.environ.get("FIREBASE_CLIENT_FILE", "/config/firebase_client.json")
        )
        self.timeout = timeout
        self._opener = http_opener or urllib.request.urlopen
        self._lock = threading.Lock()
        self._cached_token: str | None = None
        self._token_expires_at: float = 0.0
        self._cached_creds_mtime: float | None = None

    def _load_service_account(self) -> dict[str, Any] | None:
        data = _read_json(self.creds_path)
        if not data:
            return None
        required = ("project_id", "client_email", "private_key")
        if not all(isinstance(data.get(k), str) and data[k].strip() for k in required):
            LOGGER.warning("Firebase credentials missing required service account fields")
            return None
        return data

    def is_configured(self) -> bool:
        return self._load_service_account() is not None

    def get_client_config(self) -> dict[str, str] | None:
        return load_firebase_client_config(self.client_config_path, self.creds_path)

    def _get_access_token(self, service_account: dict[str, Any]) -> str:
        now = time.time()
        try:
            mtime = self.creds_path.stat().st_mtime
        except OSError:
            mtime = None
        with self._lock:
            if (
                self._cached_token
                and self._cached_creds_mtime == mtime
                and now < self._token_expires_at
            ):
                return self._cached_token

        assertion = _sign_rs256_jwt(service_account, FCM_SCOPE, int(now))
        token_uri = service_account.get("token_uri") or DEFAULT_TOKEN_URI
        form = urllib.parse.urlencode(
            {
                "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
                "assertion": assertion,
            }
        ).encode("utf-8")
        req = urllib.request.Request(
            token_uri,
            data=form,
            headers={"Content-Type": "application/x-www-form-urlencoded"},
            method="POST",
        )
        with self._opener(req, timeout=self.timeout) as resp:
            body = json.loads(resp.read().decode("utf-8"))
        access_token = body["access_token"]
        expires_in = int(body.get("expires_in") or 3600)
        cache_ttl = min(TOKEN_CACHE_SECONDS, max(60, expires_in - 600))
        with self._lock:
            self._cached_token = access_token
            self._token_expires_at = now + cache_ttl
            self._cached_creds_mtime = mtime
        return access_token

    def send_data(self, fcm_token: str, **payload_fields: Any) -> dict[str, Any]:
        payload = build_fcm_message(fcm_token, **payload_fields)
        priority = payload["message"]["android"]["priority"]
        if not fcm_token:
            return {"sent": False, "status": "no_device_token", "priority": priority}
        sa = self._load_service_account()
        if sa is None:
            LOGGER.info("fcm_unconfigured event_id=%s action=%s priority=%s",
                        payload_fields.get("event_id"),
                        payload_fields.get("push_action"),
                        priority)
            return {"sent": False, "status": "fcm_unconfigured", "priority": priority}

        try:
            access_token = self._get_access_token(sa)
            url = (
                f"https://fcm.googleapis.com/v1/projects/{sa['project_id']}/messages:send"
            )
            req = urllib.request.Request(
                url,
                data=json.dumps(payload).encode("utf-8"),
                headers={
                    "Authorization": f"Bearer {access_token}",
                    "Content-Type": "application/json",
                },
                method="POST",
            )
            with self._opener(req, timeout=self.timeout) as resp:
                body = json.loads(resp.read().decode("utf-8"))
            return {
                "sent": True,
                "status": "sent",
                "priority": priority,
                "message_name": body.get("name"),
            }
        except urllib.error.HTTPError as exc:
            detail = exc.read().decode("utf-8", errors="replace")[:300]
            LOGGER.warning("FCM send HTTP %s: %s", exc.code, detail)
            return {
                "sent": False,
                "status": "http_error",
                "code": exc.code,
                "priority": priority,
                "detail": detail,
            }
        except (OSError, ValueError, KeyError) as exc:
            LOGGER.warning("FCM send failed: %s", exc)
            return {
                "sent": False,
                "status": "error",
                "priority": priority,
                "detail": str(exc)[:300],
            }
