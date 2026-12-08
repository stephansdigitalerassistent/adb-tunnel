package ch.heuscher.adbtunnel

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Fetches and parses the local device-vault boot loader's status endpoint ([DEFAULT_STATUS_URL]).
 * Kept pure Kotlin + `org.json` so unit tests run directly on the JVM without Android dependencies.
 */
object AssistantStatus {
    const val DEFAULT_STATUS_URL = "http://127.0.0.1:8790/status"
    private const val CONNECT_TIMEOUT_MS = 2_000
    // Above PhoneBootLoader's 5 s Telegram getMe timeout on /status, so first-poll lookups do not read as unreachable.
    internal const val READ_TIMEOUT_MS = 6_500

    data class ServiceState(
        val name: String,
        val running: Boolean,
        val restarts: Int,
        val lastExitCode: Int?,
    )

    data class SetupState(
        val agyInstalled: Boolean = false,
        val agyAuthenticated: Boolean = false,
        val telegramConfigured: Boolean = false,
        val telegramBotUsername: String? = null,
        val profileConfigured: Boolean = false,
        val ownerBound: Boolean = false,
        val localApiEnabled: Boolean = false,
    )

    data class Snapshot(
        val reachable: Boolean,
        val ok: Boolean,
        val state: String,
        val deviceId: String,
        val lastHeartbeatAt: String?,
        val services: List<ServiceState>,
        val setup: SetupState? = null,
    )

    fun unreachable(): Snapshot = Snapshot(
        reachable = false,
        ok = false,
        state = "",
        deviceId = "",
        lastHeartbeatAt = null,
        services = emptyList(),
        setup = null,
    )

    fun parseJson(jsonText: String): Snapshot {
        if (jsonText.isBlank()) return unreachable()
        return try {
            val obj = JSONObject(jsonText)
            val ok = obj.optBoolean("ok", false)
            val state = obj.optNonNullString("state")
            val deviceId = obj.optNonNullString("deviceId")
            val lastHeartbeatAt = obj.optNonNullString("lastHeartbeatAt").ifEmpty { null }
            val servicesArr = obj.optJSONArray("services")
            val services = if (servicesArr == null) {
                emptyList()
            } else {
                buildList(servicesArr.length()) {
                    for (i in 0 until servicesArr.length()) {
                        val item = servicesArr.optJSONObject(i) ?: continue
                        add(
                            ServiceState(
                                name = item.optNonNullString("name"),
                                running = item.optBoolean("running", false),
                                restarts = item.optInt("restarts", 0),
                                lastExitCode = item.optIntOrNull("lastExitCode"),
                            )
                        )
                    }
                }
            }
            val setup = obj.optJSONObject("setup")?.let { s ->
                SetupState(
                    agyInstalled = s.optBoolean("agyInstalled", false),
                    agyAuthenticated = s.optBoolean("agyAuthenticated", false),
                    telegramConfigured = s.optBoolean("telegramConfigured", false),
                    telegramBotUsername = s.optNonNullString("telegramBotUsername").ifEmpty { null },
                    profileConfigured = s.optBoolean("profileConfigured", false),
                    ownerBound = s.optBoolean("ownerBound", false),
                    localApiEnabled = s.optBoolean("localApiEnabled", false),
                )
            }
            Snapshot(
                reachable = true,
                ok = ok,
                state = state,
                deviceId = deviceId,
                lastHeartbeatAt = lastHeartbeatAt,
                services = services,
                setup = setup,
            )
        } catch (_: Exception) {
            unreachable()
        }
    }

    fun fetch(url: String = DEFAULT_STATUS_URL): Snapshot {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                unreachable()
            } else {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseJson(body)
            }
        } catch (_: Exception) {
            unreachable()
        } finally {
            conn?.disconnect()
        }
    }

    fun shortServiceName(path: String): String {
        val file = path.trim().substringAfterLast('/').substringAfterLast('\\')
        val dot = file.lastIndexOf('.')
        return if (dot > 0) file.substring(0, dot) else file
    }

    /** The dashboard's everyday label for a service, falling back to [shortServiceName]. */
    fun friendlyServiceName(path: String): String {
        val short = shortServiceName(path)
        return FRIENDLY_SERVICE_NAMES[short.lowercase(Locale.ROOT)] ?: short.ifEmpty { path.trim() }
    }

    private val FRIENDLY_SERVICE_NAMES = mapOf(
        "gemini-daemon" to "KI-Assistent",
        "telegram-listener" to "Telegram",
        "whatsapp-listener" to "WhatsApp",
    )

    private val TELEGRAM_USERNAME_REGEX = Regex("^[A-Za-z0-9_]{3,64}$")

    /** Normalizes and validates a Telegram bot username (stripping one optional `@`), or null. */
    fun cleanTelegramUsername(username: String?): String? {
        val clean = username?.trim()?.removePrefix("@") ?: return null
        return clean.takeIf { TELEGRAM_USERNAME_REGEX.matches(it) }
    }

    /** Builds a `https://t.me/<bot>?start=hi` link for a valid Telegram username, or null. */
    fun telegramBotUrl(username: String?): String? =
        cleanTelegramUsername(username)?.let { "https://t.me/$it?start=hi" }

    fun formatRemaining(remainingMs: Long): String {
        val totalSeconds = remainingMs.coerceAtLeast(0L) / 1_000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.ROOT, "%02d:%02d Min.", minutes, seconds)
    }

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "").trim()

    private fun JSONObject.optIntOrNull(key: String): Int? {
        if (isNull(key)) return null
        return when (val raw = opt(key)) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }
}
