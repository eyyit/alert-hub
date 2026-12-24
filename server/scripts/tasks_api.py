"""Optional Google Tasks API client with graceful client_intent fallback."""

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

LOGGER = logging.getLogger("alert_hub.tasks")
TASKS_SCOPE = "https://www.googleapis.com/auth/tasks"
DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _read_json(path: Path) -> dict[str, Any] | None:
    if not path.is_file():
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else None
    except (OSError, ValueError) as exc:
        LOGGER.warning("Failed to read Google Tasks credentials: %s", exc)
        return None


class GoogleTasksClient:
    """Create tasks via Google Tasks API when configured, else return client_intent."""

    def __init__(
        self,
        creds_path: str | Path | None = None,
        timeout: float = 8.0,
        http_opener=None,
    ) -> None:
        self.creds_path = Path(
            creds_path
            or os.environ.get("GOOGLE_TASKS_CREDS_FILE", "/run/secrets/google-tasks.json")
        )
        self.timeout = timeout
        self._opener = http_opener or urllib.request.urlopen
        self._lock = threading.Lock()
        self._cached_token: str | None = None
        self._token_expires_at: float = 0.0

    def is_configured(self) -> bool:
        data = _read_json(self.creds_path)
        if not data:
            return False
        if data.get("type") == "service_account":
            return all(data.get(k) for k in ("client_email", "private_key"))
        return all(data.get(k) for k in ("client_id", "client_secret", "refresh_token"))

    def _fetch_access_token(self, creds: dict[str, Any]) -> str:
        now = time.time()
        with self._lock:
            if self._cached_token and now < self._token_expires_at:
                return self._cached_token

        token_uri = creds.get("token_uri") or DEFAULT_TOKEN_URI
        if creds.get("type") == "service_account":
            header = {"alg": "RS256", "typ": "JWT"}
            claims: dict[str, Any] = {
                "iss": creds["client_email"],
                "scope": TASKS_SCOPE,
                "aud": token_uri,
                "iat": int(now),
                "exp": int(now) + 3600,
            }
            if creds.get("subject"):
                claims["sub"] = creds["subject"]
            signing_input = (
                f"{_b64url(json.dumps(header, separators=(',', ':')).encode('utf-8'))}."
                f"{_b64url(json.dumps(claims, separators=(',', ':')).encode('utf-8'))}"
            ).encode("ascii")
            key = serialization.load_pem_private_key(
                creds["private_key"].encode("utf-8"), password=None
            )
            sig = key.sign(signing_input, padding.PKCS1v15(), hashes.SHA256())
            assertion = f"{signing_input.decode('ascii')}.{_b64url(sig)}"
            form = urllib.parse.urlencode(
                {
                    "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
                    "assertion": assertion,
                }
            ).encode("utf-8")
        else:
            form = urllib.parse.urlencode(
                {
                    "grant_type": "refresh_token",
                    "client_id": creds["client_id"],
                    "client_secret": creds["client_secret"],
                    "refresh_token": creds["refresh_token"],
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
        token = body["access_token"]
        expires_in = int(body.get("expires_in") or 3600)
        with self._lock:
            self._cached_token = token
            self._token_expires_at = now + min(3000, max(60, expires_in - 600))
        return token

    def create_task(self, title: str, notes: str = "") -> dict[str, Any]:
        task_title = (title or "Follow up alert").strip()[:200]
        task_notes = (notes or "").strip()[:4000]
        creds = _read_json(self.creds_path)
        if not creds or not self.is_configured():
            return {
                "created_via": "client_intent",
                "task_title": task_title,
                "task_notes": task_notes,
            }
        try:
            token = self._fetch_access_token(creds)
            tasklist_id = urllib.parse.quote(str(creds.get("tasklist_id") or "@default"), safe="@")
            url = f"https://tasks.googleapis.com/tasks/v1/lists/{tasklist_id}/tasks"
            payload = {"title": task_title, "notes": task_notes}
            req = urllib.request.Request(
                url,
                data=json.dumps(payload).encode("utf-8"),
                headers={
                    "Authorization": f"Bearer {token}",
                    "Content-Type": "application/json",
                },
                method="POST",
            )
            with self._opener(req, timeout=self.timeout) as resp:
                body = json.loads(resp.read().decode("utf-8"))
            return {
                "created_via": "api",
                "task_id": body.get("id", ""),
                "task_title": task_title,
                "task_notes": task_notes,
            }
        except (urllib.error.HTTPError, OSError, ValueError, KeyError) as exc:
            LOGGER.warning("Google Tasks API failed; falling back to client_intent: %s", exc)
            return {
                "created_via": "client_intent",
                "task_title": task_title,
                "task_notes": task_notes,
                "fallback_reason": str(exc)[:200],
            }
