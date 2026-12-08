package ch.heuscher.adbtunnel

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class AssistantProfileClientTest {

    private var server: LocalHttpServer? = null
    private lateinit var baseUrl: String

    @Volatile
    private var storedProfile = AssistantProfileClient.Profile()

    @Volatile
    private var storedPrefs = AssistantProfileClient.Preferences()

    @Volatile
    private var claimDeepLink: String? = "https://t.me/MeinPhoneBot?start=claim_abc123xyz"

    @Volatile
    private var claimStatusCode: Int = 200

    @Volatile
    private var claimErrorBody: String? = null

    @Before
    fun setUp() {
        storedProfile = AssistantProfileClient.Profile()
        storedPrefs = AssistantProfileClient.Preferences()
        claimDeepLink = "https://t.me/MeinPhoneBot?start=claim_abc123xyz"
        claimStatusCode = 200
        claimErrorBody = null

        val srv = LocalHttpServer { req ->
            if (req.header("authorization") != "Bearer $VALID_TOKEN") {
                return@LocalHttpServer HttpResponse(401, """{"ok":false,"error":"unauthorized"}""")
            }
            when (req.path) {
                "/profile" -> handleProfile(req)
                "/preferences" -> handlePreferences(req)
                "/telegram/claim" -> handleTelegramClaim(req)
                else -> HttpResponse(404, """{"ok":false,"error":"not_found"}""")
            }
        }
        server = srv
        baseUrl = "http://127.0.0.1:${srv.port}"
    }

    @After
    fun tearDown() {
        server?.close()
        server = null
    }

    private fun handleProfile(req: HttpRequest): HttpResponse {
        return when (req.method) {
        "GET" -> HttpResponse(
            200,
            JSONObject()
                .put("ok", true)
                .put("profile", profileEnvelopeJson(storedProfile))
                .toString(),
        )
        "PUT" -> {
            val patch = try {
                JSONObject(req.body)
            } catch (_: Exception) {
                return HttpResponse(400, """{"ok":false,"error":"Invalid JSON"}""")
            }
            val email = patch.optString("email", "")
            if (email.isNotEmpty() && !email.contains("@")) {
                return HttpResponse(400, """{"ok":false,"error":"email format is invalid"}""")
            }
            val tz = patch.optString("timezone", AssistantProfileClient.DEFAULT_TIMEZONE)
            if (tz == "Invalid/Zone") {
                return HttpResponse(400, """{"ok":false,"error":"Invalid timezone: Invalid/Zone"}""")
            }
            storedProfile = AssistantProfileClient.Profile(
                ownerName = patch.optString("ownerName", storedProfile.ownerName),
                preferredAddress = patch.optString("preferredAddress", storedProfile.preferredAddress),
                city = patch.optString("city", storedProfile.city),
                timezone = tz.ifEmpty { storedProfile.timezone },
                email = email,
                ownerTelegramId = if (patch.has("ownerTelegramId")) {
                    patch.optString("ownerTelegramId", "")
                } else {
                    storedProfile.ownerTelegramId
                },
            )
            HttpResponse(
                200,
                JSONObject()
                    .put("ok", true)
                    .put("profile", profileEnvelopeJson(storedProfile))
                    .toString(),
            )
        }
            else -> HttpResponse(405, """{"error":"method_not_allowed"}""")
        }
    }

    private fun handlePreferences(req: HttpRequest): HttpResponse {
        return when (req.method) {
        "GET" -> HttpResponse(
            200,
            JSONObject()
                .put("ok", true)
                .put("preferences", preferencesEnvelopeJson(storedPrefs))
                .toString(),
        )
        "PUT" -> {
            val patch = try {
                JSONObject(req.body)
            } catch (_: Exception) {
                return HttpResponse(400, """{"ok":false,"error":"Invalid JSON"}""")
            }
            val briefing = patch.optString("briefingTime", "")
            if (briefing.isNotEmpty() && !Regex("^([01]\\d|2[0-3]):[0-5]\\d$").matches(briefing)) {
                return HttpResponse(400, """{"ok":false,"error":"briefingTime must be empty or HH:MM (24h)"}""")
            }
            val lang = patch.optString("language", "auto")
            if (lang !in setOf("auto", "de", "en", "fr", "it")) {
                return HttpResponse(400, """{"ok":false,"error":"language invalid"}""")
            }
            storedPrefs = AssistantProfileClient.parsePreferences(req.body)
            HttpResponse(
                200,
                JSONObject()
                    .put("ok", true)
                    .put("preferences", preferencesEnvelopeJson(storedPrefs))
                    .toString(),
            )
        }
            else -> HttpResponse(405, """{"error":"method_not_allowed"}""")
        }
    }

    private fun handleTelegramClaim(req: HttpRequest): HttpResponse {
        if (req.method != "POST") {
            return HttpResponse(405, """{"error":"method_not_allowed"}""")
        }
        val errBody = claimErrorBody
        if (claimStatusCode !in 200..299 || errBody != null) {
            return HttpResponse(claimStatusCode, errBody ?: """{"ok":false,"error":"claim_failed"}""")
        }
        val resp = JSONObject()
            .put("ok", true)
            .put("code", "abc123xyz")
            .put("expiresAt", "2026-12-08T04:00:00.000Z")
            .put("deepLink", claimDeepLink ?: JSONObject.NULL)
        return HttpResponse(200, resp.toString())
    }

    @Test
    fun profileJsonRoundTripAndEnvelopeParsing() {
        val defaults = AssistantProfileClient.parseProfile("{}")
        assertEquals(AssistantProfileClient.Profile(), defaults)
        assertEquals("Europe/Zurich", defaults.timezone)

        val profile = AssistantProfileClient.Profile(
            ownerName = "  Clara Muster ",
            preferredAddress = "Clara",
            city = "Bern",
            timezone = "Europe/Zurich",
            email = "clara@example.ch",
            ownerTelegramId = "77889900",
        )
        val json = AssistantProfileClient.profileToJson(profile)
        val parsed = AssistantProfileClient.parseProfile(json)
        assertEquals(profile.copy(ownerName = "Clara Muster"), parsed)

        // Blank ownerTelegramId is omitted from serialized PUT payload so existing binding is preserved.
        val withoutTg = AssistantProfileClient.Profile(ownerName = "Lukas", city = "Luzern")
        val withoutTgObj = JSONObject(AssistantProfileClient.profileToJson(withoutTg))
        assertFalse(withoutTgObj.has("ownerTelegramId"))
        assertEquals("Europe/Zurich", withoutTgObj.getString("timezone"))

        // Server envelope {"ok": true, "profile": {...}} with null fields falls back safely.
        val envelope = """
            {
              "ok": true,
              "profile": {
                "ownerName": "Marco",
                "preferredAddress": null,
                "city": "Lugano",
                "timezone": null,
                "email": null,
                "ownerTelegramId": null
              }
            }
        """.trimIndent()
        assertEquals(
            AssistantProfileClient.Profile(
                ownerName = "Marco",
                preferredAddress = "",
                city = "Lugano",
                timezone = "Europe/Zurich",
                email = "",
                ownerTelegramId = "",
            ),
            AssistantProfileClient.parseProfile(envelope),
        )
    }

    @Test
    fun preferencesJsonRoundTripAndEnvelopeParsing() {
        val defaults = AssistantProfileClient.parsePreferences("{}")
        assertEquals(AssistantProfileClient.Preferences(), defaults)

        val prefs = AssistantProfileClient.Preferences(
            assistantName = "Begleiter",
            language = "de",
            addressForm = "sie",
            verbosity = "detailed",
            quietHoursStart = "22:30",
            quietHoursEnd = "06:45",
            briefingTime = "07:15",
            autonomy = "proactive",
        )
        val json = AssistantProfileClient.preferencesToJson(prefs)
        assertEquals(prefs, AssistantProfileClient.parsePreferences(json))

        val envelope = """
            {
              "ok": true,
              "preferences": {
                "assistantName": "",
                "language": "fr",
                "addressForm": "du",
                "verbosity": "balanced",
                "quietHoursStart": null,
                "quietHoursEnd": "",
                "briefingTime": "08:00",
                "autonomy": "balanced"
              }
            }
        """.trimIndent()
        assertEquals(
            AssistantProfileClient.Preferences(
                assistantName = "Dein Assistent",
                language = "fr",
                addressForm = "du",
                verbosity = "balanced",
                quietHoursStart = "",
                quietHoursEnd = "",
                briefingTime = "08:00",
                autonomy = "balanced",
            ),
            AssistantProfileClient.parsePreferences(envelope),
        )
    }

    @Test
    fun claimResultParsingHandlesDeepLinkNullAndErrors() {
        val okClaim = AssistantProfileClient.parseClaimResult(
            """{"ok":true,"code":"c123","expiresAt":"2026-12-08T04:00:00Z","deepLink":"https://t.me/MyBot?start=claim_c123"}"""
        )
        assertTrue(okClaim.ok)
        assertEquals("c123", okClaim.code)
        assertEquals("2026-12-08T04:00:00Z", okClaim.expiresAt)
        assertEquals("https://t.me/MyBot?start=claim_c123", okClaim.deepLink)
        assertNull(okClaim.error)

        val nullLink = AssistantProfileClient.parseClaimResult(
            """{"ok":true,"code":"c123","expiresAt":"2026-12-08T04:00:00Z","deepLink":null}"""
        )
        assertTrue(nullLink.ok)
        assertNull(nullLink.deepLink)

        val errClaim = AssistantProfileClient.parseClaimResult("""{"ok":false,"error":"local_api_disabled"}""")
        assertFalse(errClaim.ok)
        assertEquals("local_api_disabled", errClaim.error)

        assertFalse(AssistantProfileClient.parseClaimResult("").ok)
        assertFalse(AssistantProfileClient.parseClaimResult("not-json").ok)
    }

    @Test
    fun localApiTokenSanitizationTrimsAndRejectsBlankOrNewlines() {
        assertEquals("tok_123", LocalApiAuth.sanitizeToken("  tok_123  "))
        assertNull(LocalApiAuth.sanitizeToken(null))
        assertNull(LocalApiAuth.sanitizeToken(""))
        assertNull(LocalApiAuth.sanitizeToken("   "))
        assertNull(LocalApiAuth.sanitizeToken("bad\r\nHeader: injected"))
        assertNull(LocalApiAuth.sanitizeToken("bad\ntoken"))
        assertNull(LocalApiAuth.sanitizeToken("bad\u0000token"))
    }

    @Test
    fun enforcesBearerTokenAndHandles401AcrossAllEndpoints() {
        for (badToken in listOf("", "wrong-secret")) {
            val getProf = AssistantProfileClient.fetchProfile(badToken, baseUrl)
            assertFalse(getProf.ok)
            assertEquals(401, getProf.statusCode)
            assertEquals("unauthorized", getProf.error)

            val putProf = AssistantProfileClient.saveProfile(badToken, AssistantProfileClient.Profile(ownerName = "X"), baseUrl)
            assertFalse(putProf.ok)
            assertEquals(401, putProf.statusCode)
            assertEquals("unauthorized", putProf.error)

            val getPrefs = AssistantProfileClient.fetchPreferences(badToken, baseUrl)
            assertFalse(getPrefs.ok)
            assertEquals(401, getPrefs.statusCode)
            assertEquals("unauthorized", getPrefs.error)

            val putPrefs = AssistantProfileClient.savePreferences(badToken, AssistantProfileClient.Preferences(), baseUrl)
            assertFalse(putPrefs.ok)
            assertEquals(401, putPrefs.statusCode)
            assertEquals("unauthorized", putPrefs.error)

            val claim = AssistantProfileClient.requestTelegramClaim(badToken, baseUrl)
            assertFalse(claim.ok)
            assertEquals("unauthorized", claim.error)
        }
    }

    @Test
    fun fetchesAndSavesProfileAndPreferencesAndPreservesBoundTelegramId() {
        storedProfile = AssistantProfileClient.Profile(ownerTelegramId = "99887766")

        val initProf = AssistantProfileClient.fetchProfile("  $VALID_TOKEN  ", "$baseUrl/")
        assertTrue(initProf.ok)
        assertEquals(200, initProf.statusCode)
        assertEquals("99887766", initProf.value?.ownerTelegramId)

        val savedProf = AssistantProfileClient.saveProfile(
            VALID_TOKEN,
            AssistantProfileClient.Profile(
                ownerName = "Anna Meier",
                preferredAddress = "Anna",
                city = "Zürich",
                email = "anna@meier.ch",
            ),
            baseUrl,
        )
        assertTrue(savedProf.ok)
        assertEquals(200, savedProf.statusCode)
        assertNotNull(savedProf.value)
        assertEquals("Anna Meier", savedProf.value!!.ownerName)
        assertEquals("Anna", savedProf.value!!.preferredAddress)
        assertEquals("Zürich", savedProf.value!!.city)
        assertEquals("anna@meier.ch", savedProf.value!!.email)
        // Existing claimed ownerTelegramId on server is preserved when blank locally.
        assertEquals("99887766", savedProf.value!!.ownerTelegramId)

        val initPrefs = AssistantProfileClient.fetchPreferences(VALID_TOKEN, baseUrl)
        assertTrue(initPrefs.ok)
        assertEquals("Dein Assistent", initPrefs.value?.assistantName)

        val updatedPrefs = AssistantProfileClient.Preferences(
            assistantName = "AnnaBot",
            language = "de",
            addressForm = "du",
            verbosity = "balanced",
            quietHoursStart = "22:00",
            quietHoursEnd = "07:00",
            briefingTime = "07:30",
            autonomy = "balanced",
        )
        val savedPrefs = AssistantProfileClient.savePreferences(VALID_TOKEN, updatedPrefs, baseUrl)
        assertTrue(savedPrefs.ok)
        assertEquals(200, savedPrefs.statusCode)
        assertEquals(updatedPrefs, savedPrefs.value)
    }

    @Test
    fun handles400ValidationErrorsAndTelegramClaimAndUnreachablePort() {
        val badProfile = AssistantProfileClient.saveProfile(
            VALID_TOKEN,
            AssistantProfileClient.Profile(email = "not-an-email"),
            baseUrl,
        )
        assertFalse(badProfile.ok)
        assertEquals(400, badProfile.statusCode)
        assertEquals("email format is invalid", badProfile.error)

        val badPrefs = AssistantProfileClient.savePreferences(
            VALID_TOKEN,
            AssistantProfileClient.Preferences(briefingTime = "25:99"),
            baseUrl,
        )
        assertFalse(badPrefs.ok)
        assertEquals(400, badPrefs.statusCode)
        assertTrue(badPrefs.error!!.contains("briefingTime"))

        val claim = AssistantProfileClient.requestTelegramClaim(VALID_TOKEN, baseUrl)
        assertTrue(claim.ok)
        assertEquals("abc123xyz", claim.code)
        assertEquals("https://t.me/MeinPhoneBot?start=claim_abc123xyz", claim.deepLink)

        claimDeepLink = null
        val claimWithoutBot = AssistantProfileClient.requestTelegramClaim(VALID_TOKEN, baseUrl)
        assertTrue(claimWithoutBot.ok)
        assertNull(claimWithoutBot.deepLink)

        claimStatusCode = 400
        claimErrorBody = """{"ok":false,"error":"telegram_not_configured"}"""
        val failedClaim = AssistantProfileClient.requestTelegramClaim(VALID_TOKEN, baseUrl)
        assertFalse(failedClaim.ok)
        assertEquals("telegram_not_configured", failedClaim.error)

        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val closedUrl = "http://127.0.0.1:$closedPort"
        val offlineProf = AssistantProfileClient.fetchProfile(VALID_TOKEN, closedUrl)
        assertFalse(offlineProf.ok)
        assertEquals(0, offlineProf.statusCode)
        assertEquals("network_error", offlineProf.error)

        val offlineClaim = AssistantProfileClient.requestTelegramClaim(VALID_TOKEN, closedUrl)
        assertFalse(offlineClaim.ok)
        assertEquals("network_error", offlineClaim.error)
    }

    @Test
    fun handlesMalformed200ResponsesAndRefusesHttpRedirects() {
        val redirectTargetHit = AtomicBoolean(false)
        LocalHttpServer {
            redirectTargetHit.set(true)
            HttpResponse(200, """{"ok":true}""")
        }.use { targetSrv ->
            val mode = AtomicReference("empty")
            LocalHttpServer {
                when (mode.get()) {
                    "empty" -> HttpResponse(200, "   ")
                    "invalid_json" -> HttpResponse(200, "not-json")
                    "ok_false_no_error" -> HttpResponse(200, """{"ok":false}""")
                    "ok_false_with_error" -> HttpResponse(200, """{"ok":false,"error":"local_api_disabled"}""")
                    "redirect" -> HttpResponse(
                        302,
                        "",
                        extraHeaders = mapOf("Location" to "http://127.0.0.1:${targetSrv.port}/profile"),
                    )
                    else -> HttpResponse(500, "")
                }
            }.use { customSrv ->
                val url = "http://127.0.0.1:${customSrv.port}"

                val emptyRes = AssistantProfileClient.fetchProfile(VALID_TOKEN, url)
                assertFalse(emptyRes.ok)
                assertEquals("empty_response", emptyRes.error)

                mode.set("invalid_json")
                val badJsonRes = AssistantProfileClient.fetchPreferences(VALID_TOKEN, url)
                assertFalse(badJsonRes.ok)
                assertEquals("invalid_json", badJsonRes.error)

                mode.set("ok_false_no_error")
                val okFalseRes = AssistantProfileClient.fetchProfile(VALID_TOKEN, url)
                assertFalse(okFalseRes.ok)
                assertEquals(200, okFalseRes.statusCode)
                assertEquals("request_failed", okFalseRes.error)

                mode.set("ok_false_with_error")
                val disabledRes = AssistantProfileClient.fetchProfile(VALID_TOKEN, url)
                assertFalse(disabledRes.ok)
                assertEquals("local_api_disabled", disabledRes.error)

                mode.set("redirect")
                val redirectProf = AssistantProfileClient.fetchProfile(VALID_TOKEN, url)
                assertFalse(redirectProf.ok)
                assertEquals(302, redirectProf.statusCode)
                val redirectClaim = AssistantProfileClient.requestTelegramClaim(VALID_TOKEN, url)
                assertFalse(redirectClaim.ok)
                assertFalse("Bearer token must never follow HTTP redirects", redirectTargetHit.get())
            }
        }
    }

    @Test
    fun validatesDialogInputsTelegramClaimDeepLinksAndFriendlyErrors() {
        assertEquals("07:30", TunnelActivity.normalizeTimeInput(" 7:30 "))
        assertEquals("00:05", TunnelActivity.normalizeTimeInput("0:05"))
        assertEquals("22:15", TunnelActivity.normalizeTimeInput("22:15"))
        assertEquals("", TunnelActivity.normalizeTimeInput("   "))

        assertTrue(TunnelActivity.isValidOptionalTime24h(""))
        assertTrue(TunnelActivity.isValidOptionalTime24h("00:00"))
        assertTrue(TunnelActivity.isValidOptionalTime24h("23:59"))
        assertFalse(TunnelActivity.isValidOptionalTime24h("24:00"))
        assertFalse(TunnelActivity.isValidOptionalTime24h("12:60"))
        assertFalse(TunnelActivity.isValidOptionalTime24h("7:5"))

        assertTrue(TunnelActivity.hasCompleteQuietHoursRange("", ""))
        assertTrue(TunnelActivity.hasCompleteQuietHoursRange("22:00", "07:00"))
        assertFalse(TunnelActivity.hasCompleteQuietHoursRange("22:00", ""))
        assertFalse(TunnelActivity.hasCompleteQuietHoursRange("", "07:00"))

        assertTrue(TunnelActivity.isValidOptionalEmail(""))
        assertTrue(TunnelActivity.isValidOptionalEmail("anna@beispiel.ch"))
        assertFalse(TunnelActivity.isValidOptionalEmail("not-an-email"))
        assertFalse(TunnelActivity.isValidOptionalEmail("a b@beispiel.ch"))

        assertTrue(TunnelActivity.isValidTelegramDeepLink("https://t.me/MeinPhoneBot?start=claim_abc123xyz"))
        assertTrue(TunnelActivity.isValidTelegramDeepLink("https://t.me/Mein_Bot_1"))
        assertFalse(TunnelActivity.isValidTelegramDeepLink("https://t.me/"))
        assertFalse(TunnelActivity.isValidTelegramDeepLink("https://t.me/ab"))
        assertFalse(TunnelActivity.isValidTelegramDeepLink("http://t.me/MeinPhoneBot?start=claim_abc"))
        assertFalse(TunnelActivity.isValidTelegramDeepLink("https://evil.example/MeinPhoneBot?start=claim_abc"))
        assertFalse(TunnelActivity.isValidTelegramDeepLink("https://t.me/MeinPhoneBot/evil"))
        assertFalse(TunnelActivity.isValidTelegramDeepLink("https://t.me/MeinPhoneBot?start=abc&other=1"))

        assertEquals(
            "https://t.me/MeinPhoneBot?start=claim_abc123",
            TunnelActivity.resolveTelegramClaimTargetUrl(
                AssistantProfileClient.ClaimResult(
                    ok = true,
                    code = "abc123",
                    deepLink = "https://t.me/MeinPhoneBot?start=claim_abc123",
                ),
                fallbackBotUsername = "OtherBot",
            ),
        )
        // Malformed deepLink falls back safely to plain https://t.me/<bot>.
        assertEquals(
            "https://t.me/MeinPhoneBot",
            TunnelActivity.resolveTelegramClaimTargetUrl(
                AssistantProfileClient.ClaimResult(ok = true, deepLink = "https://t.me/"),
                fallbackBotUsername = "@MeinPhoneBot",
            ),
        )
        // Failed claim falls back to plain https://t.me/<bot>, or null if bot username is unknown.
        assertEquals(
            "https://t.me/MeinPhoneBot",
            TunnelActivity.resolveTelegramClaimTargetUrl(
                AssistantProfileClient.ClaimResult(ok = false, error = "network_error"),
                fallbackBotUsername = "MeinPhoneBot",
            ),
        )
        assertNull(
            TunnelActivity.resolveTelegramClaimTargetUrl(
                AssistantProfileClient.ClaimResult(ok = false, error = "network_error"),
                fallbackBotUsername = null,
            ),
        )

        assertEquals("Assistent lokal nicht erreichbar", TunnelActivity.friendlyApiError("network_error"))
        assertEquals("Assistent lokal nicht erreichbar", TunnelActivity.friendlyApiError("empty_response"))
        assertEquals("Zugriff nicht autorisiert", TunnelActivity.friendlyApiError("unauthorized"))
        assertEquals("Lokale Schnittstelle nicht aktiv", TunnelActivity.friendlyApiError("local_api_disabled"))
        assertEquals("Ungültige Antwort vom Assistenten", TunnelActivity.friendlyApiError("invalid_json"))
        assertEquals("Anfrage fehlgeschlagen", TunnelActivity.friendlyApiError("request_failed"))
        assertEquals("Telegram ist noch nicht eingerichtet", TunnelActivity.friendlyApiError("telegram_not_configured"))
        assertEquals("Unbekannter Fehler", TunnelActivity.friendlyApiError(null))
    }

    private fun profileEnvelopeJson(p: AssistantProfileClient.Profile): JSONObject =
        JSONObject()
            .put("ownerName", p.ownerName)
            .put("preferredAddress", p.preferredAddress)
            .put("city", p.city)
            .put("timezone", p.timezone)
            .put("email", p.email)
            .put("ownerTelegramId", p.ownerTelegramId)

    private fun preferencesEnvelopeJson(p: AssistantProfileClient.Preferences): JSONObject =
        JSONObject()
            .put("assistantName", p.assistantName)
            .put("language", p.language)
            .put("addressForm", p.addressForm)
            .put("verbosity", p.verbosity)
            .put("quietHoursStart", p.quietHoursStart)
            .put("quietHoursEnd", p.quietHoursEnd)
            .put("briefingTime", p.briefingTime)
            .put("autonomy", p.autonomy)

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    ) {
        fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]
    }

    private data class HttpResponse(
        val statusCode: Int,
        val jsonBody: String,
        val extraHeaders: Map<String, String> = emptyMap(),
    )

    /**
     * Minimal loopback HTTP/1.1 test server built on [ServerSocket] (`java.base`) so Android unit
     * tests compile cleanly against AGP's Android bootclasspath without `jdk.httpserver`.
     */
    private class LocalHttpServer(private val handler: (HttpRequest) -> HttpResponse) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort

        init {
            thread(isDaemon = true, name = "test-local-http-$port") {
                while (!serverSocket.isClosed) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: SocketException) {
                        break
                    }
                    thread(isDaemon = true) {
                        client.use { sock ->
                            sock.soTimeout = 5_000
                            val input = BufferedInputStream(sock.getInputStream())
                            val requestLine = readAsciiLine(input) ?: return@use
                            val parts = requestLine.split(' ')
                            val method = parts.getOrNull(0).orEmpty()
                            val rawTarget = parts.getOrNull(1).orEmpty()
                            val path = rawTarget.substringBefore('?')

                            val headers = mutableMapOf<String, String>()
                            while (true) {
                                val line = readAsciiLine(input) ?: break
                                if (line.isEmpty()) break
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                                    val value = line.substring(colon + 1).trim()
                                    headers[key] = value
                                }
                            }

                            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                            val bodyBytes = ByteArray(contentLength)
                            var offset = 0
                            while (offset < contentLength) {
                                val read = input.read(bodyBytes, offset, contentLength - offset)
                                if (read < 0) break
                                offset += read
                            }
                            val body = String(bodyBytes, 0, offset, Charsets.UTF_8)

                            val resp = handler(HttpRequest(method, path, headers, body))
                            val payload = resp.jsonBody.toByteArray(Charsets.UTF_8)
                            val reason = when (resp.statusCode) {
                                200 -> "OK"
                                302 -> "Found"
                                400 -> "Bad Request"
                                401 -> "Unauthorized"
                                404 -> "Not Found"
                                405 -> "Method Not Allowed"
                                else -> "Status"
                            }
                            val headerText = buildString {
                                append("HTTP/1.1 ${resp.statusCode} $reason\r\n")
                                append("Content-Type: application/json; charset=utf-8\r\n")
                                for ((k, v) in resp.extraHeaders) {
                                    append("$k: $v\r\n")
                                }
                                append("Content-Length: ${payload.size}\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            val out = sock.getOutputStream()
                            out.write(headerText.toByteArray(Charsets.US_ASCII))
                            out.write(payload)
                            out.flush()
                        }
                    }
                }
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
        }

        private fun readAsciiLine(input: InputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.US_ASCII.name())
                if (b == '\n'.code) break
                if (b != '\r'.code) buf.write(b)
            }
            return buf.toString(Charsets.US_ASCII.name())
        }
    }

    companion object {
        private const val VALID_TOKEN = "local-secret-token-0123456789abcdef"
    }
}
