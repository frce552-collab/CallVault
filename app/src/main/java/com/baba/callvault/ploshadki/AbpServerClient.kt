/*
 * ABP Call — Ploshadki.kz fork of CallVault. GPL-3.0-or-later with the Section 7 terms in LICENSE.
 *
 * HTTP client for the company server's OPEN contract only:
 *  - device login: POST /api/v1/worker-auth/enroll, POST /oauth/token (DPoP, RFC 9449);
 *  - recordings:   POST /air/capture/v1/uploads, HEAD|PATCH /air/capture/v1/uploads/:id (resumable);
 *  - transcripts:  POST /air/capture/v1/transcripts (on-device whisper text of an uploaded recording).
 */
package com.baba.callvault.ploshadki

import android.content.Context
import android.os.Build
import com.baba.callvault.BuildConfig
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class AbpServerClient(private val context: Context) {

    class HttpResult(val code: Int, val body: String, val headers: Map<String, String>) {
        fun json(): JSONObject = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
        fun reason(): String = json().optString("reason", json().optString("error", ""))
    }

    /** The device credential is gone (revoked, or refresh refused): a new enrollment link is needed. */
    class DeviceRevokedException : IOException("устройство отключено на сервере — нужна новая ссылка подключения")

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        // The API never redirects; following one could drop to http:// or send the DPoP proof elsewhere.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private fun execute(request: Request): HttpResult {
        // Second lock after AbpStore.parseLink: nothing leaves the phone over plain HTTP, even from an old connection.
        if (!request.url.isHttps) throw IOException("сервер должен быть доступен по https://")
        return send(request)
    }

    private fun send(request: Request): HttpResult = http.newCall(request).execute().use { r: Response ->
        HttpResult(r.code, r.body?.string().orEmpty(), r.headers.associate { it.first.lowercase() to it.second })
    }

    // ── enrollment ───────────────────────────────────────────────────────────────────────────

    /** Registers this phone with the one-time code. Returns the server's device id. */
    fun enroll(p: AbpStore.Provisioning): String {
        val url = "${p.server}/api/v1/worker-auth/enroll"
        val body = AbpCrypto.canonicalJson(
            mapOf(
                "tenantId" to p.tenantId,
                "enrollmentId" to p.enrollmentId,
                "enrollmentCode" to p.enrollmentCode,
                "deviceInfo" to mapOf(
                    "appVersion" to "ABP Call ${BuildConfig.VERSION_NAME}".take(100),
                    "androidVersion" to "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})".take(100),
                    "model" to "${Build.MANUFACTURER} ${Build.MODEL}".take(200),
                ),
            )
        ).toRequestBody(JSON)
        val r = execute(
            Request.Builder().url(url).post(body)
                .header("DPoP", DpopKey.proof("POST", url, null))
                .build()
        )
        if (r.code != 201 && r.code != 200) throw IOException("сервер отказал во входе (HTTP ${r.code} ${r.reason()})")
        val j = r.json()
        saveTokens(j)
        return j.getJSONObject("device").getString("id")
    }

    private fun saveTokens(j: JSONObject) {
        val expiresIn = j.optLong("expiresIn", 900L)
        val prev = AbpStore.tokens(context)
        AbpStore.saveTokens(
            context,
            AbpStore.Tokens(
                accessToken = j.getString("accessToken"),
                accessExpiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
                refreshToken = j.optString("refreshToken", "").ifBlank { prev?.refreshToken ?: throw IOException("сервер не выдал refresh-токен") },
            )
        )
    }

    /** A valid access token, refreshed when it is about to expire. */
    fun accessToken(conn: AbpStore.Connection, forceRefresh: Boolean = false): String {
        // One refresh at a time for the whole process (every worker has its own client instance): a refresh token is single-use,
        // and parallel refreshes with the same one make the server revoke the device's whole session family.
        val before = AbpStore.tokens(context)
        synchronized(REFRESH_LOCK) {
            val t = AbpStore.tokens(context) ?: throw DeviceRevokedException()
            // Someone refreshed while we waited for the lock: use their fresh token instead of spending the old refresh token again.
            if (forceRefresh && before != null && t.accessToken != before.accessToken && t.accessExpiresAtMs - System.currentTimeMillis() > 60_000L) return t.accessToken
            return refreshLocked(conn, t, forceRefresh)
        }
    }

    private fun refreshLocked(conn: AbpStore.Connection, t: AbpStore.Tokens, forceRefresh: Boolean): String {
        if (!forceRefresh && t.accessExpiresAtMs - System.currentTimeMillis() > 60_000L) return t.accessToken
        // CRM direct mode: the CRM proxy intercepts /oauth/*, so its device token endpoint lives under /api/.
        val url = conn.server + if (conn.enrollmentRef.startsWith("crm-")) "/api/v1/worker-auth/token" else "/oauth/token"
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", "android-worker")
            .add("refresh_token", t.refreshToken)
            .build()
        val r = execute(Request.Builder().url(url).post(form).header("DPoP", DpopKey.proof("POST", url, null)).build())
        if (r.code == 400 && r.reason() == "invalid_grant") throw DeviceRevokedException()
        if (r.code != 200) throw IOException("не удалось обновить вход (HTTP ${r.code})")
        saveTokens(r.json())
        return AbpStore.tokens(context)!!.accessToken
    }

    // ── recordings ───────────────────────────────────────────────────────────────────────────

    private fun authed(conn: AbpStore.Connection, method: String, path: String, body: RequestBody?, extra: Map<String, String>, retried: Boolean = false): HttpResult {
        val url = "${conn.server}$path"
        val token = accessToken(conn, forceRefresh = retried)
        val builder = Request.Builder().url(url)
            .header("Authorization", "DPoP $token")
            .header("DPoP", DpopKey.proof(method, url, token))
        extra.forEach { (k, v) -> builder.header(k, v) }
        builder.method(method, body)
        val r = execute(builder.build())
        // 401 with an expired/rotated token: refresh once and repeat (a fresh DPoP proof each time).
        if (r.code == 401 && !retried && r.reason() != "SIGNATURE_INVALID" && r.reason() != "SIGNATURE_STALE") {
            return authed(conn, method, path, body, extra, retried = true)
        }
        return r
    }

    fun createUpload(conn: AbpStore.Connection, upload: Map<String, Any?>, signature: String): HttpResult =
        authed(conn, "POST", "/air/capture/v1/uploads",
            AbpCrypto.canonicalJson(mapOf("upload" to upload, "signature" to signature)).toRequestBody(JSON), emptyMap())

    fun uploadOffset(conn: AbpStore.Connection, uploadId: String): HttpResult =
        authed(conn, "HEAD", "/air/capture/v1/uploads/$uploadId", null, emptyMap())

    fun appendChunk(conn: AbpStore.Connection, uploadId: String, offset: Long, chunk: ByteArray): HttpResult =
        authed(conn, "PATCH", "/air/capture/v1/uploads/$uploadId", chunk.toRequestBody(OFFSET_OCTETS),
            mapOf("Upload-Offset" to offset.toString()))

    /** [body] is [TranscriptReport.body]: the signed envelope. Same DPoP device auth as the uploads. */
    fun postTranscript(conn: AbpStore.Connection, body: String): HttpResult =
        authed(conn, "POST", "/air/capture/v1/transcripts", body.toRequestBody(JSON), emptyMap())

    /**
     * CRM direct mode (link made by the CRM, enrollmentRef "crm-…"): one request carries the call to the restaurant funnel.
     * Metadata in headers, the recording bytes (may be empty for an unanswered call) as the body. Same DPoP device auth.
     */
    fun postCrmCall(conn: AbpStore.Connection, headers: Map<String, String>, audio: ByteArray): HttpResult =
        authed(conn, "POST", "/api/v1/telephony/device/abp-call", audio.toRequestBody(OCTETS), headers)

    companion object {
        private val REFRESH_LOCK = Any()
        private val OCTETS = "application/octet-stream".toMediaType()
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val OFFSET_OCTETS = "application/offset+octet-stream".toMediaType()
    }
}
