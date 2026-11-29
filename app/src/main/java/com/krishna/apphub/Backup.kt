package com.krishna.apphub

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * v27 feature 2: backup file (JSON). Holds the app list and the stored signing keystore of each repo.
 * v93: optional AES-256-GCM passphrase encryption (format 2) + Vercel project IDs and per-app mute flags.
 * Plaintext format 1 backups still import cleanly.
 */
object Backup {
    class AppEntry(val name: String, val repo: String, val pkg: String, val version: String, val stack: String,
                   val kind: String = "APP", val liveUrl: String = "", val vercelId: String = "", val muted: Boolean = false)
    class Data(val apps: List<AppEntry>, val keys: Map<String, String>)

    private const val MAGIC = "apphub-backup"

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 100_000, 256)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    fun isEncrypted(text: String): Boolean = runCatching {
        val o = JSONObject(text)
        o.optString("type") == MAGIC && o.optInt("format") == 2 && o.optString("enc") == "aes-256-gcm"
    }.getOrDefault(false)

    fun toJson(
        apps: List<Project>,
        keysOf: (String) -> String,
        vercelOf: (String) -> String = { "" },
        mutedOf: (Long) -> Boolean = { false },
        passphrase: String = ""
    ): String {
        val payload = JSONObject()
        payload.put("type", MAGIC); payload.put("format", 1); payload.put("created", System.currentTimeMillis())
        val a = JSONArray()
        apps.forEach { p ->
            val obj = JSONObject().put("name", p.name).put("repo", p.repo).put("package", p.packageName)
                .put("version", p.version).put("stack", p.stack).put("kind", p.kind.name).put("liveUrl", p.liveUrl)
            val vid = vercelOf(p.repo); if (vid.isNotBlank()) obj.put("vercelId", vid)
            if (mutedOf(p.id)) obj.put("muted", true)
            a.put(obj)
        }
        payload.put("apps", a)
        val k = JSONObject()
        apps.forEach { p -> val v = keysOf(p.repo); if (v.isNotBlank()) k.put(p.repo, v) }
        payload.put("keystores", k)
        val plain = payload.toString(2)
        if (passphrase.isBlank()) return plain

        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("type", MAGIC).put("format", 2).put("enc", "aes-256-gcm").put("created", System.currentTimeMillis())
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(ct, Base64.NO_WRAP))
            .toString(2)
    }

    /** null = not an App Hub backup or wrong passphrase. */
    fun parse(text: String, passphrase: String = ""): Data? = try {
        val root = JSONObject(text)
        if (root.optString("type") != MAGIC) null
        else {
            val o = if (root.optInt("format") == 2 && root.optString("enc") == "aes-256-gcm") {
                if (passphrase.isBlank()) return null
                val salt = Base64.decode(root.getString("salt"), Base64.NO_WRAP)
                val iv = Base64.decode(root.getString("iv"), Base64.NO_WRAP)
                val ct = Base64.decode(root.getString("data"), Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(128, iv))
                JSONObject(String(cipher.doFinal(ct), Charsets.UTF_8))
            } else root
            val a = o.optJSONArray("apps") ?: JSONArray()
            val apps = (0 until a.length()).mapNotNull { i ->
                val j = a.getJSONObject(i)
                val name = j.optString("name").trim(); val repo = j.optString("repo").trim()
                if (name.isBlank() || repo.isBlank()) null
                else AppEntry(name, repo, j.optString("package"), j.optString("version").ifBlank { "v1" },
                    j.optString("stack").ifBlank { "Kotlin • Compose" }, ProjectType.from(j.optString("kind")).name,
                    j.optString("liveUrl").trim(), j.optString("vercelId").trim(), j.optBoolean("muted", false))
            }
            val keys: Map<String, String> = o.optJSONObject("keystores")?.let { kk ->
                kk.keys().asSequence().associateWith { name -> kk.optString(name) }.filterValues { it.isNotBlank() }
            } ?: emptyMap()
            Data(apps, keys)
        }
    } catch (e: Exception) { null }
}
