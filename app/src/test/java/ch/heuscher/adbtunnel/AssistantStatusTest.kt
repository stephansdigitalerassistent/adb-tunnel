package ch.heuscher.adbtunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class AssistantStatusTest {

    @Test
    fun parsesRunningSnapshotWithServicesAndHeartbeat() {
        val json = """
            {
              "ok": true,
              "state": "running",
              "deviceId": "pixel-6a",
              "lastHeartbeatAt": "2026-12-06T11:30:00.000Z",
              "services": [
                {"name": "src/core/gemini-daemon.mjs", "running": true, "restarts": 0, "lastExitCode": null},
                {"name": "src/agents/whatsapp-bridge.mjs", "running": false, "restarts": 2, "lastExitCode": 1}
              ]
            }
        """.trimIndent()

        val snap = AssistantStatus.parseJson(json)
        assertTrue(snap.reachable)
        assertTrue(snap.ok)
        assertEquals("running", snap.state)
        assertEquals("pixel-6a", snap.deviceId)
        assertEquals("2026-12-06T11:30:00.000Z", snap.lastHeartbeatAt)
        assertEquals(2, snap.services.size)

        assertEquals("src/core/gemini-daemon.mjs", snap.services[0].name)
        assertTrue(snap.services[0].running)
        assertEquals(0, snap.services[0].restarts)
        assertNull(snap.services[0].lastExitCode)

        assertEquals("src/agents/whatsapp-bridge.mjs", snap.services[1].name)
        assertFalse(snap.services[1].running)
        assertEquals(2, snap.services[1].restarts)
        assertEquals(1, snap.services[1].lastExitCode)
    }

    @Test
    fun handlesMissingAndNullFieldsSafely() {
        val partial = """
            {
              "state": "starting",
              "deviceId": null,
              "lastHeartbeatAt": null,
              "services": [
                {"name": "src/core/worker.mjs"}
              ]
            }
        """.trimIndent()

        val snap = AssistantStatus.parseJson(partial)
        assertTrue(snap.reachable)
        assertFalse(snap.ok)
        assertEquals("starting", snap.state)
        assertEquals("", snap.deviceId)
        assertNull(snap.lastHeartbeatAt)
        assertEquals(1, snap.services.size)
        assertEquals("src/core/worker.mjs", snap.services[0].name)
        assertFalse(snap.services[0].running)
        assertEquals(0, snap.services[0].restarts)
        assertNull(snap.services[0].lastExitCode)

        val empty = AssistantStatus.parseJson("{}")
        assertTrue(empty.reachable)
        assertFalse(empty.ok)
        assertEquals("", empty.state)
        assertEquals("", empty.deviceId)
        assertNull(empty.lastHeartbeatAt)
        assertTrue(empty.services.isEmpty())
    }

    @Test
    fun returnsUnreachableOnInvalidJson() {
        for (raw in listOf("", "   ", "not json", "[1, 2, 3]")) {
            val snap = AssistantStatus.parseJson(raw)
            assertFalse("Expected unreachable for '$raw'", snap.reachable)
            assertFalse(snap.ok)
            assertEquals("", snap.state)
            assertTrue(snap.services.isEmpty())
        }
    }

    @Test
    fun skipsNonObjectServiceEntries() {
        val json = """
            {
              "ok": false,
              "state": "offline",
              "services": [null, "bad", {"name": "src/core/gemini-daemon.mjs", "running": true, "restarts": 1, "lastExitCode": 0}]
            }
        """.trimIndent()

        val snap = AssistantStatus.parseJson(json)
        assertTrue(snap.reachable)
        assertEquals("offline", snap.state)
        assertEquals(1, snap.services.size)
        assertEquals("src/core/gemini-daemon.mjs", snap.services[0].name)
        assertTrue(snap.services[0].running)
        assertEquals(1, snap.services[0].restarts)
        assertEquals(0, snap.services[0].lastExitCode)
    }

    @Test
    fun shortensServiceNamesFromPaths() {
        assertEquals("gemini-daemon", AssistantStatus.shortServiceName("src/core/gemini-daemon.mjs"))
        assertEquals("whatsapp-bridge", AssistantStatus.shortServiceName("src/agents/whatsapp-bridge.js"))
        assertEquals("gemini-daemon", AssistantStatus.shortServiceName("gemini-daemon.mjs"))
        assertEquals("gemini-daemon", AssistantStatus.shortServiceName("gemini-daemon"))
        assertEquals("worker", AssistantStatus.shortServiceName("src\\core\\worker.ts"))
        assertEquals("my.service", AssistantStatus.shortServiceName("src/my.service.mjs"))
        assertEquals(".hidden", AssistantStatus.shortServiceName(".hidden"))
        assertEquals("", AssistantStatus.shortServiceName(""))
    }

    @Test
    fun mapsServicesToFriendlyLabels() {
        assertEquals("KI-Assistent", AssistantStatus.friendlyServiceName("src/core/gemini-daemon.mjs"))
        assertEquals("Telegram", AssistantStatus.friendlyServiceName("src/agents/telegram-listener.mjs"))
        assertEquals("WhatsApp", AssistantStatus.friendlyServiceName("whatsapp-listener"))
        assertEquals("WhatsApp", AssistantStatus.friendlyServiceName("src/WhatsApp-Listener.js"))
        assertEquals("worker", AssistantStatus.friendlyServiceName("src/core/worker.mjs"))
        assertEquals("", AssistantStatus.friendlyServiceName(""))
        assertEquals("src/", AssistantStatus.friendlyServiceName(" src/ "))
    }

    @Test
    fun formatsRemainingDuration() {
        assertEquals("29:45 Min.", AssistantStatus.formatRemaining(29 * 60_000L + 45_000L))
        assertEquals("30:00 Min.", AssistantStatus.formatRemaining(30 * 60_000L))
        assertEquals("01:05 Min.", AssistantStatus.formatRemaining(65_000L))
        assertEquals("00:00 Min.", AssistantStatus.formatRemaining(0L))
        assertEquals("00:00 Min.", AssistantStatus.formatRemaining(-5_000L))
    }

    @Test
    fun parsesSetupStateWhenPresentAndHandlesMissingOrInvalid() {
        val withSetup = AssistantStatus.parseJson(
            """
            {
              "ok": true,
              "state": "running",
              "setup": {
                "agyInstalled": true,
                "agyAuthenticated": false,
                "telegramConfigured": true,
                "telegramBotUsername": "@Mein_Bot_1"
              }
            }
            """.trimIndent()
        )
        assertTrue(withSetup.reachable)
        assertEquals(
            AssistantStatus.SetupState(
                agyInstalled = true,
                agyAuthenticated = false,
                telegramConfigured = true,
                telegramBotUsername = "@Mein_Bot_1",
                profileConfigured = false,
                ownerBound = false,
                localApiEnabled = false,
            ),
            withSetup.setup,
        )

        val fullSetup = AssistantStatus.parseJson(
            """
            {
              "ok": true,
              "state": "running",
              "setup": {
                "agyInstalled": true,
                "agyAuthenticated": true,
                "telegramConfigured": true,
                "telegramBotUsername": "PhoneBot",
                "profileConfigured": true,
                "ownerBound": true,
                "localApiEnabled": true
              }
            }
            """.trimIndent()
        )
        assertEquals(
            AssistantStatus.SetupState(
                agyInstalled = true,
                agyAuthenticated = true,
                telegramConfigured = true,
                telegramBotUsername = "PhoneBot",
                profileConfigured = true,
                ownerBound = true,
                localApiEnabled = true,
            ),
            fullSetup.setup,
        )

        val partialSetup = AssistantStatus.parseJson(
            """
            {
              "ok": false,
              "state": "starting",
              "setup": {
                "agyInstalled": true,
                "telegramBotUsername": "   "
              }
            }
            """.trimIndent()
        )
        assertEquals(
            AssistantStatus.SetupState(
                agyInstalled = true,
                agyAuthenticated = false,
                telegramConfigured = false,
                telegramBotUsername = null,
            ),
            partialSetup.setup,
        )

        val noSetup = AssistantStatus.parseJson("""{"ok":true,"state":"running"}""")
        assertNull(noSetup.setup)

        val nullSetup = AssistantStatus.parseJson("""{"ok":true,"state":"running","setup":null}""")
        assertNull(nullSetup.setup)

        val badTypeSetup = AssistantStatus.parseJson("""{"ok":true,"state":"running","setup":"ignored"}""")
        assertNull(badTypeSetup.setup)
    }

    @Test
    fun validatesAndBuildsTelegramBotUrl() {
        assertEquals("https://t.me/mein_bot?start=hi", AssistantStatus.telegramBotUrl("mein_bot"))
        assertEquals("https://t.me/MeinBot_123?start=hi", AssistantStatus.telegramBotUrl("@MeinBot_123"))
        assertEquals("https://t.me/abc?start=hi", AssistantStatus.telegramBotUrl("  @abc  "))
        assertEquals("https://t.me/${"a".repeat(64)}?start=hi", AssistantStatus.telegramBotUrl("a".repeat(64)))

        assertEquals("MeinBot_123", AssistantStatus.cleanTelegramUsername("@MeinBot_123"))

        val invalid = listOf(
            null,
            "",
            "   ",
            "@",
            "@@mein_bot",
            "ab",
            "@ab",
            "a".repeat(65),
            "mein-bot",
            "mein.bot",
            "mein bot",
            "bot?start=evil",
            "bot/path",
            "bot\nfoo",
        )
        for (candidate in invalid) {
            assertNull("Expected null for '$candidate'", AssistantStatus.telegramBotUrl(candidate))
            assertNull("Expected null clean username for '$candidate'", AssistantStatus.cleanTelegramUsername(candidate))
        }
    }

    @Test
    fun fetchParsesHttp200AndHandlesNon200AndUnreachablePort() {
        val okPort = serveOnce(
            "HTTP/1.1 200 OK",
            """{"ok":true,"state":"running","deviceId":"s23","lastHeartbeatAt":null,"services":[{"name":"src/core/gemini-daemon.mjs","running":true}]}""",
        )
        val okSnap = AssistantStatus.fetch("http://127.0.0.1:$okPort/status")
        assertTrue(okSnap.reachable)
        assertTrue(okSnap.ok)
        assertEquals("running", okSnap.state)
        assertEquals("s23", okSnap.deviceId)
        assertEquals(1, okSnap.services.size)

        val errPort = serveOnce("HTTP/1.1 503 Service Unavailable", """{"ok":false}""")
        val errSnap = AssistantStatus.fetch("http://127.0.0.1:$errPort/status")
        assertFalse(errSnap.reachable)

        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val closedSnap = AssistantStatus.fetch("http://127.0.0.1:$closedPort/status")
        assertFalse(closedSnap.reachable)

        assertTrue(
            "READ_TIMEOUT_MS must exceed PhoneBootLoader's 5 s Telegram getMe timeout",
            AssistantStatus.READ_TIMEOUT_MS >= 6_000,
        )
        val delayedPort = serveOnce(
            "HTTP/1.1 200 OK",
            """{"ok":true,"state":"running","setup":{"telegramConfigured":true,"telegramBotUsername":"DelayedBot"}}""",
            delayMs = 150L,
        )
        val delayedSnap = AssistantStatus.fetch("http://127.0.0.1:$delayedPort/status")
        assertTrue(delayedSnap.reachable)
        assertEquals("DelayedBot", delayedSnap.setup?.telegramBotUsername)
    }

    @Test
    fun routesDashboardAndHeadlessLaunchesCorrectly() {
        // Normal launcher tap opens dashboard.
        assertFalse(
            TunnelActivity.shouldRunHeadless(
                hasIntent = true,
                action = "android.intent.action.MAIN",
                hasLauncherCategory = true,
                hasRemotePortExtra = false,
                hasPairCodeExtra = false,
                hasSetupInProgressExtra = false,
            )
        )
        // Explicit setupInProgress opens dashboard with or without MAIN + LAUNCHER.
        assertFalse(
            TunnelActivity.shouldRunHeadless(
                hasIntent = true,
                action = null,
                hasLauncherCategory = false,
                hasRemotePortExtra = false,
                hasPairCodeExtra = false,
                hasSetupInProgressExtra = true,
            )
        )
        // Bare `am start -n .../.TunnelActivity` stays headless.
        assertTrue(
            TunnelActivity.shouldRunHeadless(
                hasIntent = true,
                action = null,
                hasLauncherCategory = false,
                hasRemotePortExtra = false,
                hasPairCodeExtra = false,
                hasSetupInProgressExtra = false,
            )
        )
        // Automation extras and USB attach always stay headless, even if MAIN + LAUNCHER or setupInProgress is set.
        assertTrue(
            TunnelActivity.shouldRunHeadless(
                hasIntent = true,
                action = "android.intent.action.MAIN",
                hasLauncherCategory = true,
                hasRemotePortExtra = true,
                hasPairCodeExtra = false,
                hasSetupInProgressExtra = true,
            )
        )
        assertTrue(
            TunnelActivity.shouldRunHeadless(
                hasIntent = true,
                action = "android.intent.action.MAIN",
                hasLauncherCategory = true,
                hasRemotePortExtra = false,
                hasPairCodeExtra = true,
                hasSetupInProgressExtra = false,
            )
        )
        assertTrue(
            TunnelActivity.shouldRunHeadless(
                hasIntent = true,
                action = "android.hardware.usb.action.USB_DEVICE_ATTACHED",
                hasLauncherCategory = false,
                hasRemotePortExtra = false,
                hasPairCodeExtra = false,
                hasSetupInProgressExtra = true,
            )
        )
        // Installer handoff with MAIN + LAUNCHER + localApiToken opens dashboard (never headless).
        assertFalse(
            TunnelActivity.shouldRunHeadless(
                hasIntent = true,
                action = "android.intent.action.MAIN",
                hasLauncherCategory = true,
                hasRemotePortExtra = false,
                hasPairCodeExtra = false,
                hasSetupInProgressExtra = false,
                hasLocalApiTokenExtra = true,
            )
        )
        // Bare `am start -n .../.TunnelActivity --es localApiToken ...` without MAIN/LAUNCHER stays headless.
        assertTrue(
            TunnelActivity.shouldRunHeadless(
                hasIntent = true,
                action = null,
                hasLauncherCategory = false,
                hasRemotePortExtra = false,
                hasPairCodeExtra = false,
                hasSetupInProgressExtra = false,
                hasLocalApiTokenExtra = true,
            )
        )
        assertTrue(
            TunnelActivity.shouldRunHeadless(
                hasIntent = false,
                action = null,
                hasLauncherCategory = false,
                hasRemotePortExtra = false,
                hasPairCodeExtra = false,
                hasSetupInProgressExtra = false,
            )
        )
    }

    private fun serveOnce(statusLine: String, body: String, delayMs: Long = 0L): Int {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        thread(isDaemon = true) {
            server.use { srv ->
                srv.soTimeout = 5_000
                srv.accept().use { client ->
                    client.soTimeout = 5_000
                    val reader = client.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    if (delayMs > 0L) Thread.sleep(delayMs)
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val header =
                        "$statusLine\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    val out = client.getOutputStream()
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    out.write(bytes)
                    out.flush()
                }
            }
        }
        return port
    }
}
