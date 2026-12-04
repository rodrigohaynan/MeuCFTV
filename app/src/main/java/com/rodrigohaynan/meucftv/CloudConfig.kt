package com.rodrigohaynan.meucftv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * Configuração do DVR na nuvem (Cloudflare R2, API compatível com S3).
 *
 * O mesmo app é usado no celular Hub (que grava) e nos celulares
 * visualizadores. Só o Hub deve ficar com [dvrEnabled] = true.
 */
data class CloudConfig(
    val accountId: String = "",
    val accessKeyId: String = "",
    val secretAccessKey: String = "",
    val bucket: String = "",
    val quotaGb: Double = 9.0,
    val segmentSeconds: Int = 30,
    val useSubStream: Boolean = false,
    val dvrEnabled: Boolean = false,
    val recordAudio: Boolean = true,
    /** 0 = desligada, 1 = baixa, 2 = média, 3 = alta */
    val motionSensitivity: Int = 2
) {
    val isConfigured: Boolean
        get() = accountId.isNotBlank() &&
            accessKeyId.isNotBlank() &&
            secretAccessKey.isNotBlank() &&
            bucket.isNotBlank()

    val quotaBytes: Long
        get() = (quotaGb.coerceIn(0.5, 1000.0) * 1024.0 * 1024.0 * 1024.0).toLong()

    /** Texto para copiar e colar nos celulares visualizadores. */
    fun toShareJson(): String =
        JSONObject()
            .put("app", "MeuCFTV-nuvem")
            .put("accountId", accountId)
            .put("accessKeyId", accessKeyId)
            .put("secretAccessKey", secretAccessKey)
            .put("bucket", bucket)
            .put("quotaGb", quotaGb)
            .put("segmentSeconds", segmentSeconds)
            .put("useSubStream", useSubStream)
            .toString()

    companion object {
        fun fromShareJson(text: String): CloudConfig? = runCatching {
            val json = JSONObject(text.trim())
            if (json.optString("app") != "MeuCFTV-nuvem") return null
            CloudConfig(
                accountId = json.optString("accountId"),
                accessKeyId = json.optString("accessKeyId"),
                secretAccessKey = json.optString("secretAccessKey"),
                bucket = json.optString("bucket"),
                quotaGb = json.optDouble("quotaGb", 9.0),
                segmentSeconds = json.optInt("segmentSeconds", 30),
                useSubStream = json.optBoolean("useSubStream", false),
                dvrEnabled = false
            )
        }.getOrNull()
    }
}

/** Converte o nome da câmera em um prefixo seguro para a nuvem. */
fun cameraSlug(name: String): String {
    val plain = Normalizer.normalize(name.trim(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
    val slug = plain
        .replace(Regex("[^A-Za-z0-9-]+"), "-")
        .trim('-')
    return slug.ifBlank { "camera" }.take(40)
}

class CloudStore(context: Context) {

    private val prefs =
        context.getSharedPreferences("meucftv_cloud", Context.MODE_PRIVATE)

    fun load(): CloudConfig = CloudConfig(
        accountId = prefs.getString("account_id", "") ?: "",
        accessKeyId = prefs.getString("access_key_id", "") ?: "",
        secretAccessKey = decrypt(prefs.getString("secret_access_key", null)),
        bucket = prefs.getString("bucket", "") ?: "",
        quotaGb = prefs.getFloat("quota_gb", 9f).toDouble(),
        segmentSeconds = prefs.getInt("segment_seconds", 30),
        useSubStream = prefs.getBoolean("use_sub_stream", false),
        dvrEnabled = prefs.getBoolean("dvr_enabled", false),
        recordAudio = prefs.getBoolean("record_audio", true),
        motionSensitivity = prefs.getInt("motion_sensitivity", 2)
    )

    fun save(config: CloudConfig) {
        prefs.edit()
            .putString("account_id", config.accountId.trim())
            .putString("access_key_id", config.accessKeyId.trim())
            .putString("secret_access_key", encrypt(config.secretAccessKey.trim()))
            .putString("bucket", config.bucket.trim())
            .putFloat("quota_gb", config.quotaGb.toFloat())
            .putInt("segment_seconds", config.segmentSeconds.coerceIn(10, 300))
            .putBoolean("use_sub_stream", config.useSubStream)
            .putBoolean("dvr_enabled", config.dvrEnabled)
            .putBoolean("record_audio", config.recordAudio)
            .putInt("motion_sensitivity", config.motionSensitivity.coerceIn(0, 3))
            .apply()
    }

    private fun encrypt(value: String): String {
        if (value.isEmpty()) return ""

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())

        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val payload = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        return "$iv:$payload"
    }

    private fun decrypt(stored: String?): String {
        if (stored.isNullOrBlank() || !stored.contains(":")) return ""

        return runCatching {
            val (ivText, payloadText) = stored.split(":", limit = 2)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = Base64.decode(ivText, Base64.NO_WRAP)
            val payload = Base64.decode(payloadText, Base64.NO_WRAP)

            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(128, iv)
            )

            String(cipher.doFinal(payload), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        return KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        ).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    companion object {
        private const val KEY_ALIAS = "meucftv_cloud_credentials"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
