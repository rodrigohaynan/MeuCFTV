package com.rodrigohaynan.meucftv

import android.content.Context
import java.text.Normalizer
import org.json.JSONObject

/**
 * Configuração do DVR na nuvem (Cloudflare R2, API compatível com S3).
 *
 * O mesmo app é usado no celular Hub (que grava) e nos celulares
 * visualizadores. Só o Hub deve ficar com [dvrEnabled] = true.
 */
data class CloudConfig(
    /** "drive" (Google Drive, padrão) ou "r2" (Cloudflare R2). */
    val provider: String = PROVIDER_DRIVE,
    /** Conta Google conectada (vazio = não conectado). */
    val driveEmail: String = "",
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
    val isDrive: Boolean
        get() = provider != PROVIDER_R2

    val r2Configured: Boolean
        get() = accountId.isNotBlank() &&
            accessKeyId.isNotBlank() &&
            secretAccessKey.isNotBlank() &&
            bucket.isNotBlank()

    val isConfigured: Boolean
        get() = if (isDrive) driveEmail.isNotBlank() else r2Configured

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
        const val PROVIDER_DRIVE = "drive"
        const val PROVIDER_R2 = "r2"

        fun fromShareJson(text: String): CloudConfig? = runCatching {
            val json = JSONObject(text.trim())
            if (json.optString("app") != "MeuCFTV-nuvem") return null
            CloudConfig(
                provider = PROVIDER_R2,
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

    private val cipher = KeystoreCipher("meucftv_cloud_credentials")

    fun load(): CloudConfig = CloudConfig(
        provider = prefs.getString("provider", null)
            ?: if (prefs.getString("access_key_id", "").isNullOrBlank()) {
                CloudConfig.PROVIDER_DRIVE
            } else {
                CloudConfig.PROVIDER_R2
            },
        driveEmail = prefs.getString("drive_email", "") ?: "",
        accountId = prefs.getString("account_id", "") ?: "",
        accessKeyId = prefs.getString("access_key_id", "") ?: "",
        secretAccessKey = cipher.decrypt(prefs.getString("secret_access_key", null)),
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
            .putString("provider", config.provider)
            .putString("drive_email", config.driveEmail)
            .putString("account_id", config.accountId.trim())
            .putString("access_key_id", config.accessKeyId.trim())
            .putString("secret_access_key", cipher.encrypt(config.secretAccessKey.trim()))
            .putString("bucket", config.bucket.trim())
            .putFloat("quota_gb", config.quotaGb.toFloat())
            .putInt("segment_seconds", config.segmentSeconds.coerceIn(10, 300))
            .putBoolean("use_sub_stream", config.useSubStream)
            .putBoolean("dvr_enabled", config.dvrEnabled)
            .putBoolean("record_audio", config.recordAudio)
            .putInt("motion_sensitivity", config.motionSensitivity.coerceIn(0, 3))
            .apply()
    }
}
