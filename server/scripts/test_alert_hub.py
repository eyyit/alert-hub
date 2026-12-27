"""Comprehensive unit and HTTP integration tests for Home Alerts Hub."""

from __future__ import annotations

import http.client
import json
from pathlib import Path
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

import yaml

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from emailer import AlertEmailer, format_12h
from fcm import FcmClient, build_fcm_message, priority_for
from routing import RoutingEngine, diff_yaml, mask_address, parse_and_validate_yaml
from server import AlertHubApp, Config, is_private_client_ip, make_handler
from storage import AlertStorage
from tasks_api import GoogleTasksClient


class FakeSmtp:
    sent: list[tuple[str, list[str], str]] = []

    def __init__(self, host, port, timeout=15):
        self.host = host
        self.port = port

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def sendmail(self, sender, recipients, msg):
        FakeSmtp.sent.append((sender, list(recipients), msg))
        return {}


class FakeFcm(FcmClient):
    def __init__(self, configured=True):
        super().__init__(creds_path="/nonexistent/firebase.json")
        self._configured = configured
        self.calls: list[dict] = []

    def is_configured(self) -> bool:
        return self._configured

    def get_client_config(self):
        if not self._configured:
            return None
        return {
            "project_id": "demo-proj",
            "app_id": "1:123:android:abc",
            "api_key": "demo-key",
            "sender_id": "123456",
        }

    def send_data(self, fcm_token: str, **payload_fields):
        msg = build_fcm_message(fcm_token, **payload_fields)
        self.calls.append(msg)
        return {
            "sent": True,
            "status": "sent",
            "priority": msg["message"]["android"]["priority"],
        }


class RoutingTests(unittest.TestCase):
    def test_default_routing_valid_and_has_no_pii_or_em_dash(self):
        raw = (SCRIPT_DIR / "default_routing.example.yaml").read_text(encoding="utf-8")
        self.assertNotIn("\u2014", raw)
        self.assertNotIn("@gmail.com", raw)
        self.assertNotIn("@vtext.com", raw)
        norm, norm_yaml, errors = parse_and_validate_yaml(raw)
        self.assertEqual(errors, [])
        self.assertEqual(norm["mode"], "parallel_shadow")
        self.assertEqual(len(norm["rules"]), 7)
        self.assertIsNotNone(norm_yaml)

    def test_rule_ordering_and_template_substitution(self):
        with tempfile.TemporaryDirectory() as tmp:
            engine = RoutingEngine(Path(tmp) / "routing.yaml")
            m_ev = engine.match({"source": "device_monitor", "state": "firing", "severity": "critical", "title": "Device offline"})
            self.assertEqual(m_ev.tier, "urgent")
            self.assertEqual(m_ev.auto_clear_poll_sec, 300)

            m_sensor = engine.match({"source": "nagios", "state": "firing", "severity": "warning", "title": "Living room thermostat offline"})
            self.assertEqual(m_sensor.channel_id, "sensors")
            self.assertEqual(m_sensor.flap_hold_sec, 600)

            m_nagios = engine.match({"source": "nagios", "state": "firing", "severity": "critical", "title": "srv-01/DISK critical"})
            self.assertEqual(m_nagios.channel_id, "infra-alerts")
            self.assertEqual(m_nagios.tier, "active_autoclear")

            m_vuln_clean = engine.match({"source": "vuln_scan", "state": "tick", "severity": "info", "title": "[vuln_scan] all clean"})
            self.assertEqual(m_vuln_clean.tier, "silent_tick")

            m_vuln_fail = engine.match({"source": "vuln_scan", "state": "firing", "severity": "warning", "title": "[vuln_scan] 2 failed"})
            self.assertEqual(m_vuln_fail.tier, "active_warning")

            m_media_tick = engine.match({"source": "media", "state": "tick", "severity": "info", "title": "Media event"})
            self.assertEqual(m_media_tick.tier, "silent_tick")

            m_digest = engine.match({"source": "digest", "state": "firing", "severity": "info", "title": "Weekly digest"})
            self.assertEqual(m_digest.tier, "email_todo_ping")

            m_unknown = engine.match({"source": "custom_app", "state": "tick", "severity": "info", "title": "hi"})
            self.assertEqual(m_unknown.channel_id, "custom_app")
            self.assertEqual(m_unknown.tier, "silent_tick")

    def test_validate_diff_and_atomic_write(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "routing.yaml"
            engine = RoutingEngine(path)
            cfg, _ = engine.snapshot()
            bad = json.loads(json.dumps(cfg))
            bad["rules"][0]["pattern"] = "[unclosed"
            _, _, _, errs = engine.validate_candidate(bad)
            self.assertTrue(any("regex" in e.lower() for e in errs))

            bad2 = json.loads(json.dumps(cfg))
            bad2["mode"] = "bogus"
            _, _, _, errs2 = engine.validate_candidate(bad2)
            self.assertTrue(any("mode" in e.lower() for e in errs2))

            good = json.loads(json.dumps(cfg))
            good["mode"] = "cutover_live"
            _, norm_yaml, diff, errs3 = engine.validate_candidate(good)
            self.assertEqual(errs3, [])
            self.assertIn("-mode: parallel_shadow", diff)
            self.assertIn("+mode: cutover_live", diff)

            saved, saved_yaml, _ = engine.apply_candidate(norm_yaml)
            self.assertEqual(saved["mode"], "cutover_live")
            self.assertEqual(engine.mode, "cutover_live")
            self.assertEqual(path.stat().st_mode & 0o777, 0o640)
            self.assertIn("cutover_live", path.read_text(encoding="utf-8"))
            self.assertEqual(diff_yaml(saved_yaml, saved_yaml), "")

    def test_mask_address_and_12h_format(self):
        self.assertEqual(mask_address("15551237600@vtext.com"), "***-7600@vtext.com")
        self.assertEqual(mask_address("alice@example.com"), "a***@example.com")
        formatted = format_12h(1798059600)
        self.assertTrue(formatted.endswith("AM") or formatted.endswith("PM"))


class FcmAndEngineTests(unittest.TestCase):
    def _make_app(self, tmp_dir: str, *, mode: str = "parallel_shadow"):
        routing_path = Path(tmp_dir) / "routing.yaml"
        recipients_path = Path(tmp_dir) / "recipients.yaml"
        recipients_path.write_text(
            yaml.safe_dump(
                {
                    "recipients": {
                        "primary_app": {"kind": "app", "address": ""},
                        "fallback_email": {"kind": "email", "address": "e-test@example.invalid"},
                        "secondary_sms": {"kind": "sms", "address": "15550007600@vtext.com"},
                    }
                }
            ),
            encoding="utf-8",
        )
        engine = RoutingEngine(routing_path)
        if mode != "parallel_shadow":
            cfg, _ = engine.snapshot()
            cfg["mode"] = mode
            engine.apply_candidate(cfg)

        FakeSmtp.sent = []
        emailer = AlertEmailer(
            recipients_path=str(recipients_path), smtp_factory=FakeSmtp
        )
        fcm = FakeFcm(configured=True)
        tasks = GoogleTasksClient(creds_path=Path(tmp_dir) / "missing-tasks.json")
        storage = AlertStorage(Path(tmp_dir) / "alert_hub.db")
        app = AlertHubApp(
            Config(
                db_path=str(Path(tmp_dir) / "alert_hub.db"),
                routing_path=str(routing_path),
                recipients_path=str(recipients_path),
                require_auth_email=True,
            ),
            routing=engine,
            storage=storage,
            fcm=fcm,
            tasks=tasks,
            emailer=emailer,
        )
        code, _ = storage.create_pair_code("admin@example.invalid")
        dev_id, token = storage.redeem_pair_code(code, "Pixel Test", "1.0.0")
        storage.update_device_fcm(dev_id, fcm_token="fcm-tok-1", battery_pct=88, unrestricted_battery=True, power_save_mode=False)
        return app, fcm, dev_id, token

    def test_fcm_priority_and_data_only_payload(self):
        self.assertEqual(priority_for("urgent", "notify"), "HIGH")
        self.assertEqual(priority_for("active_autoclear", "notify"), "HIGH")
        self.assertEqual(priority_for("active_warning", "notify"), "HIGH")
        self.assertEqual(priority_for("silent_tick", "cancel"), "HIGH")
        self.assertEqual(priority_for("silent_tick", "tick"), "NORMAL")
        self.assertEqual(priority_for("email_todo_ping", "notify"), "NORMAL")

        payload = build_fcm_message(
            "tok",
            event_id="evt_1",
            incident_id="inc_1",
            dedup_key="nagios:server:disk",
            push_action="notify",
            channel_id="infra-alerts",
            channel_label="Infra Alerts",
            tier="active_autoclear",
            severity="warning",
            state="firing",
            title="Disk warning",
            occurred_at=1798059600,
        )
        self.assertNotIn("notification", payload["message"])
        self.assertEqual(payload["message"]["android"]["priority"], "HIGH")
        self.assertTrue(all(isinstance(v, str) for v in payload["message"]["data"].values()))

    def test_shadow_mode_suppresses_vs_cutover_live_fallback_email(self):
        with tempfile.TemporaryDirectory() as tmp:
            app, fcm, _, _ = self._make_app(tmp, mode="parallel_shadow")
            try:
                now = 1_800_000_000
                res = app.ingest_normalized(
                    {
                        "source": "device_monitor",
                        "dedup_key": "device:ev:unplugged",
                        "state": "firing",
                        "severity": "critical",
                        "title": "EV unplugged",
                        "host": "garage",
                        "check_name": "ev",
                        "address": "",
                        "output": "32% SOC",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now,
                    },
                    now=now,
                )
                self.assertEqual(res["disposition"], "pushed")
                self.assertEqual(len(fcm.calls), 1)
                self.assertEqual(FakeSmtp.sent, [])
                # Advance past receipt timeout without ACK
                app.process_due_timers(now=now + 60)
                self.assertEqual(FakeSmtp.sent, [])
                self.assertGreaterEqual(app.storage.stats_7d(now=now + 60)["shadow_suppressed"], 1)
            finally:
                app.storage.close()

        with tempfile.TemporaryDirectory() as tmp:
            app, fcm, _, _ = self._make_app(tmp, mode="cutover_live")
            try:
                now = 1_800_000_000
                app.ingest_normalized(
                    {
                        "source": "nagios",
                        "dedup_key": "nagios:server:disk",
                        "state": "firing",
                        "severity": "warning",
                        "title": "Disk low",
                        "host": "server",
                        "check_name": "DISK",
                        "address": "10.20.30.2",
                        "output": "8% free",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now,
                    },
                    now=now,
                )
                self.assertEqual(FakeSmtp.sent, [])
                app.process_due_timers(now=now + 60)
                self.assertEqual(len(FakeSmtp.sent), 1)
            finally:
                app.storage.close()

    def test_per_channel_fallback_mode_controls_suppress_legacy_and_hub_delivery(self):
        with tempfile.TemporaryDirectory() as tmp:
            app, fcm, _, _ = self._make_app(tmp, mode="parallel_shadow")
            try:
                cfg, _ = app.routing.snapshot()
                cfg["channels"]["infra-alerts"]["fallback_mode"] = "app_only"
                cfg["channels"]["sensors"]["fallback_mode"] = "app_only"
                cfg["channels"]["infra-warnings"]["fallback_mode"] = "hub_fallback"
                cfg["channels"]["urgent"]["fallback_mode"] = "app_only"
                app.routing.apply_candidate(cfg)

                now = 1_800_000_000
                # 1) app_only in parallel_shadow returns suppress_legacy=True and sends no Hub email
                res1 = app.ingest_normalized(
                    {
                        "source": "nagios",
                        "dedup_key": "nagios:server:disk-apponly",
                        "state": "firing",
                        "severity": "warning",
                        "title": "Disk low",
                        "host": "server",
                        "check_name": "DISK",
                        "address": "10.20.30.2",
                        "output": "8% free",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now,
                    },
                    now=now,
                )
                self.assertIs(res1["suppress_legacy"], True)
                self.assertEqual(res1["fallback_mode"], "app_only")
                app.process_due_timers(now=now + 60)
                self.assertEqual(FakeSmtp.sent, [])

                # 2) Flap-held app_only channel pushes after hold, no fallback email
                res2 = app.ingest_normalized(
                    {
                        "source": "nagios",
                        "dedup_key": "nagios:hallway:temp-apponly",
                        "state": "firing",
                        "severity": "warning",
                        "title": "Temp sensor offline",
                        "host": "hallway",
                        "check_name": "sensor",
                        "address": "",
                        "output": "No reading",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now,
                    },
                    now=now,
                )
                self.assertIs(res2["suppress_legacy"], True)
                app.process_due_timers(now=now + 610)
                app.process_due_timers(now=now + 700)
                self.assertEqual(FakeSmtp.sent, [])

                # 3) Urgent channel with app_only suppresses ALL Hub external email/SMS too
                res3 = app.ingest_normalized(
                    {
                        "source": "device_monitor",
                        "dedup_key": "device:ev:apponly",
                        "state": "firing",
                        "severity": "critical",
                        "title": "EV unplugged",
                        "host": "garage",
                        "check_name": "ev",
                        "address": "",
                        "output": "28% SOC",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now,
                    },
                    now=now,
                )
                self.assertIs(res3["suppress_legacy"], True)
                app.process_due_timers(now=now + 60)
                self.assertEqual(FakeSmtp.sent, [])

                # 4) hub_fallback cuts over a single channel while global mode is still parallel_shadow
                res4 = app.ingest_normalized(
                    {
                        "source": "graylog",
                        "dedup_key": "graylog:auth:fail",
                        "state": "firing",
                        "severity": "warning",
                        "title": "Auth spike",
                        "host": "server",
                        "check_name": "auth",
                        "address": "",
                        "output": "12 failures",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now,
                    },
                    now=now,
                )
                self.assertIs(res4["suppress_legacy"], True)
                self.assertEqual(res4["fallback_mode"], "hub_fallback")
                app.process_due_timers(now=now + 60)
                self.assertEqual(len(FakeSmtp.sent), 1)
                self.assertEqual(FakeSmtp.sent[0][1], ["e-test@example.invalid"])

                # 5) legacy mode keeps suppress_legacy=False and sends no Hub email even in cutover_live
                FakeSmtp.sent.clear()
                cfg2, _ = app.routing.snapshot()
                cfg2["mode"] = "cutover_live"
                cfg2["channels"]["infra-warnings"]["fallback_mode"] = "legacy"
                app.routing.apply_candidate(cfg2)
                res5 = app.ingest_normalized(
                    {
                        "source": "graylog",
                        "dedup_key": "graylog:auth:fail2",
                        "state": "firing",
                        "severity": "warning",
                        "title": "Auth spike 2",
                        "host": "server",
                        "check_name": "auth2",
                        "address": "",
                        "output": "15 failures",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now + 100,
                    },
                    now=now + 100,
                )
                self.assertIs(res5["suppress_legacy"], False)
                self.assertEqual(res5["fallback_mode"], "legacy")
                app.process_due_timers(now=now + 160)
                self.assertEqual(FakeSmtp.sent, [])
            finally:
                app.storage.close()

    def test_flap_hold_4m_recovery_suppresses_push(self):
        with tempfile.TemporaryDirectory() as tmp:
            app, fcm, _, _ = self._make_app(tmp)
            try:
                now = 1_800_000_000
                r1 = app.ingest_normalized(
                    {
                        "source": "nagios",
                        "dedup_key": "nagios:hallway:thermostat",
                        "state": "firing",
                        "severity": "critical",
                        "title": "Thermostat offline",
                        "host": "hallway",
                        "check_name": "PING",
                        "address": "192.0.2.50",
                        "output": "CRITICAL",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now,
                    },
                    now=now,
                )
                self.assertEqual(r1["disposition"], "held")
                self.assertEqual(r1["channel_id"], "sensors")
                self.assertEqual(len(fcm.calls), 0)

                # Recover after 4 minutes (< 10 min flap_hold_sec=600)
                r2 = app.ingest_normalized(
                    {
                        "source": "nagios",
                        "dedup_key": "nagios:hallway:thermostat",
                        "state": "resolved",
                        "severity": "recovery",
                        "title": "Thermostat online",
                        "host": "hallway",
                        "check_name": "PING",
                        "address": "192.0.2.50",
                        "output": "OK",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now + 240,
                    },
                    now=now + 240,
                )
                self.assertEqual(r2["disposition"], "auto_cleared")
                self.assertEqual(len(fcm.calls), 0)

                # Timer past 10m must NOT push because incident already resolved!
                app.process_due_timers(now=now + 700)
                self.assertEqual(len(fcm.calls), 0)
            finally:
                app.storage.close()

    def test_snooze_expiry_resurfaces_and_recovery_cancels_quietly(self):
        with tempfile.TemporaryDirectory() as tmp:
            app, fcm, _, _ = self._make_app(tmp)
            try:
                now = 1_800_000_000
                r1 = app.ingest_normalized(
                    {
                        "source": "nagios",
                        "dedup_key": "nagios:server:swap",
                        "state": "firing",
                        "severity": "warning",
                        "title": "SWAP warning",
                        "host": "server",
                        "check_name": "SWAP",
                        "address": "10.20.30.2",
                        "output": "42% free",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now,
                    },
                    now=now,
                )
                inc_id = r1["incident_id"]
                self.assertEqual(len(fcm.calls), 1)
                app.perform_phone_action(inc_id, "snooze", snooze_minutes=30, now=now + 10)
                self.assertEqual(fcm.calls[-1]["message"]["data"]["push_action"], "cancel")

                # Resurface after 30 min if still firing
                app.process_due_timers(now=now + 10 + 1805)
                self.assertEqual(fcm.calls[-1]["message"]["data"]["push_action"], "notify")
                self.assertEqual(fcm.calls[-1]["message"]["android"]["priority"], "HIGH")

                # Snooze again, then resolve while snoozed -> quiet cancel, no resurface
                app.perform_phone_action(inc_id, "snooze", snooze_minutes=60, now=now + 2000)
                calls_before_resolve = len(fcm.calls)
                app.ingest_normalized(
                    {
                        "source": "nagios",
                        "dedup_key": "nagios:server:swap",
                        "state": "resolved",
                        "severity": "recovery",
                        "title": "SWAP ok",
                        "host": "server",
                        "check_name": "SWAP",
                        "address": "10.20.30.2",
                        "output": "80% free",
                        "kpis": [],
                        "details": [],
                        "deep_link_url": "",
                        "html_body": "",
                        "plain_body": "",
                        "legacy_notified": True,
                        "occurred_at": now + 2100,
                    },
                    now=now + 2100,
                )
                self.assertEqual(len(fcm.calls), calls_before_resolve + 1)
                self.assertEqual(fcm.calls[-1]["message"]["data"]["push_action"], "cancel")
                app.process_due_timers(now=now + 6000)
                self.assertEqual(len(fcm.calls), calls_before_resolve + 1)
            finally:
                app.storage.close()

    def test_private_ip_guard(self):
        self.assertTrue(is_private_client_ip("127.0.0.1"))
        self.assertTrue(is_private_client_ip("10.20.30.2"))
        self.assertTrue(is_private_client_ip("172.18.0.5"))
        self.assertTrue(is_private_client_ip("::1"))
        self.assertTrue(is_private_client_ip("::ffff:10.20.30.5"))
        self.assertFalse(is_private_client_ip("8.8.8.8"))
        self.assertFalse(is_private_client_ip("203.0.113.10"))
        self.assertFalse(is_private_client_ip("not-an-ip"))


class HttpContractTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        routing_path = Path(self.tmp.name) / "routing.yaml"
        db_path = Path(self.tmp.name) / "alert_hub.db"
        self.fcm = FakeFcm(configured=True)
        self.tasks = GoogleTasksClient(creds_path=Path(self.tmp.name) / "missing.json")
        self.emailer = AlertEmailer(
            recipients_path=str(Path(self.tmp.name) / "missing-rec.yaml"),
            smtp_factory=FakeSmtp,
        )
        self.app = AlertHubApp(
            Config(
                listen_host="127.0.0.1",
                listen_port=0,
                db_path=str(db_path),
                routing_path=str(routing_path),
                recipients_path=str(Path(self.tmp.name) / "missing-rec.yaml"),
                require_auth_email=True,
                timer_interval_sec=0.2,
            ),
            fcm=self.fcm,
            tasks=self.tasks,
            emailer=self.emailer,
        )
        from http.server import ThreadingHTTPServer

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(self.app))
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self._stop)

    def _stop(self):
        self.server.shutdown()
        self.server.server_close()
        self.app.storage.close()

    def _req(self, method: str, path: str, body=None, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        hdrs = dict(headers or {})
        raw = None
        if body is not None:
            raw = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        conn.request(method, path, body=raw, headers=hdrs)
        resp = conn.getresponse()
        data = resp.read()
        conn.close()
        return resp.status, dict(resp.getheaders()), data

    def test_full_end_to_end_http_contract(self):
        # 1. Health endpoint
        status, _, data = self._req("GET", "/api/v1/health")
        self.assertEqual(status, 200)
        health = json.loads(data)
        self.assertTrue(health["ok"])
        self.assertEqual(health["mode"], "parallel_shadow")
        self.assertTrue(health["fcm_configured"])
        self.assertFalse(health["tasks_api_configured"])

        # 1b. Public privacy policy endpoint (no auth required for Play Console)
        status, hdrs, priv_data = self._req("GET", "/api/v1/privacy")
        self.assertEqual(status, 200)
        self.assertIn("text/html", hdrs.get("Content-Type", ""))
        priv_text = priv_data.decode("utf-8")
        self.assertIn("Alert Hub Privacy Policy", priv_text)
        self.assertIn("com.impostorlabs.alerthub", priv_text)
        self.assertIn("impostor.labs@gmail.com", priv_text)
        self.assertNotIn("Home Alerts", priv_text)
        self.assertNotIn("\u2014", priv_text)

        # 2. Root redirects to /config and /config + /status serve UI
        status, hdrs, _ = self._req("GET", "/")
        self.assertEqual(status, 302)
        self.assertEqual(hdrs.get("Location"), "/config")
        status, _, ui_bytes = self._req("GET", "/config")
        self.assertEqual(status, 200)
        self.assertNotIn("\u2014", ui_bytes.decode("utf-8"))

        # 3. Admin auth + CSRF checks
        status, _, _ = self._req("GET", "/api/admin/state")
        self.assertEqual(status, 401)
        admin_hdrs = {"X-Forwarded-Email": "admin@example.invalid"}
        csrf_hdrs = {**admin_hdrs, "X-Requested-With": "alert-hub-ui"}
        status, _, _ = self._req("POST", "/api/admin/pair-code", {}, headers=admin_hdrs)
        self.assertEqual(status, 403)
        status, _, data = self._req("POST", "/api/admin/pair-code", {}, headers=csrf_hdrs)
        self.assertEqual(status, 200)
        pair_code = json.loads(data)["pairing_code"]

        # 4. Pair single-use + rate limit
        status, _, data = self._req(
            "POST",
            "/api/v1/pair",
            {"pairing_code": pair_code, "device_name": "Phone", "app_version": "1.0"},
        )
        self.assertEqual(status, 200)
        pair_resp = json.loads(data)
        token = pair_resp["device_token"]
        self.assertEqual(len(token), 64)
        self.assertEqual(pair_resp["firebase_config"]["project_id"], "demo-proj")

        # Reusing same code fails
        status, _, _ = self._req("POST", "/api/v1/pair", {"pairing_code": pair_code})
        self.assertEqual(status, 401)
        # Rate limit hits 429 after 5 attempts/min from same IP
        statuses = [
            self._req("POST", "/api/v1/pair", {"pairing_code": "BAD1-BAD2"})[0]
            for _ in range(4)
        ]
        self.assertEqual(statuses[-1], 429)

        # 5. Bearer auth required on /api/v1/sync and FCM update
        auth_hdrs = {"Authorization": f"Bearer {token}"}
        status, _, _ = self._req("GET", "/api/v1/sync")
        self.assertEqual(status, 401)
        status, _, _ = self._req(
            "POST",
            "/api/v1/devices/fcm",
            {"fcm_token": "tok-123", "battery_pct": 84, "power_save_mode": False, "unrestricted_battery": True},
            headers=auth_hdrs,
        )
        self.assertEqual(status, 200)

        # 6. Producer ingest + open-check + receipt + actions
        status, _, data = self._req(
            "POST",
            "/v1/events",
            {
                "source": "device_monitor",
                "dedup_key": "device:ev/status",
                "state": "firing",
                "severity": "critical",
                "title": "Device alert",
                "host": "garage",
                "output": "32% SOC",
                "html_body": "<p>Full HTML</p>",
            },
        )
        self.assertEqual(status, 202)
        ev = json.loads(data)
        self.assertEqual(ev["disposition"], "pushed")

        # URL-encoded open-check
        status, _, data = self._req("GET", "/v1/open-check/device%3Aev%2Fstatus")
        self.assertEqual(status, 200)
        self.assertTrue(json.loads(data)["open"])

        # Receipt ACK cancels fallback timer and records latency
        status, _, data = self._req(
            "POST",
            f"/api/v1/receipts/{ev['event_id']}",
            {"battery_pct": 83, "power_save_mode": False, "unrestricted_battery": True, "client_action": "displayed"},
            headers=auth_hdrs,
        )
        self.assertEqual(status, 200)
        self.assertIn("ack_latency_ms", json.loads(data))

        # Full event context returns html_body
        status, _, data = self._req("GET", f"/api/v1/events/{ev['event_id']}", headers=auth_hdrs)
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(data)["html_body"], "<p>Full HTML</p>")

        # Actions: ack, unack, task (client_intent), silence_30m
        for act in ("ack", "unack", "task", "silence_30m"):
            status, _, data = self._req(
                "POST",
                f"/api/v1/events/{ev['incident_id']}/action",
                {"action": act},
                headers=auth_hdrs,
            )
            self.assertEqual(status, 200)
            body = json.loads(data)
            if act == "task":
                self.assertEqual(body["created_via"], "client_intent")
            if act == "unack":
                self.assertIsNone(body["incident"]["acked_at"])

        # 7. Grafana, Graylog, and Seerr normalization webhooks
        status, _, data = self._req(
            "POST",
            "/v1/ingest/grafana",
            {
                "status": "firing",
                "alerts": [
                    {
                        "fingerprint": "abc123",
                        "status": "firing",
                        "labels": {"alertname": "HighCPU", "severity": "warning", "instance": "server"},
                        "annotations": {"summary": "CPU high", "description": "95% busy"},
                    }
                ],
            },
        )
        self.assertEqual(status, 202)
        self.assertEqual(json.loads(data)["count"], 1)

        status, _, _ = self._req(
            "POST",
            "/v1/ingest/graylog",
            {
                "event_definition_id": "ed1",
                "event_definition_title": "Log flood",
                "event": {"group_by_fields": {"source": "server", "application_name": "plex"}, "message": "flood"},
                "backlog": [{"timestamp": "2026-12-23T20:00:00Z", "message": f"line {i}"} for i in range(7)],
            },
        )
        self.assertEqual(status, 202)

        status, _, data = self._req(
            "POST",
            "/v1/ingest/seerr",
            {"notification_type": "MEDIA_FAILED", "subject": "Movie failed", "message": "404"},
        )
        self.assertEqual(status, 202)
        self.assertEqual(json.loads(data)["tier"], "silent_tick")

        status, _, data = self._req(
            "POST",
            "/v1/ingest/seerr",
            {"notification_type": "MEDIA_AVAILABLE", "subject": "Movie ready", "message": "Enjoy"},
        )
        self.assertEqual(status, 202)
        self.assertEqual(json.loads(data)["disposition"], "tick_stored")

        # 8. Sync includes active + ticks
        status, _, data = self._req("GET", "/api/v1/sync?since=0&limit=50", headers=auth_hdrs)
        self.assertEqual(status, 200)
        sync = json.loads(data)
        self.assertGreaterEqual(len(sync["active"]), 3)
        self.assertGreaterEqual(len(sync["ticks"]), 1)

    def test_v1_rejects_public_peer_ip(self):
        with mock.patch("server.is_private_client_ip", return_value=False):
            status, _, _ = self._req("POST", "/v1/events", {"source": "nagios", "title": "x"})
            self.assertEqual(status, 403)
            status, _, _ = self._req("GET", "/v1/open-check/foo")
            self.assertEqual(status, 403)

    def test_device_dedup_and_revoke(self):
        admin_hdrs = {"X-Forwarded-Email": "admin@example.com"}
        admin_mut = {**admin_hdrs, "X-Requested-With": "alert-hub-ui"}
        _, _, d1 = self._req("POST", "/api/admin/pair-code", {}, headers=admin_mut)
        c1 = json.loads(d1)["pairing_code"]
        st, _, p1 = self._req("POST", "/api/v1/pair", {"pairing_code": c1, "device_name": "Pixel Test"})
        self.assertEqual(st, 200)
        dev1 = json.loads(p1)["device_id"]

        _, _, d2 = self._req("POST", "/api/admin/pair-code", {}, headers=admin_mut)
        c2 = json.loads(d2)["pairing_code"]
        st, _, p2 = self._req("POST", "/api/v1/pair", {"pairing_code": c2, "device_name": "Pixel Test"})
        self.assertEqual(st, 200)
        dev2 = json.loads(p2)["device_id"]
        self.assertNotEqual(dev1, dev2)

        st, _, state_raw = self._req("GET", "/api/admin/state", headers=admin_hdrs)
        self.assertEqual(st, 200)
        active_ids = [d["device_id"] for d in json.loads(state_raw)["devices"]]
        self.assertNotIn(dev1, active_ids)
        self.assertIn(dev2, active_ids)

        st, _, _ = self._req("POST", f"/api/admin/devices/{dev2}/revoke", {}, headers=admin_mut)
        self.assertEqual(st, 200)
        st, _, state_raw2 = self._req("GET", "/api/admin/state", headers=admin_hdrs)
        self.assertNotIn(dev2, [d["device_id"] for d in json.loads(state_raw2)["devices"]])

    def test_channel_group_mode_validation_and_fcm_payload(self):
        import fcm
        import routing
        cfg = {
            "mode": "parallel_shadow",
            "channels": {
                "arr": {"label": "Arr", "tier": "silent_tick", "group_mode": "chat"},
                "alert": {"label": "Alert", "tier": "urgent", "group_mode": "individual"},
            },
            "rules": [
                {"id": "arr-rule", "sources": ["radarr"], "tier": "silent_tick", "channel": "arr", "recipients": ["primary_app"]},
                {"id": "bad-catch", "sources": ["*"], "tier": "silent_tick", "channel": "alert", "recipients": ["primary_app"]},
            ],
        }
        norm, _, errs = routing.validate_config(cfg)
        self.assertEqual(errs, [])
        self.assertEqual(norm["channels"]["arr"]["group_mode"], "chat")
        self.assertNotIn("group_mode", norm["channels"]["alert"])
        msg = fcm.build_fcm_message(
            "tok",
            event_id="e1",
            incident_id="i1",
            dedup_key="d1",
            push_action="tick",
            channel_id="arr",
            channel_label="Arr",
            group_mode="chat",
            tier="silent_tick",
            severity="info",
            state="tick",
            title="Movie Downloaded",
        )
        self.assertEqual(msg["message"]["data"]["group_mode"], "chat")

    def test_channel_fallback_mode_validation_and_admin_state(self):
        import routing
        cfg = {
            "mode": "parallel_shadow",
            "channels": {
                "arr": {"label": "Arr", "tier": "silent_tick", "fallback_mode": "app_only"},
                "alert": {"label": "Alert", "tier": "urgent", "fallback_mode": "inherit"},
                "infra": {"label": "Infra", "tier": "active_autoclear", "fallback_mode": "hub_fallback"},
                "old": {"label": "Old", "tier": "silent_tick", "email_enabled": False},
            },
            "rules": [
                {"id": "arr-rule", "sources": ["radarr"], "tier": "silent_tick", "channel": "arr", "recipients": ["primary_app"]},
                {"id": "catch", "sources": ["*"], "tier": "silent_tick", "channel": "alert", "recipients": ["primary_app"]},
            ],
        }
        norm, _, errs = routing.validate_config(cfg)
        self.assertEqual(errs, [])
        self.assertEqual(norm["channels"]["arr"]["fallback_mode"], "app_only")
        self.assertNotIn("fallback_mode", norm["channels"]["alert"])
        self.assertEqual(norm["channels"]["infra"]["fallback_mode"], "hub_fallback")
        # Legacy email_enabled: false migrates cleanly to fallback_mode: app_only
        self.assertEqual(norm["channels"]["old"]["fallback_mode"], "app_only")
        self.assertNotIn("email_enabled", norm["channels"]["old"])

        bad_cfg = {
            **cfg,
            "channels": {
                "arr": {"label": "Arr", "tier": "silent_tick", "fallback_mode": "bogus"},
            },
        }
        _, _, bad_errs = routing.validate_config(bad_cfg)
        self.assertTrue(any("fallback_mode" in e for e in bad_errs))

        admin_hdrs = {"X-Forwarded-Email": "admin@example.invalid"}
        admin_mut = {**admin_hdrs, "X-Requested-With": "alert-hub-ui"}
        st, _, state_raw = self._req("GET", "/api/admin/state", headers=admin_hdrs)
        self.assertEqual(st, 200)
        cur_routing = json.loads(state_raw)["routing"]
        cur_routing["channels"]["infra-alerts"]["fallback_mode"] = "app_only"
        st, _, _ = self._req("PUT", "/api/admin/routing", cur_routing, headers=admin_mut)
        self.assertEqual(st, 200)

        st, _, state_raw2 = self._req("GET", "/api/admin/state", headers=admin_hdrs)
        self.assertEqual(st, 200)
        channels_by_id = {c["id"]: c for c in json.loads(state_raw2)["channels"]}
        self.assertEqual(channels_by_id["infra-alerts"]["fallback_mode"], "app_only")
        self.assertEqual(channels_by_id["urgent"]["fallback_mode"], "inherit")

    def test_favicon_routes_and_html_links(self):
        st, hdrs, svg = self._req("GET", "/favicon.svg")
        self.assertEqual(st, 200)
        self.assertIn("image/svg+xml", hdrs.get("Content-Type", ""))
        self.assertIn(b"<svg", svg)
        self.assertIn(b"radialGradient", svg)
        self.assertIn(b"#2ef0b4", svg)
        self.assertIn(b"#0dbd8b", svg)

        st, hdrs, svg_pub = self._req("GET", "/api/v1/favicon.svg")
        self.assertEqual(st, 200)
        self.assertEqual(svg_pub, svg)

        st, hdrs, ico = self._req("GET", "/favicon.ico")
        self.assertEqual(st, 200)
        self.assertIn("image/x-icon", hdrs.get("Content-Type", ""))
        self.assertEqual(ico[:4], b"\x00\x00\x01\x00")

        st, hdrs, png = self._req("GET", "/apple-touch-icon.png")
        self.assertEqual(st, 200)
        self.assertIn("image/png", hdrs.get("Content-Type", ""))
        self.assertEqual(png[:8], b"\x89PNG\r\n\x1a\n")

        st, _, html_ui = self._req("GET", "/config")
        self.assertEqual(st, 200)
        self.assertIn(b'href="/favicon.svg"', html_ui)
        self.assertIn(b'href="/favicon.ico"', html_ui)
        self.assertIn(b'href="/apple-touch-icon.png"', html_ui)

        st, _, html_priv = self._req("GET", "/api/v1/privacy")
        self.assertEqual(st, 200)
        self.assertIn(b'href="/api/v1/favicon.svg"', html_priv)

    def test_mobile_config_gating_and_endpoints(self):
        admin_hdrs = {"X-Forwarded-Email": "admin@example.invalid"}
        admin_mut = {**admin_hdrs, "X-Requested-With": "alert-hub-ui"}

        # Pair a device -> defaults to is_admin=False
        _, _, d1 = self._req("POST", "/api/admin/pair-code", {}, headers=admin_mut)
        code = json.loads(d1)["pairing_code"]
        st, _, p1 = self._req("POST", "/api/v1/pair", {"pairing_code": code, "device_name": "Admin Pixel"})
        self.assertEqual(st, 200)
        pair_data = json.loads(p1)
        dev_id = pair_data["device_id"]
        auth_hdrs = {"Authorization": f"Bearer {pair_data['device_token']}"}

        # Sync reports mobile_config_allowed=False initially
        st, _, sync_raw = self._req("GET", "/api/v1/sync?since=0&limit=10", headers=auth_hdrs)
        self.assertEqual(st, 200)
        self.assertIs(json.loads(sync_raw)["mobile_config_allowed"], False)

        # Master switch OFF -> 403
        st, _, err_raw = self._req("GET", "/api/v1/config", headers=auth_hdrs)
        self.assertEqual(st, 403)
        self.assertIn("disabled", json.loads(err_raw)["error"].lower())

        # Enable master switch via web admin, but device is_admin still False -> 403
        _, _, state_raw = self._req("GET", "/api/admin/state", headers=admin_hdrs)
        cur_routing = json.loads(state_raw)["routing"]
        self.assertIs(cur_routing["mobile_config_enabled"], False)
        cur_routing["mobile_config_enabled"] = True
        st, _, _ = self._req("PUT", "/api/admin/routing", cur_routing, headers=admin_mut)
        self.assertEqual(st, 200)

        st, _, err_raw2 = self._req("GET", "/api/v1/config", headers=auth_hdrs)
        self.assertEqual(st, 403)
        self.assertIn("mobile admin", json.loads(err_raw2)["error"].lower())

        # Enable per-device Mobile Admin -> both switches ON
        st, _, adm_raw = self._req(
            "POST", f"/api/admin/devices/{dev_id}/admin", {"is_admin": True}, headers=admin_mut
        )
        self.assertEqual(st, 200)
        self.assertIs(json.loads(adm_raw)["is_admin"], True)

        # Sync now reports mobile_config_allowed=True
        st, _, sync_raw2 = self._req("GET", "/api/v1/sync?since=0&limit=10", headers=auth_hdrs)
        self.assertEqual(st, 200)
        self.assertIs(json.loads(sync_raw2)["mobile_config_allowed"], True)

        # GET /api/v1/config succeeds
        st, _, cfg_raw = self._req("GET", "/api/v1/config", headers=auth_hdrs)
        self.assertEqual(st, 200)
        cfg_data = json.loads(cfg_raw)
        self.assertTrue(cfg_data["ok"])
        self.assertIn("routing", cfg_data)
        self.assertIn("channels", cfg_data)

        # PUT /api/v1/config updates routing, creates .bak, and preserves mobile_config_enabled=True
        edited = cfg_data["routing"]
        edited["receipt_ack_timeout_sec"] = 90
        edited["mobile_config_enabled"] = False  # mobile cannot flip master switch
        st, _, put_raw = self._req("PUT", "/api/v1/config", edited, headers=auth_hdrs)
        self.assertEqual(st, 200)
        put_data = json.loads(put_raw)
        self.assertEqual(put_data["routing"]["receipt_ack_timeout_sec"], 90)
        self.assertIs(put_data["routing"]["mobile_config_enabled"], True)
        self.assertTrue(self.app.routing.routing_path.with_suffix(".yaml.bak").is_file())

        # POST /api/v1/config/validate & /api/v1/config/test
        st, _, val_raw = self._req("POST", "/api/v1/config/validate", edited, headers=auth_hdrs)
        self.assertEqual(st, 200)
        self.assertTrue(json.loads(val_raw)["valid"])

        st, _, test_raw = self._req(
            "POST",
            "/api/v1/config/test",
            {"routing": edited, "event": {"source": "nagios", "state": "firing", "severity": "warning", "title": "Test"}},
            headers=auth_hdrs,
        )
        self.assertEqual(st, 200)
        self.assertEqual(len(json.loads(test_raw)["matches"]), 1)

        # POST /api/v1/channels/<id>/mute and /api/v1/test-push
        st, _, mute_raw = self._req(
            "POST", "/api/v1/channels/infra-alerts/mute", {"minutes": 30}, headers=auth_hdrs
        )
        self.assertEqual(st, 200)
        self.assertGreater(json.loads(mute_raw)["muted_until"], 0)

        st, _, tp_raw = self._req("POST", "/api/v1/test-push", {"kind": "silent_tick"}, headers=auth_hdrs)
        self.assertEqual(st, 200)
        self.assertTrue(json.loads(tp_raw)["ok"])

        # Disabling device admin revokes access immediately
        st, _, _ = self._req(
            "POST", f"/api/admin/devices/{dev_id}/admin", {"is_admin": False}, headers=admin_mut
        )
        self.assertEqual(st, 200)
        st, _, _ = self._req("GET", "/api/v1/config", headers=auth_hdrs)
        self.assertEqual(st, 403)

if __name__ == "__main__":
    unittest.main()
