package com.impostorlabs.alerthub

import com.impostorlabs.alerthub.data.HubApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HubApiClientTest {
    @Test
    fun parsesHealthResponse() {
        val json = """
            {"ok": true, "server_time": 1766500000, "mode": "gmail_fallback", "fcm_configured": false, "tasks_api_configured": true}
        """.trimIndent()
        val resp = HubApiClient.parseHealthResponse(json)
        assertTrue(resp.ok)
        assertEquals(1766500000L, resp.serverTime)
        assertEquals("gmail_fallback", resp.mode)
        assertEquals(false, resp.fcmConfigured)
        assertEquals(true, resp.tasksApiConfigured)
    }

    @Test
    fun parsesPairResponseWithAndWithoutFirebaseConfig() {
        val withFb = """
            {
              "ok": true,
              "device_id": "dev-1",
              "device_token": "tok-abc",
              "server_url": "https://alerthub.example.com/",
              "firebase_config": {
                "project_id": "home-alerts-1",
                "app_id": "1:123:android:abc",
                "api_key": "fake-key",
                "sender_id": "123456"
              }
            }
        """.trimIndent()
        val parsed = HubApiClient.parsePairResponse(withFb, "https://fallback.invalid")
        assertEquals("dev-1", parsed.deviceId)
        assertEquals("tok-abc", parsed.deviceToken)
        assertEquals("https://alerthub.example.com", parsed.serverUrl)
        assertNotNull(parsed.firebaseConfig)
        assertEquals("home-alerts-1", parsed.firebaseConfig?.projectId)

        val withoutFb = """
            {"ok": true, "device_id": "dev-2", "device_token": "tok-xyz", "server_url": "https://alerthub.example.com", "firebase_config": null}
        """.trimIndent()
        val parsedNull = HubApiClient.parsePairResponse(withoutFb, "https://fallback.invalid")
        assertNull(parsedNull.firebaseConfig)
    }

    @Test
    fun parsesSyncPayloadWithChannelsAndEvents() {
        val json = """
            {
              "ok": true,
              "server_time": 1766500100,
              "firebase_config": null,
              "channels": [
                {"id": "nagios", "label": "Nagios", "tier": "urgent", "active_count": 1, "tick_count_7d": 5, "muted_until": null}
              ],
              "active": [
                {
                  "event_id": "e1",
                  "incident_id": "inc1",
                  "dedup_key": "nagios:box:cpu",
                  "channel_id": "nagios",
                  "channel_label": "Nagios",
                  "tier": "urgent",
                  "severity": "critical",
                  "state": "active",
                  "title": "CPU high on box",
                  "subtitle": "Load 12.4",
                  "host": "box",
                  "output": "CRITICAL - load average: 12.4",
                  "deep_link_url": "https://nagios.example.com",
                  "occurred_at": "2026-12-23T19:41:00Z",
                  "details": {"service": "CPU Load"}
                }
              ],
              "snoozed": [],
              "ticks": [
                {"event_id": "t1", "dedup_key": "cron:ok", "channel_id": "cron", "title": "Backup OK", "occurred_at": 1766499000}
              ]
            }
        """.trimIndent()
        val sync = HubApiClient.parseSyncResponse(json)
        assertEquals(1, sync.channels.size)
        assertEquals("nagios", sync.channels[0].id)
        assertEquals(1, sync.active.size)
        assertEquals("nagios:box:cpu", sync.active[0].dedupKey)
        assertTrue(sync.active[0].occurredAt > 1_700_000_000L)
        assertEquals(1, sync.ticks.size)
        assertEquals("tick", sync.ticks[0].state)
    }

    @Test
    fun parsesClientIntentAndApiTaskActionResponses() {
        val clientIntentJson = """
            {
              "ok": true,
              "action": "task",
              "created_via": "client_intent",
              "task_title": "Check NAS disk",
              "task_notes": "SMART warning on srv-01.example.com"
            }
        """.trimIndent()
        val clientResp = HubApiClient.parseActionResponse(clientIntentJson, "task")
        assertEquals("client_intent", clientResp.createdVia)
        assertEquals("Check NAS disk", clientResp.taskTitle)
        assertEquals("SMART warning on srv-01.example.com", clientResp.taskNotes)

        val apiJson = """
            {"ok": true, "action": "task", "created_via": "api", "task_id": "task-999", "message": "Task created"}
        """.trimIndent()
        val apiResp = HubApiClient.parseActionResponse(apiJson, "task")
        assertEquals("api", apiResp.createdVia)
        assertEquals("task-999", apiResp.taskId)
        assertEquals("Task created", apiResp.message)
    }

    @Test
    fun encodesPathSegmentsSafely() {
        assertEquals("evt%2F123%20a", HubApiClient.encodePathSegment("evt/123 a"))
    }

    @Test
    fun parsesAndSerializesHubConfigRoundTrip() {
        val json = """
            {
              "ok": true,
              "server_time": 1766500200,
              "mode": "cutover_live",
              "fcm_configured": true,
              "tasks_api_configured": false,
              "routing": {
                "mode": "cutover_live",
                "receipt_ack_timeout_sec": 60,
                "fallback_email_enabled": true,
                "mobile_config_enabled": true,
                "channels": {
                  "media": {"label": "Media", "tier": "silent_tick", "group_mode": "chat", "fallback_mode": "app_only"},
                  "urgent": {"label": "Urgent", "tier": "urgent"}
                },
                "rules": [
                  {
                    "id": "nagios-crit",
                    "description": "Critical alerts",
                    "enabled": true,
                    "sources": ["nagios"],
                    "pattern": "CRITICAL",
                    "states": ["firing"],
                    "severities": ["critical"],
                    "tier": "urgent",
                    "channel": "urgent",
                    "flap_hold_sec": 30,
                    "auto_clear_poll_sec": 0,
                    "recipients": ["primary_app"]
                  }
                ]
              },
              "channels": [
                {"id": "media", "label": "Media", "tier": "silent_tick", "active_count": 0, "tick_count_7d": 12, "muted_until": null}
              ],
              "recipients": [
                {"key": "primary_app", "kind": "app", "label": "App", "target_masked": "Android App (FCM)"}
              ]
            }
        """.trimIndent()
        val cfgResp = HubApiClient.parseHubConfigResponse(json)
        assertTrue(cfgResp.ok)
        assertEquals("cutover_live", cfgResp.routing.mode)
        assertEquals(60, cfgResp.routing.receiptAckTimeoutSec)
        assertEquals(true, cfgResp.routing.mobileConfigEnabled)
        assertEquals("chat", cfgResp.routing.channels["media"]?.groupMode)
        assertEquals("app_only", cfgResp.routing.channels["media"]?.fallbackMode)
        assertEquals(1, cfgResp.routing.rules.size)
        assertEquals("nagios-crit", cfgResp.routing.rules[0].id)

        val serialized = HubApiClient.serializeRoutingConfig(cfgResp.routing)
        val reparsed = HubApiClient.parseRoutingConfig(serialized)
        assertEquals(cfgResp.routing.mode, reparsed.mode)
        assertEquals(cfgResp.routing.receiptAckTimeoutSec, reparsed.receiptAckTimeoutSec)
        assertEquals(cfgResp.routing.channels["media"], reparsed.channels["media"])
        assertEquals(cfgResp.routing.rules, reparsed.rules)
    }
}
