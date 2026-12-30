// Sign-in flows after GlideAccount.swift and BrowserLogin.swift in skydive-ios (Apache-2.0).
package app.skydive.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.skydive.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.net.*
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private data class Tokens(val access: String, val refresh: String?, val accountId: String?, val expires: Long)

/** Tokens encrypted with a key that never leaves the Android Keystore. */
private class Vault(context: Context) {
    private val prefs = context.getSharedPreferences("vault", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("skydive.session", null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder("skydive.session", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    fun read(): Tokens? = runCatching {
        val (iv, data) = prefs.getString("session", null)!!.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val json = Json.parseToJsonElement(String(cipher.doFinal(data))).jsonObject
        Tokens(json.str("access")!!, json.str("refresh"), json.str("account"), json.num("expires")!!.toLong())
    }.getOrNull()

    fun write(tokens: Tokens) {
        val json = buildJsonObject {
            put("access", tokens.access)
            tokens.refresh?.let { put("refresh", it) }
            tokens.accountId?.let { put("account", it) }
            put("expires", tokens.expires)
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.doFinal(json.toString().toByteArray())
        val value = listOf(cipher.iv, data).joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
        prefs.edit().putString("session", value).apply()
    }

    fun clear() = prefs.edit().clear().apply()
}

private class Response(val status: Int, val body: String)

private suspend fun request(url: String, headers: Map<String, String>, body: String? = null): Response =
    withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 18_000
            connection.readTimeout = 24_000
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            Response(status, stream?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally {
            connection.disconnect()
        }
    }

class Account private constructor(context: Context) {
    companion object {
        @Volatile private var shared: Account? = null
        fun get(context: Context) = shared ?: synchronized(this) {
            shared ?: Account(context.applicationContext).also { shared = it }
        }
    }

    private val vault = Vault(context)
    private val lock = Mutex()
    private var tokens = vault.read()
    val signedIn = MutableStateFlow(tokens != null)

    fun signOut() {
        vault.clear()
        tokens = null
        signedIn.value = false
    }

    private suspend fun post(path: String, values: Map<String, String>, form: Boolean = false): Response {
        val body = if (form) {
            values.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        } else {
            JsonObject(values.mapValues { JsonPrimitive(it.value) }).toString()
        }
        val type = if (form) "application/x-www-form-urlencoded" else "application/json"
        return request(ISSUER + path, mapOf("Content-Type" to type), body)
    }

    private fun parse(response: Response): JsonObject {
        check(response.status == 200) {
            "Sign-in failed (HTTP ${response.status}). Check device code access in ChatGPT settings."
        }
        return Json.parseToJsonElement(response.body).jsonObject
    }

    private fun save(json: JsonObject, accountId: String?, previousRefresh: String?) {
        val access = json.str("access_token")
        check(!access.isNullOrEmpty()) { "OpenAI did not complete sign-in." }
        val expires = json.num("expires_in")?.let { System.currentTimeMillis() + (it * 1000).toLong() } ?: Long.MAX_VALUE
        val next = Tokens(access, json.str("refresh_token") ?: previousRefresh, accountId, expires)
        vault.write(next)
        tokens = next
        signedIn.value = true
    }

    private suspend fun exchange(code: String, verifier: String, redirect: String) {
        val json = parse(
            post(
                "/oauth/token",
                mapOf(
                    "grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirect,
                    "client_id" to CLIENT_ID, "code_verifier" to verifier,
                ),
                form = true,
            ),
        )
        save(json, accountId(json.str("id_token")), null)
    }

    /** Authorization code with PKCE, returned to a short-lived loopback listener. */
    suspend fun browserLogin(open: (String) -> Unit) = coroutineScope {
        val state = UUID.randomUUID().toString()
        val verifier = base64Url(ByteArray(48).also { SecureRandom().nextBytes(it) })
        val server = withContext(Dispatchers.IO) {
            ServerSocket().apply {
                reuseAddress = true
                soTimeout = 1000
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 1455))
            }
        }
        server.use {
            val params = mapOf(
                "response_type" to "code", "client_id" to CLIENT_ID, "redirect_uri" to REDIRECT,
                "scope" to "openid profile email offline_access", "state" to state,
                "code_challenge" to pkceChallenge(verifier), "code_challenge_method" to "S256",
                "id_token_add_organizations" to "true", "codex_cli_simplified_flow" to "true", "originator" to "glide",
            )
            open("$ISSUER/oauth/authorize?" + params.entries.joinToString("&") {
                "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}"
            })
            val code = withContext(Dispatchers.IO) { awaitCode(server, state) }
            exchange(code, verifier, REDIRECT)
        }
    }

    private fun CoroutineScope.awaitCode(server: ServerSocket, state: String): String {
        val deadline = System.currentTimeMillis() + 300_000
        while (System.currentTimeMillis() < deadline) {
            ensureActive()
            val client = try { server.accept() } catch (e: SocketTimeoutException) { continue }
            client.use { socket ->
                socket.soTimeout = 3000
                val line = runCatching { socket.getInputStream().bufferedReader().readLine() }.getOrNull()
                val target = line?.split(" ")?.takeIf { it.size == 3 && it[0] == "GET" }?.get(1)
                if (target != null && target.startsWith("/auth/callback?")) {
                    val fields = target.substringAfter('?').split("&").associate {
                        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
                    }
                    if (fields["state"] == state) {
                        val reply = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nCache-Control: no-store\r\n" +
                            "Connection: close\r\n\r\nReturn to Skydive to finish."
                        socket.getOutputStream().write(reply.toByteArray())
                        return fields["code"]?.takeIf { it.isNotEmpty() } ?: error("Sign-in wasn’t approved.")
                    }
                }
            }
        }
        error("Sign-in timed out. Try again.")
    }

    /** Device code flow, for when the loopback redirect does not work. */
    suspend fun codeLogin(show: (String) -> Unit) {
        val start = parse(post("/api/accounts/deviceauth/usercode", mapOf("client_id" to CLIENT_ID)))
        val id = start.str("device_auth_id") ?: error("OpenAI did not return a device code.")
        val code = start.str("user_code") ?: error("OpenAI did not return a device code.")
        show(code)
        val interval = ((start["interval"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 5).coerceIn(2, 60)
        val end = System.currentTimeMillis() + 600_000
        while (System.currentTimeMillis() < end) {
            delay(interval * 1000)
            val response = post("/api/accounts/deviceauth/token", mapOf("device_auth_id" to id, "user_code" to code))
            if (response.status == 403 || response.status == 404) continue
            val grant = parse(response)
            exchange(grant.str("authorization_code")!!, grant.str("code_verifier")!!, "$ISSUER/deviceauth/callback")
            return
        }
        error("Sign-in expired. Request a new code.")
    }

    private suspend fun fresh(force: Boolean): Tokens = lock.withLock {
        val current = tokens ?: error("Sign in first.")
        if (!force && current.expires - System.currentTimeMillis() > 90_000) return current
        val refresh = current.refresh ?: run { signOut(); error("Your sign-in expired. Connect ChatGPT again.") }
        val response = post(
            "/oauth/token",
            mapOf("grant_type" to "refresh_token", "client_id" to CLIENT_ID, "refresh_token" to refresh),
        )
        if (response.status == 400 || response.status == 401) {
            signOut()
            error("Your sign-in expired. Connect ChatGPT again.")
        }
        save(parse(response), current.accountId, refresh)
        tokens!!
    }

    private fun headers(t: Tokens) = buildMap {
        put("Authorization", "Bearer ${t.access}")
        t.accountId?.let { put("ChatGPT-Account-Id", it) }
    }

    /** Sends the WebRTC offer and returns the service's answer. */
    suspend fun answer(sdp: String, width: Int, height: Int, apps: Boolean): String {
        val body = sessionRequest(sdp, width, height, apps)
        val extra = mapOf("Content-Type" to "application/json", "User-Agent" to USER_AGENT, "originator" to "glide")
        var response = request(SESSION_URL, headers(fresh(false)) + extra, body)
        if (response.status == 401) response = request(SESSION_URL, headers(fresh(true)) + extra, body)
        check(response.status == 200 || response.status == 201) {
            "Skydive declined the session (HTTP ${response.status}). Check access and usage limits. " +
                "The unofficial protocol may have changed."
        }
        return Json.parseToJsonElement(response.body).jsonObject.obj("transport")?.str("sdp")
            ?: error("The service sent no answer.")
    }

    suspend fun usage(): List<UsageWindow> = runCatching {
        val response = request(USAGE_URL, headers(fresh(false)) + ("Accept" to "application/json"))
        if (response.status == 200) parseUsage(response.body) else emptyList()
    }.getOrDefault(emptyList())
}
