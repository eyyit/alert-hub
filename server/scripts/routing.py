"""Routing rule loader, validator, differ, atomic writer, and matcher."""

from __future__ import annotations

from dataclasses import dataclass
import difflib
import os
from pathlib import Path
import re
import threading
import tempfile
from typing import Any

import yaml

VALID_MODES = ("parallel_shadow", "cutover_live")
VALID_TIERS = (
    "urgent",
    "active_autoclear",
    "active_warning",
    "silent_tick",
    "email_todo_ping",
)
VALID_STATES = ("firing", "resolved", "tick")
VALID_SEVERITIES = ("critical", "warning", "unknown", "recovery", "info")
VALID_GROUP_MODES = ("individual", "chat")
VALID_FALLBACK_MODES = ("inherit", "app_only", "hub_fallback", "legacy")

_RULE_ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{0,63}$")
_CHANNEL_RE = re.compile(r"^(?:\{source\}|[a-z0-9][a-z0-9._-]{0,63})$")
_SLUG_RE = re.compile(r"[^a-z0-9_-]+")

DEFAULT_ROUTING_FILE = Path(__file__).resolve().parent / "default_routing.example.yaml"


def slugify(value: str, fallback: str = "general") -> str:
    cleaned = _SLUG_RE.sub("-", (value or "").strip().lower()).strip("-_")
    return cleaned[:64] or fallback


def humanize_channel(channel_id: str) -> str:
    text = (channel_id or "general").replace("-", " ").replace("_", " ").strip()
    return " ".join(part.capitalize() for part in text.split()) or "General"


def mask_address(address: str) -> str:
    """Mask raw phone/email strings so UI and logs never expose full PII."""
    raw = (address or "").strip()
    if not raw:
        return ""
    if "@" not in raw:
        if len(raw) <= 4:
            return "***"
        return f"***-{raw[-4:]}"
    local, domain = raw.split("@", 1)
    digits_only = "".join(ch for ch in local if ch.isdigit())
    if len(digits_only) >= 7 and len(digits_only) >= len(local) - 2:
        return f"***-{digits_only[-4:]}@{domain}"
    if len(local) <= 1:
        return f"***@{domain}"
    return f"{local[0]}***@{domain}"


@dataclass(frozen=True)
class MatchResult:
    rule_id: str
    channel_id: str
    channel_label: str
    tier: str
    flap_hold_sec: int
    auto_clear_poll_sec: int
    recipients: tuple[str, ...]
    group_mode: str = "individual"
    fallback_mode: str = "inherit"


def validate_config(raw_data: Any) -> tuple[dict[str, Any] | None, str | None, list[str]]:
    """Validate routing config dict and return (normalized_dict, normalized_yaml, errors)."""
    errors: list[str] = []
    if not isinstance(raw_data, dict):
        return None, None, ["Routing config must be a YAML/JSON mapping."]

    mode = str(raw_data.get("mode", "parallel_shadow")).strip()
    if mode not in VALID_MODES:
        errors.append(f"Invalid mode '{mode}'. Must be one of: {', '.join(VALID_MODES)}.")

    ack_timeout = raw_data.get("receipt_ack_timeout_sec", 45)
    if isinstance(ack_timeout, bool) or not isinstance(ack_timeout, int) or not (5 <= ack_timeout <= 3600):
        errors.append("receipt_ack_timeout_sec must be an integer between 5 and 3600.")

    fallback_email_enabled = raw_data.get("fallback_email_enabled", True)
    if not isinstance(fallback_email_enabled, bool):
        errors.append("fallback_email_enabled must be a boolean.")

    mobile_config_enabled = raw_data.get("mobile_config_enabled", False)
    if not isinstance(mobile_config_enabled, bool):
        errors.append("mobile_config_enabled must be a boolean.")

    channels_out: dict[str, dict[str, Any]] = {}
    raw_channels = raw_data.get("channels") or {}
    if not isinstance(raw_channels, dict):
        errors.append("channels must be a mapping when provided.")
    else:
        for ch_id, ch_meta in raw_channels.items():
            key = str(ch_id).strip().lower()
            if not _CHANNEL_RE.match(key) or "{source}" in key:
                errors.append(f"Invalid channel key '{ch_id}'.")
                continue
            if not isinstance(ch_meta, dict):
                errors.append(f"Channel '{ch_id}' metadata must be a mapping.")
                continue
            ch_tier = str(ch_meta.get("tier", "silent_tick")).strip()
            if ch_tier not in VALID_TIERS:
                errors.append(f"Channel '{ch_id}' has invalid tier '{ch_tier}'.")
                continue
            ch_group_mode = str(ch_meta.get("group_mode", "individual")).strip().lower()
            if ch_group_mode not in VALID_GROUP_MODES:
                errors.append(
                    f"Channel '{ch_id}' has invalid group_mode '{ch_group_mode}'. "
                    f"Must be one of: {', '.join(VALID_GROUP_MODES)}."
                )
                continue
            raw_fb = ch_meta.get("fallback_mode")
            if raw_fb is None and "email_enabled" in ch_meta:
                legacy_email_enabled = ch_meta.get("email_enabled")
                if not isinstance(legacy_email_enabled, bool):
                    errors.append(
                        f"Channel '{ch_id}' has invalid email_enabled '{legacy_email_enabled}'. "
                        "Must be a boolean."
                    )
                    continue
                ch_fallback_mode = "inherit" if legacy_email_enabled else "app_only"
            elif raw_fb is None:
                ch_fallback_mode = "inherit"
            else:
                ch_fallback_mode = str(raw_fb).strip().lower()
                if ch_fallback_mode not in VALID_FALLBACK_MODES:
                    errors.append(
                        f"Channel '{ch_id}' has invalid fallback_mode '{ch_fallback_mode}'. "
                        f"Must be one of: {', '.join(VALID_FALLBACK_MODES)}."
                    )
                    continue
            label = str(ch_meta.get("label") or humanize_channel(key)).strip()
            entry: dict[str, Any] = {"label": label[:64], "tier": ch_tier}
            if ch_group_mode != "individual":
                entry["group_mode"] = ch_group_mode
            if ch_fallback_mode != "inherit":
                entry["fallback_mode"] = ch_fallback_mode
            channels_out[key] = entry

    raw_rules = raw_data.get("rules")
    if not isinstance(raw_rules, list) or not raw_rules:
        errors.append("rules must be a non-empty list.")
        raw_rules = []

    seen_ids: set[str] = set()
    rules_out: list[dict[str, Any]] = []
    for idx, rule in enumerate(raw_rules):
        prefix = f"rules[{idx}]"
        if not isinstance(rule, dict):
            errors.append(f"{prefix} must be a mapping.")
            continue
        rule_id = str(rule.get("id", "")).strip().lower()
        if not _RULE_ID_RE.match(rule_id):
            errors.append(f"{prefix}.id '{rule.get('id')}' must match {_RULE_ID_RE.pattern}.")
        elif rule_id in seen_ids:
            errors.append(f"{prefix}.id '{rule_id}' is duplicated.")
        else:
            seen_ids.add(rule_id)

        raw_sources = rule.get("sources")
        if not isinstance(raw_sources, list) or not raw_sources:
            errors.append(f"{prefix}.sources must be a non-empty list of strings.")
            sources: list[str] = []
        else:
            sources = [str(s).strip().lower() for s in raw_sources if str(s).strip()]
            if not sources:
                errors.append(f"{prefix}.sources must contain at least one non-empty source.")

        tier = str(rule.get("tier", "")).strip()
        if tier not in VALID_TIERS:
            errors.append(f"{prefix}.tier '{tier}' must be one of: {', '.join(VALID_TIERS)}.")

        channel = str(rule.get("channel", "")).strip().lower()
        if not channel or not _CHANNEL_RE.match(channel):
            errors.append(
                f"{prefix}.channel '{rule.get('channel')}' must be a slug or '{{source}}'."
            )

        pattern = rule.get("pattern")
        pattern_str = ""
        if pattern is not None and pattern != "":
            if not isinstance(pattern, str):
                errors.append(f"{prefix}.pattern must be a string regex.")
            else:
                pattern_str = pattern
                try:
                    re.compile(pattern_str)
                except re.error as exc:
                    errors.append(f"{prefix}.pattern regex error: {exc}")

        states_out: list[str] = []
        if rule.get("states") is not None:
            raw_states = rule.get("states")
            if not isinstance(raw_states, list):
                errors.append(f"{prefix}.states must be a list.")
            else:
                for st in raw_states:
                    s_val = str(st).strip().lower()
                    if s_val not in VALID_STATES:
                        errors.append(f"{prefix}.states contains invalid value '{st}'.")
                    else:
                        states_out.append(s_val)

        sevs_out: list[str] = []
        if rule.get("severities") is not None:
            raw_sevs = rule.get("severities")
            if not isinstance(raw_sevs, list):
                errors.append(f"{prefix}.severities must be a list.")
            else:
                for sv in raw_sevs:
                    sv_val = str(sv).strip().lower()
                    if sv_val not in VALID_SEVERITIES:
                        errors.append(f"{prefix}.severities contains invalid value '{sv}'.")
                    else:
                        sevs_out.append(sv_val)

        flap_hold_sec = rule.get("flap_hold_sec", 0)
        if isinstance(flap_hold_sec, bool) or not isinstance(flap_hold_sec, int) or not (0 <= flap_hold_sec <= 86400):
            errors.append(f"{prefix}.flap_hold_sec must be an integer between 0 and 86400.")
            flap_hold_sec = 0

        auto_clear_poll_sec = rule.get("auto_clear_poll_sec", 0)
        if isinstance(auto_clear_poll_sec, bool) or not isinstance(auto_clear_poll_sec, int) or not (0 <= auto_clear_poll_sec <= 86400):
            errors.append(f"{prefix}.auto_clear_poll_sec must be an integer between 0 and 86400.")
            auto_clear_poll_sec = 0

        raw_recipients = rule.get("recipients")
        recipients: list[str] = []
        if raw_recipients is not None:
            if not isinstance(raw_recipients, list):
                errors.append(f"{prefix}.recipients must be a list of recipient keys.")
            else:
                for rec in raw_recipients:
                    r_key = str(rec).strip()
                    if r_key:
                        recipients.append(r_key)

        enabled = rule.get("enabled", True)
        if not isinstance(enabled, bool):
            errors.append(f"{prefix}.enabled must be a boolean.")
            enabled = True

        description = str(rule.get("description", "") or "").strip()[:240]

        item: dict[str, Any] = {
            "id": rule_id,
            "description": description,
            "enabled": enabled,
            "sources": sources,
        }
        if pattern_str:
            item["pattern"] = pattern_str
        if states_out:
            item["states"] = states_out
        if sevs_out:
            item["severities"] = sevs_out
        item.update(
            {
                "tier": tier,
                "channel": channel,
                "flap_hold_sec": flap_hold_sec,
                "auto_clear_poll_sec": auto_clear_poll_sec,
                "recipients": recipients,
            }
        )
        rules_out.append(item)

    if errors:
        return None, None, errors

    normalized = {
        "mode": mode,
        "receipt_ack_timeout_sec": ack_timeout,
        "fallback_email_enabled": fallback_email_enabled,
        "mobile_config_enabled": mobile_config_enabled,
        "channels": channels_out,
        "rules": rules_out,
    }
    normalized_yaml = yaml.safe_dump(normalized, sort_keys=False, allow_unicode=False)
    return normalized, normalized_yaml, []


def parse_and_validate_yaml(raw_yaml: str) -> tuple[dict[str, Any] | None, str | None, list[str]]:
    if not isinstance(raw_yaml, str) or not raw_yaml.strip():
        return None, None, ["Routing YAML cannot be empty."]
    try:
        parsed = yaml.safe_load(raw_yaml)
    except yaml.YAMLError as exc:
        return None, None, [f"YAML syntax error: {exc}"]
    return validate_config(parsed)


def diff_yaml(old_yaml: str, new_yaml: str, filename: str = "routing.yaml") -> str:
    old_lines = (old_yaml or "").splitlines(keepends=True)
    new_lines = (new_yaml or "").splitlines(keepends=True)
    return "".join(
        difflib.unified_diff(
            old_lines,
            new_lines,
            fromfile=f"a/{filename}",
            tofile=f"b/{filename}",
        )
    )


def atomic_write_yaml(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".routing.", suffix=".tmp", dir=str(path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(content)
            fh.flush()
            os.fsync(fh.fileno())
        os.chmod(tmp_name, 0o640)
        os.replace(tmp_name, path)
    except BaseException:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def load_recipients(path: str | Path | None = None) -> dict[str, dict[str, str]]:
    """Load optional recipient key -> {kind, address} mapping from YAML."""
    target = Path(path or os.environ.get("RECIPIENTS_PATH", "/config/recipients.yaml"))
    if not target.is_file():
        return {}
    try:
        data = yaml.safe_load(target.read_text(encoding="utf-8"))
    except (OSError, yaml.YAMLError):
        return {}
    if not isinstance(data, dict):
        return {}
    raw_map = data.get("recipients", data)
    if not isinstance(raw_map, dict):
        return {}
    out: dict[str, dict[str, str]] = {}
    for key, val in raw_map.items():
        r_key = str(key).strip()
        if not r_key:
            continue
        if isinstance(val, str):
            out[r_key] = {"kind": "email", "address": val.strip()}
        elif isinstance(val, dict):
            kind = str(val.get("kind", "email")).strip().lower()
            address = str(val.get("address", "")).strip()
            label = str(val.get("label", r_key)).strip()
            out[r_key] = {"kind": kind, "address": address, "label": label}
    return out


def summarize_recipients_masked(recipients: dict[str, dict[str, str]]) -> list[dict[str, str]]:
    result = []
    for key in sorted(recipients):
        entry = recipients[key]
        kind = entry.get("kind", "email")
        addr = entry.get("address", "")
        result.append(
            {
                "key": key,
                "kind": kind,
                "label": entry.get("label", key),
                "target_masked": "Android App (FCM)" if kind == "app" else mask_address(addr),
            }
        )
    return result


class RoutingEngine:
    """Thread-safe routing engine backed by routing.yaml with hot reload."""

    def __init__(self, routing_path: str | Path | None = None) -> None:
        self.routing_path = Path(
            routing_path or os.environ.get("ROUTING_PATH", "/config/routing.yaml")
        )
        self._lock = threading.RLock()
        self._config: dict[str, Any] = {}
        self._raw_yaml: str = ""
        self._compiled: list[tuple[dict[str, Any], re.Pattern[str] | None]] = []
        self._load_initial()

    def _compile_rules(
        self, config: dict[str, Any]
    ) -> list[tuple[dict[str, Any], re.Pattern[str] | None]]:
        compiled = []
        for rule in config.get("rules", []):
            pat = rule.get("pattern")
            compiled.append((rule, re.compile(pat) if pat else None))
        return compiled

    def _load_initial(self) -> None:
        if self.routing_path.is_file():
            raw = self.routing_path.read_text(encoding="utf-8")
            norm, norm_yaml, errors = parse_and_validate_yaml(raw)
            if errors or norm is None or norm_yaml is None:
                raise ValueError(f"Invalid routing.yaml at {self.routing_path}: {'; '.join(errors)}")
            with self._lock:
                self._config = norm
                self._raw_yaml = norm_yaml
                self._compiled = self._compile_rules(norm)
            return

        raw = DEFAULT_ROUTING_FILE.read_text(encoding="utf-8")
        norm, norm_yaml, errors = parse_and_validate_yaml(raw)
        if errors or norm is None or norm_yaml is None:
            raise ValueError(f"Invalid default_routing.example.yaml: {'; '.join(errors)}")
        with self._lock:
            self._config = norm
            self._raw_yaml = norm_yaml
            self._compiled = self._compile_rules(norm)
        try:
            if self.routing_path.parent.is_dir() and os.access(self.routing_path.parent, os.W_OK):
                atomic_write_yaml(self.routing_path, norm_yaml)
        except OSError:
            pass

    def reload_from_disk(self) -> bool:
        if not self.routing_path.is_file():
            return False
        raw = self.routing_path.read_text(encoding="utf-8")
        norm, norm_yaml, errors = parse_and_validate_yaml(raw)
        if errors or norm is None or norm_yaml is None:
            return False
        with self._lock:
            self._config = norm
            self._raw_yaml = norm_yaml
            self._compiled = self._compile_rules(norm)
        return True

    @property
    def mode(self) -> str:
        with self._lock:
            return str(self._config.get("mode", "parallel_shadow"))

    @property
    def receipt_ack_timeout_sec(self) -> int:
        with self._lock:
            return int(self._config.get("receipt_ack_timeout_sec", 45))

    @property
    def fallback_email_enabled(self) -> bool:
        with self._lock:
            return bool(self._config.get("fallback_email_enabled", True))

    @property
    def mobile_config_enabled(self) -> bool:
        with self._lock:
            return bool(self._config.get("mobile_config_enabled", False))

    def snapshot(self) -> tuple[dict[str, Any], str]:
        with self._lock:
            return dict(self._config), self._raw_yaml

    def channel_meta(self) -> dict[str, dict[str, Any]]:
        with self._lock:
            return dict(self._config.get("channels", {}))

    def channel_fallback_mode(self, channel_id: str) -> str:
        with self._lock:
            meta = (self._config.get("channels") or {}).get(channel_id)
            if not isinstance(meta, dict):
                return "inherit"
            val = str(meta.get("fallback_mode") or "inherit").strip().lower()
            return val if val in VALID_FALLBACK_MODES else "inherit"

    def effective_channel_policy(self, channel_id: str) -> dict[str, Any]:
        """Resolve effective legacy suppression and Hub fallback policy for a channel."""
        with self._lock:
            global_mode = str(self._config.get("mode", "parallel_shadow"))
            global_fb_email = bool(self._config.get("fallback_email_enabled", True))
            meta = (self._config.get("channels") or {}).get(channel_id)
            fb_mode = "inherit"
            if isinstance(meta, dict):
                raw = str(meta.get("fallback_mode") or "inherit").strip().lower()
                if raw in VALID_FALLBACK_MODES:
                    fb_mode = raw

        if fb_mode == "app_only":
            return {
                "fallback_mode": fb_mode,
                "suppress_legacy": True,
                "hub_external_mode": "parallel_shadow",
                "hub_fallback_email": False,
                "hub_urgent_external": False,
            }
        if fb_mode == "hub_fallback":
            return {
                "fallback_mode": fb_mode,
                "suppress_legacy": True,
                "hub_external_mode": "cutover_live",
                "hub_fallback_email": global_fb_email,
                "hub_urgent_external": True,
            }
        if fb_mode == "legacy":
            return {
                "fallback_mode": fb_mode,
                "suppress_legacy": False,
                "hub_external_mode": "parallel_shadow",
                "hub_fallback_email": False,
                "hub_urgent_external": False,
            }
        is_live = global_mode == "cutover_live"
        return {
            "fallback_mode": "inherit",
            "suppress_legacy": is_live,
            "hub_external_mode": global_mode,
            "hub_fallback_email": global_fb_email,
            "hub_urgent_external": True,
        }

    def validate_candidate(
        self, candidate: str | dict[str, Any]
    ) -> tuple[dict[str, Any] | None, str | None, str, list[str]]:
        if isinstance(candidate, str):
            norm, norm_yaml, errors = parse_and_validate_yaml(candidate)
        else:
            norm, norm_yaml, errors = validate_config(candidate)
        if errors or norm is None or norm_yaml is None:
            return None, None, "", errors
        with self._lock:
            diff = diff_yaml(self._raw_yaml, norm_yaml)
        return norm, norm_yaml, diff, []

    def apply_candidate(
        self, candidate: str | dict[str, Any], *, backup: bool = False
    ) -> tuple[dict[str, Any], str, str]:
        norm, norm_yaml, diff, errors = self.validate_candidate(candidate)
        if errors or norm is None or norm_yaml is None:
            raise ValueError("; ".join(errors))
        if backup and self.routing_path.is_file():
            try:
                prev_yaml = self.routing_path.read_text(encoding="utf-8")
                atomic_write_yaml(self.routing_path.with_suffix(".yaml.bak"), prev_yaml)
            except OSError:
                pass
        atomic_write_yaml(self.routing_path, norm_yaml)
        with self._lock:
            self._config = norm
            self._raw_yaml = norm_yaml
            self._compiled = self._compile_rules(norm)
        return norm, norm_yaml, diff

    def match(
        self, event: dict[str, Any], candidate_config: dict[str, Any] | None = None
    ) -> MatchResult:
        if candidate_config is not None:
            channels = candidate_config.get("channels", {})
            compiled = self._compile_rules(candidate_config)
        else:
            with self._lock:
                channels = dict(self._config.get("channels", {}))
                compiled = list(self._compiled)

        source = str(event.get("source", "")).strip().lower()
        state = str(event.get("state", "firing")).strip().lower()
        severity = str(event.get("severity", "warning")).strip().lower()
        haystack = "\n".join(
            str(event.get(field) or "")
            for field in ("title", "check_name", "host", "output", "dedup_key")
        )
        source_slug = slugify(source, fallback="general")

        for rule, regex in compiled:
            if not rule.get("enabled", True):
                continue
            sources = rule.get("sources", [])
            if "*" not in sources and source not in sources:
                continue
            states = rule.get("states")
            if states and state not in states:
                continue
            severities = rule.get("severities")
            if severities and severity not in severities:
                continue
            if regex is not None and not regex.search(haystack):
                continue

            raw_channel = str(rule.get("channel") or "{source}")
            channel_id = raw_channel.replace("{source}", source_slug)
            meta = channels.get(channel_id)
            channel_label = meta["label"] if meta else humanize_channel(channel_id)
            group_mode = (meta or {}).get("group_mode", "individual")
            fallback_mode = str((meta or {}).get("fallback_mode") or "inherit")
            return MatchResult(
                rule_id=rule["id"],
                channel_id=channel_id,
                channel_label=channel_label,
                tier=rule["tier"],
                flap_hold_sec=int(rule.get("flap_hold_sec", 0)),
                auto_clear_poll_sec=int(rule.get("auto_clear_poll_sec", 0)),
                recipients=tuple(rule.get("recipients") or ()),
                group_mode=group_mode,
                fallback_mode=fallback_mode,
            )

        meta = channels.get(source_slug)
        return MatchResult(
            rule_id="implicit-catch-all",
            channel_id=source_slug,
            channel_label=meta["label"] if meta else humanize_channel(source_slug),
            tier="silent_tick",
            flap_hold_sec=0,
            auto_clear_poll_sec=0,
            recipients=("primary_app",),
            group_mode=(meta or {}).get("group_mode", "individual"),
            fallback_mode=str((meta or {}).get("fallback_mode") or "inherit"),
        )
