"""Option E fallback SMTP email and SMS dispatcher with parallel_shadow guard."""

from __future__ import annotations

from datetime import datetime
from email.mime.multipart import MIMEMultipart
from email.mime.text import MIMEText
import html
import logging
import os
import smtplib
from typing import Any
from zoneinfo import ZoneInfo

from routing import load_recipients

LOGGER = logging.getLogger("alert_hub.emailer")
LOCAL_TZ = ZoneInfo(os.environ.get("TZ", "America/New_York"))


def format_12h(ts: float | int | None) -> str:
    """Format epoch timestamp in 12-hour AM/PM local time."""
    if not ts:
        return ""
    dt = datetime.fromtimestamp(float(ts), tz=LOCAL_TZ)
    hour_12 = dt.hour % 12 or 12
    ampm = "AM" if dt.hour < 12 else "PM"
    return f"{dt.strftime('%b')} {dt.day}, {hour_12}:{dt.minute:02d} {ampm}"


def _severity_palette(severity: str) -> tuple[str, str, str, str]:
    sev = (severity or "info").lower()
    if sev == "critical":
        return ("CRITICAL", "#dc2626", "#fee2e2", "#b91c1c")
    if sev == "warning":
        return ("WARNING", "#d97706", "#fef3c7", "#92400e")
    if sev == "recovery":
        return ("RECOVERY", "#059669", "#d1fae5", "#065f46")
    if sev == "unknown":
        return ("UNKNOWN", "#6366f1", "#e0e7ff", "#3730a3")
    return ("INFO", "#0284c7", "#e0f2fe", "#075985")


def render_option_e_html(incident: dict[str, Any], reason_label: str = "Alert Hub Fallback") -> str:
    label, rail, pill_bg, pill_fg = _severity_palette(incident.get("severity", "info"))
    esc = html.escape
    title = esc(str(incident.get("title") or "Home Alert"))
    host = esc(str(incident.get("host") or "-"))
    source = esc(str(incident.get("source") or "alert-hub").upper())
    output = esc(str(incident.get("output") or "No additional output.")).replace("\n", "<br>")
    ts_text = esc(format_12h(incident.get("updated_at") or incident.get("opened_at")))
    link = str(incident.get("deep_link_url") or "").strip()

    kpis = (incident.get("kpis") or [])[:3]
    kpi_html = ""
    if kpis:
        cells = []
        for idx, kpi in enumerate(kpis):
            gap = '<td width="10">&nbsp;</td>' if idx > 0 else ""
            cells.append(
                gap
                + '<td valign="top" style="width:33.33%;">'
                '<table role="presentation" width="100%" cellspacing="0" cellpadding="0" '
                'style="background-color:#0f172a;border:1px solid #334155;border-radius:8px;">'
                '<tr><td style="padding:10px 12px;">'
                f'<div style="font-size:10px;font-weight:700;letter-spacing:0.6px;color:#94a3b8;text-transform:uppercase;">{esc(str(kpi.get("label", "")))}</div>'
                f'<div style="font-family:ui-monospace,Menlo,Consolas,monospace;font-size:17px;font-weight:700;color:#f8fafc;margin-top:3px;">{esc(str(kpi.get("value", "")))}</div>'
                f'<div style="font-size:11px;color:#94a3b8;margin-top:2px;">{esc(str(kpi.get("sub", "")))}</div>'
                "</td></tr></table></td>"
            )
        kpi_html = f'<table role="presentation" width="100%" cellspacing="0" cellpadding="0" style="margin:12px 0;"><tr>{"".join(cells)}</tr></table>'

    btn_html = ""
    if link.startswith(("https://", "http://")):
        btn_html = (
            f'<div style="margin-top:14px;"><a href="{esc(link, quote=True)}" '
            f'style="display:inline-block;padding:9px 16px;border-radius:7px;background-color:{rail};'
            'color:#ffffff;font-size:13px;font-weight:600;text-decoration:none;">Open Context</a></div>'
        )

    return (
        '<!doctype html><html lang="en"><head><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width,initial-scale=1">'
        '<meta name="color-scheme" content="light dark">'
        f'<title>{title}</title></head>'
        '<body style="margin:0;padding:0;background-color:#0f172a;color:#e2e8f0;'
        'font-family:-apple-system,BlinkMacSystemFont,\'Segoe UI\',Roboto,Helvetica,Arial,sans-serif;">'
        '<table role="presentation" width="100%" cellspacing="0" cellpadding="0" style="background-color:#0f172a;">'
        '<tr><td align="center" style="padding:24px 12px;">'
        '<table role="presentation" width="620" cellspacing="0" cellpadding="0" style="width:100%;max-width:620px;">'
        '<tr><td style="padding:0 4px 12px 4px;font-size:11px;font-weight:700;letter-spacing:0.8px;color:#94a3b8;">'
        f'HOME INFRASTRUCTURE &middot; {source} &middot; {esc(reason_label)}'
        '</td></tr>'
        f'<tr><td style="background-color:#1e293b;border:1px solid #334155;border-left:6px solid {rail};border-radius:10px;padding:20px 22px;">'
        '<table role="presentation" width="100%" cellspacing="0" cellpadding="0"><tr>'
        f'<td><span style="display:inline-block;padding:3px 10px;border-radius:999px;font-size:11px;font-weight:700;background-color:{pill_bg};color:{pill_fg};">{esc(label)}</span></td>'
        f'<td align="right" style="font-size:12px;color:#94a3b8;">{host} &middot; {ts_text}</td>'
        '</tr></table>'
        f'<h1 style="margin:10px 0 8px 0;font-size:20px;font-weight:700;color:#f8fafc;">{title}</h1>'
        f'{kpi_html}'
        '<div style="background-color:#0f172a;border:1px solid #334155;border-radius:8px;padding:12px 14px;'
        f'font-family:ui-monospace,Menlo,Consolas,monospace;font-size:13px;color:#e2e8f0;word-break:break-word;">{output}</div>'
        f'{btn_html}'
        '</td></tr></table></td></tr></table></body></html>'
    )


class AlertEmailer:
    """SMTP delivery helper that suppresses sends in parallel_shadow mode."""

    def __init__(
        self,
        smtp_host: str | None = None,
        smtp_port: int | None = None,
        from_addr: str | None = None,
        recipients_path: str | None = None,
        smtp_factory=None,
    ) -> None:
        self.smtp_host = smtp_host or os.environ.get("SMTP_HOST", "127.0.0.1")
        self.smtp_port = int(smtp_port or os.environ.get("SMTP_PORT", "25"))
        self.from_addr = from_addr or os.environ.get("ALERT_EMAIL_FROM", "alerts@localhost")
        self.recipients_path = recipients_path or os.environ.get(
            "RECIPIENTS_PATH", "/config/recipients.yaml"
        )
        self._smtp_factory = smtp_factory or smtplib.SMTP

    def load_recipients(self) -> dict[str, dict[str, str]]:
        return load_recipients(self.recipients_path)

    def _send_smtp(self, to_addr: str, subject: str, plain_body: str, html_body: str | None) -> None:
        if html_body:
            msg = MIMEMultipart("alternative")
            msg.attach(MIMEText(plain_body, "plain", "utf-8"))
            msg.attach(MIMEText(html_body, "html", "utf-8"))
        else:
            msg = MIMEText(plain_body, "plain", "utf-8")
        msg["From"] = self.from_addr
        msg["To"] = to_addr
        msg["Subject"] = subject
        with self._smtp_factory(self.smtp_host, self.smtp_port, timeout=15) as smtp:
            refused = smtp.sendmail(self.from_addr, [to_addr], msg.as_string())
        if refused:
            raise RuntimeError("SMTP refused recipient")

    def dispatch(
        self,
        mode: str,
        recipient_keys: list[str] | tuple[str, ...],
        incident: dict[str, Any],
        *,
        reason: str = "fallback",
        kinds: tuple[str, ...] = ("email",),
    ) -> list[dict[str, Any]]:
        """Send email/sms to matching recipient keys, or log SHADOW_SUPPRESSED."""
        recipients = self.load_recipients()
        results: list[dict[str, Any]] = []
        subject = f"[{str(incident.get('severity', 'info')).upper()}] {incident.get('title', 'Alert')}"
        plain_body = str(incident.get("plain_body") or "").strip()
        if not plain_body:
            plain_body = (
                f"{incident.get('title', 'Alert')}\n"
                f"Source: {incident.get('source', '')}\n"
                f"Host: {incident.get('host', '')}\n"
                f"State: {incident.get('state', '')}\n"
                f"Output: {incident.get('output', '')}\n"
            )
            if incident.get("deep_link_url"):
                plain_body += f"Link: {incident['deep_link_url']}\n"
        html_body = str(incident.get("html_body") or "") or render_option_e_html(
            incident, reason_label=reason
        )

        # If no recipient keys exist on fallback, emit one virtual shadow/unconfigured row.
        target_keys = list(recipient_keys) if recipient_keys else ["fallback_email"]
        matched_any = False
        if reason == "receipt_ack_timeout" and "email" in kinds:
            has_email_key = any(
                recipients.get(k, {}).get("kind") == "email" for k in target_keys
            )
            if not has_email_key:
                if recipients.get("fallback_email", {}).get("kind") == "email":
                    target_keys.append("fallback_email")
                    has_email_key = True
                if not has_email_key:
                    for cand_key, cand_val in recipients.items():
                        if cand_val.get("kind") == "email":
                            target_keys.append(cand_key)
                            break
        for key in target_keys:
            entry = recipients.get(key)
            if entry is None:
                continue
            kind = entry.get("kind", "email")
            if kind not in kinds:
                continue
            matched_any = True
            address = entry.get("address", "")
            if not address:
                results.append(
                    {"recipient_key": key, "kind": kind, "status": "missing_address", "detail": ""}
                )
                continue
            if mode != "cutover_live":
                LOGGER.info(
                    "SHADOW_SUPPRESSED kind=%s recipient_key=%s incident_id=%s reason=%s",
                    kind,
                    key,
                    incident.get("incident_id"),
                    reason,
                )
                results.append(
                    {"recipient_key": key, "kind": kind, "status": "SHADOW_SUPPRESSED", "detail": reason}
                )
                continue
            try:
                if kind == "sms":
                    sms_text = f"{incident.get('title', 'Alert')} - {incident.get('output', '')}"[:155]
                    self._send_smtp(address, "", sms_text, None)
                else:
                    self._send_smtp(address, subject, plain_body, html_body)
                LOGGER.info(
                    "Sent %s recipient_key=%s incident_id=%s reason=%s",
                    kind,
                    key,
                    incident.get("incident_id"),
                    reason,
                )
                results.append({"recipient_key": key, "kind": kind, "status": "sent", "detail": reason})
            except (smtplib.SMTPException, OSError, RuntimeError) as exc:
                LOGGER.error(
                    "Failed %s recipient_key=%s incident_id=%s err=%s",
                    kind,
                    key,
                    incident.get("incident_id"),
                    exc,
                )
                results.append(
                    {"recipient_key": key, "kind": kind, "status": "error", "detail": str(exc)[:200]}
                )

        if not matched_any and "email" in kinds:
            if mode != "cutover_live":
                LOGGER.info(
                    "SHADOW_SUPPRESSED kind=email recipient_key=unconfigured incident_id=%s reason=%s",
                    incident.get("incident_id"),
                    reason,
                )
                results.append(
                    {
                        "recipient_key": "unconfigured",
                        "kind": "email",
                        "status": "SHADOW_SUPPRESSED",
                        "detail": reason,
                    }
                )
            else:
                LOGGER.warning(
                    "No configured email recipient matched keys=%s incident_id=%s",
                    list(target_keys),
                    incident.get("incident_id"),
                )
                results.append(
                    {
                        "recipient_key": "unconfigured",
                        "kind": "email",
                        "status": "no_recipient",
                        "detail": reason,
                    }
                )
        return results
