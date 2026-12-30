package app.skydive.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.skydive.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The API key, encrypted with a key that never leaves the Android Keystore. */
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

    fun read(): String? = runCatching {
        val (iv, data) = prefs.getString("apiKey", null)!!.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(data))
    }.getOrNull()

    fun write(value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.doFinal(value.toByteArray())
        val stored = listOf(cipher.iv, data).joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
        prefs.edit().clear().putString("apiKey", stored).apply()
    }

    fun clear() = prefs.edit().clear().apply()
}

class Account private constructor(context: Context) {
    companion object {
        @Volatile private var shared: Account? = null
        fun get(context: Context) = shared ?: synchronized(this) {
            shared ?: Account(context.applicationContext).also { shared = it }
        }
    }

    private val vault = Vault(context)
    private var apiKey = vault.read()
    val signedIn = MutableStateFlow(apiKey != null)

    fun save(value: String) {
        val clean = value.trim()
        require(clean.startsWith("sk-") && clean.none { it.isWhitespace() }) { "That doesn’t look like an API key." }
        vault.write(clean)
        apiKey = clean
        signedIn.value = true
    }

    fun signOut() {
        vault.clear()
        apiKey = null
        signedIn.value = false
    }

    /** Sends the WebRTC offer to the Realtime API and returns its answer. */
    suspend fun answer(sdp: String, apps: Boolean): String = withContext(Dispatchers.IO) {
        val key = apiKey ?: error("Add your OpenAI API key first.")
        val boundary = "skydive-" + UUID.randomUUID()
        fun part(name: String, type: String, value: String) =
            "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\nContent-Type: $type\r\n\r\n$value\r\n"
        val body = part("sdp", "application/sdp", sdp) +
            part("session", "application/json", sessionConfig(apps)) + "--$boundary--\r\n"
        val connection = URL(CALLS_URL).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 18_000
            connection.readTimeout = 24_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $key")
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.outputStream.use { it.write(body.toByteArray()) }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            check(status == 200 || status == 201) { "OpenAI declined the session (HTTP $status). ${declineReason(text)}" }
            text
        } finally {
            connection.disconnect()
        }
    }
}
