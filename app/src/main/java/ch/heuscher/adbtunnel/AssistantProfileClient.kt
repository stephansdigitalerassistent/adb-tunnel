package ch.heuscher.adbtunnel

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pure Kotlin HTTP + JSON client for the local Termux boot-loader profile, preferences, and
 * 1-tap Telegram claim endpoints (`http://127.0.0.1:8790`).
 *
 * Kept free of Android runtime classes so unit tests run directly on the JVM, and disables
 * HTTP redirects so the `Authorization: Bearer <token>` header never leaves the configured host.
 */
object AssistantProfileClient {
    const val DEFAULT_BASE_URL = "http://127.0.0.1:8790"
    const val DEFAULT_TIMEZONE = "Europe/Zurich"
    const val DEFAULT_ASSISTANT_NAME = "Dein Assistent"

    private const val CONNECT_TIMEOUT_MS = 2_000
    // Exceeds PhoneBootLoader's 5 s Telegram getMe lookup during POST /telegram/claim.
    internal const val READ_TIMEOUT_MS = 6_500

    data class Profile(
        val ownerName: String = "",
        val preferredAddress: String = "",
        val city: String = "",
        val timezone: String = DEFAULT_TIMEZONE,
        val email: String = "",
        val ownerTelegramId: String = "",
    )

    data class Preferences(
        val assistantName: String = DEFAULT_ASSISTANT_NAME,
        val language: String = "auto",
        val addressForm: String = "du",
        val verbosity: String = "concise",
        val quietHoursStart: String = "",
        val quietHoursEnd: String = "",
        val briefingTime: String = "",
        val autonomy: String = "ask",
    )

    data class ClaimResult(
        val ok: Boolean,
        val code: String? = null,
        val expiresAt: String? = null,
        val deepLink: String? = null,
        val error: String? = null,
    )

    data class ApiResult<T>(
        val ok: Boolean,
        val value: T? = null,
        val statusCode: Int = 0,
        val error: String? = null,
    )

    fun parseProfile(jsonText: String): Profile {
        val root = JSONObject(jsonText)
        val obj = root.optJSONObject("profile") ?: root
        return Profile(
            ownerName = obj.optNonNullString("ownerName"),
            preferredAddress = obj.optNonNullString("preferredAddress"),
            city = obj.optNonNullString("city"),
            timezone = obj.optNonNullString("timezone").ifEmpty { DEFAULT_TIMEZONE },
            email = obj.optNonNullString("email"),
            ownerTelegramId = obj.optNonNullString("ownerTelegramId"),
        )
    }

    fun profileToJson(profile: Profile): String = JSONObject().apply {
        put("ownerName", profile.ownerName.trim())
        put("preferredAddress", profile.preferredAddress.trim())
        put("city", profile.city.trim())
        put("timezone", profile.timezone.trim().ifEmpty { DEFAULT_TIMEZONE })
        put("email", profile.email.trim())
        val tgId = profile.ownerTelegramId.trim()
        if (tgId.isNotEmpty()) {
            put("ownerTelegramId", tgId)
        }
    }.toString()

    fun parsePreferences(jsonText: String): Preferences {
        val root = JSONObject(jsonText)
        val obj = root.optJSONObject("preferences") ?: root
        return Preferences(
            assistantName = obj.optNonNullString("assistantName").ifEmpty { DEFAULT_ASSISTANT_NAME },
            language = obj.optNonNullString("language").ifEmpty { "auto" },
            addressForm = obj.optNonNullString("addressForm").ifEmpty { "du" },
            verbosity = obj.optNonNullString("verbosity").ifEmpty { "concise" },
            quietHoursStart = obj.optNonNullString("quietHoursStart"),
            quietHoursEnd = obj.optNonNullString("quietHoursEnd"),
            briefingTime = obj.optNonNullString("briefingTime"),
            autonomy = obj.optNonNullString("autonomy").ifEmpty { "ask" },
        )
    }

    fun preferencesToJson(preferences: Preferences): String = JSONObject().apply {
        put("assistantName", preferences.assistantName.trim().ifEmpty { DEFAULT_ASSISTANT_NAME })
        put("language", preferences.language.trim().ifEmpty { "auto" })
        put("addressForm", preferences.addressForm.trim().ifEmpty { "du" })
        put("verbosity", preferences.verbosity.trim().ifEmpty { "concise" })
        put("quietHoursStart", preferences.quietHoursStart.trim())
        put("quietHoursEnd", preferences.quietHoursEnd.trim())
        put("briefingTime", preferences.briefingTime.trim())
        put("autonomy", preferences.autonomy.trim().ifEmpty { "ask" })
    }.toString()

    fun parseClaimResult(jsonText: String): ClaimResult {
        if (jsonText.isBlank()) return ClaimResult(ok = false, error = "empty_response")
        return try {
            val obj = JSONObject(jsonText)
            val ok = obj.optBoolean("ok", false)
            val code = obj.optNonNullString("code").ifEmpty { null }
            val expiresAt = obj.optNonNullString("expiresAt").ifEmpty { null }
            val deepLink = obj.optNonNullString("deepLink").ifEmpty { null }
            val error = obj.optNonNullString("error").ifEmpty { if (ok) null else "request_failed" }
            ClaimResult(
                ok = ok,
                code = code,
                expiresAt = expiresAt,
                deepLink = deepLink,
                error = error,
            )
        } catch (_: Exception) {
            ClaimResult(ok = false, error = "invalid_json")
        }
    }

    fun fetchProfile(token: String, baseUrl: String = DEFAULT_BASE_URL): ApiResult<Profile> =
        request("GET", "/profile", token, baseUrl, bodyJson = null, parser = ::parseProfile)

    fun saveProfile(
        token: String,
        profile: Profile,
        baseUrl: String = DEFAULT_BASE_URL,
    ): ApiResult<Profile> =
        request("PUT", "/profile", token, baseUrl, bodyJson = profileToJson(profile), parser = ::parseProfile)

    fun fetchPreferences(token: String, baseUrl: String = DEFAULT_BASE_URL): ApiResult<Preferences> =
        request("GET", "/preferences", token, baseUrl, bodyJson = null, parser = ::parsePreferences)

    fun savePreferences(
        token: String,
        preferences: Preferences,
        baseUrl: String = DEFAULT_BASE_URL,
    ): ApiResult<Preferences> =
        request(
            "PUT",
            "/preferences",
            token,
            baseUrl,
            bodyJson = preferencesToJson(preferences),
            parser = ::parsePreferences,
        )

    fun requestTelegramClaim(token: String, baseUrl: String = DEFAULT_BASE_URL): ClaimResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = openAuthenticatedConnection("POST", buildUrl(baseUrl, "/telegram/claim"), token).apply {
                doOutput = true
            }
            conn.outputStream.close()
            val code = conn.responseCode
            val body = readResponseBody(conn, code)
            if (code in 200..299) {
                parseClaimResult(body)
            } else {
                ClaimResult(ok = false, error = extractErrorMessage(body, code))
            }
        } catch (_: IOException) {
            ClaimResult(ok = false, error = "network_error")
        } catch (e: Exception) {
            ClaimResult(ok = false, error = e.message ?: "network_error")
        } finally {
            conn?.disconnect()
        }
    }

    private fun <T> request(
        method: String,
        path: String,
        token: String,
        baseUrl: String,
        bodyJson: String?,
        parser: (String) -> T,
    ): ApiResult<T> {
        var conn: HttpURLConnection? = null
        var statusCode = 0
        return try {
            conn = openAuthenticatedConnection(method, buildUrl(baseUrl, path), token)
            if (bodyJson != null) {
                val payload = bodyJson.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(payload) }
            }
            statusCode = conn.responseCode
            val body = readResponseBody(conn, statusCode)
            if (statusCode in 200..299) {
                if (body.isBlank()) {
                    ApiResult(ok = false, value = null, statusCode = statusCode, error = "empty_response")
                } else {
                    val root = JSONObject(body)
                    if (root.has("ok") && !root.optBoolean("ok", true)) {
                        val err = root.optNonNullString("error").ifEmpty { "request_failed" }
                        ApiResult(ok = false, value = null, statusCode = statusCode, error = err)
                    } else {
                        ApiResult(ok = true, value = parser(body), statusCode = statusCode, error = null)
                    }
                }
            } else {
                ApiResult(ok = false, value = null, statusCode = statusCode, error = extractErrorMessage(body, statusCode))
            }
        } catch (_: JSONException) {
            ApiResult(ok = false, value = null, statusCode = statusCode, error = "invalid_json")
        } catch (_: IOException) {
            ApiResult(ok = false, value = null, statusCode = statusCode, error = "network_error")
        } catch (e: Exception) {
            ApiResult(ok = false, value = null, statusCode = statusCode, error = e.message ?: "network_error")
        } finally {
            conn?.disconnect()
        }
    }

    private fun openAuthenticatedConnection(method: String, url: String, token: String): HttpURLConnection {
        val cleanToken = token.trim().replace("\r", "").replace("\n", "").replace("\u0000", "")
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $cleanToken")
            setRequestProperty("Accept", "application/json")
        }
    }

    private fun readResponseBody(conn: HttpURLConnection, statusCode: Int): String {
        val stream = if (statusCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    private fun extractErrorMessage(body: String, statusCode: Int): String {
        if (body.isNotBlank()) {
            try {
                val err = JSONObject(body).optNonNullString("error")
                if (err.isNotEmpty()) return err
            } catch (_: Exception) {
                // Fall back to HTTP status string below.
            }
        }
        return "HTTP $statusCode"
    }

    private fun buildUrl(baseUrl: String, path: String): String =
        baseUrl.trim().trimEnd('/') + path

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "").trim()
}
