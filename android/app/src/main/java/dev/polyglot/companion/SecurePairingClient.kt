package dev.polyglot.companion

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** HTTPS-only enrollment and HMAC-authenticated device transport. No secret is hard-coded. */
class SecurePairingClient(private val context: android.content.Context) {
    private val http = OkHttpClient.Builder().callTimeout(java.time.Duration.ofSeconds(20)).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    data class Pairing(val deviceId: String)

    fun pair(baseUrl: String, code: String, label: String): Pairing {
        val base = validateBase(baseUrl)
        val payload = JSONObject().put("pairingCode", code).put("deviceLabel", label).toString()
        val req = Request.Builder().url("$base/v1/pair").post(payload.toRequestBody(jsonType)).build()
        http.newCall(req).execute().use { response ->
            check(response.isSuccessful) { "Pareamento recusado (HTTP ${response.code})." }
            val data = JSONObject(response.body?.string() ?: error("Resposta vazia"))
            val id = data.getString("deviceId")
            val secret = data.getString("deviceSecret")
            CredentialVault(context).save(base, id, secret)
            return Pairing(id)
        }
    }

    fun signedPost(path: String, body: JSONObject = JSONObject()): JSONObject {
        val c = CredentialVault(context).load() ?: error("Dispositivo ainda não pareado")
        val raw = body.toString()
        val ts = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString().replace("-", "").lowercase()
        val digest = sha256(raw)
        val canonical = "POST\n$path\n$ts\n$nonce\n$digest"
        val signature = hmac(c.secret, canonical)
        val req = Request.Builder().url(c.base + path).post(raw.toRequestBody(jsonType))
            .header("X-Device-Id", c.deviceId).header("X-Device-Ts", ts)
            .header("X-Device-Nonce", nonce).header("X-Device-Signature", signature).build()
        http.newCall(req).execute().use { response ->
            check(response.isSuccessful) { "Falha de transporte autenticado (HTTP ${response.code})." }
            return JSONObject(response.body?.string() ?: "{}")
        }
    }

    fun revoke() { signedPost("/v1/device/revoke") ; CredentialVault(context).clear() }

    private fun validateBase(value: String): String {
        val u = okhttp3.HttpUrl.Companion.toHttpUrlOrNull(value.trim()) ?: error("URL inválida")
        require(u.isHttps && u.encodedPath == "/" && u.username.isEmpty() && u.password.isEmpty()) { "Informe somente a origem HTTPS do servidor." }
        return u.toString().trimEnd('/')
    }
    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun hmac(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256"); mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        return mac.doFinal(data.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

private class CredentialVault(private val context: android.content.Context) {
    data class Credential(val base: String, val deviceId: String, val secret: String)
    private val alias = "polyglot-companion-vault-v1"
    private fun key(): javax.crypto.SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? javax.crypto.SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
        return gen.generateKey()
    }
    fun save(base: String, id: String, secret: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val clear = "$base\n$id\n$secret".toByteArray(); val encrypted = cipher.doFinal(clear)
        context.getSharedPreferences("secure_pairing", 0).edit()
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("data", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
    }
    fun load(): Credential? = runCatching {
        val p = context.getSharedPreferences("secure_pairing", 0)
        val iv = Base64.decode(p.getString("iv", null) ?: return null, Base64.NO_WRAP)
        val data = Base64.decode(p.getString("data", null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val parts = String(cipher.doFinal(data)).split('\n'); Credential(parts[0], parts[1], parts[2])
    }.getOrNull()
    fun clear() { context.getSharedPreferences("secure_pairing", 0).edit().clear().apply() }
}
