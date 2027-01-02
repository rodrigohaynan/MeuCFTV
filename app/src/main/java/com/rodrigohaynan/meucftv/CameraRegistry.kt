package com.rodrigohaynan.meucftv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Uma câmera IP cadastrada no app. */
data class SavedCamera(
    val id: String,
    val config: CameraConfig,
    val recordInDvr: Boolean = true
)

/**
 * Lista de câmeras IP (senhas criptografadas no Keystore).
 *
 * A câmera selecionada também é gravada no [SecureCameraStore], que continua
 * sendo usado pelo Ao vivo, PTZ, microfone e pelo relay remoto do Hub.
 */
class CameraRegistry(private val context: Context) {

    private val prefs =
        context.getSharedPreferences("meucftv_cameras", Context.MODE_PRIVATE)

    private val cipher = KeystoreCipher("meucftv_camera_list")

    fun list(): List<SavedCamera> {
        val stored = read()
        if (stored.isNotEmpty() || prefs.getBoolean(KEY_MIGRATED, false)) {
            return stored
        }

        // Primeira vez na v0.7: traz a câmera única das versões anteriores.
        prefs.edit().putBoolean(KEY_MIGRATED, true).apply()
        val legacy = SecureCameraStore(context).load()
        if (!legacy.isConfigured) return emptyList()

        val camera = SavedCamera(id = newId(), config = legacy)
        write(listOf(camera))
        prefs.edit().putString(KEY_SELECTED, camera.id).apply()
        return listOf(camera)
    }

    fun selected(): SavedCamera? {
        val cameras = list()
        val id = prefs.getString(KEY_SELECTED, null)
        return cameras.firstOrNull { it.id == id } ?: cameras.firstOrNull()
    }

    fun select(id: String) {
        val camera = list().firstOrNull { it.id == id } ?: return
        prefs.edit().putString(KEY_SELECTED, id).apply()
        SecureCameraStore(context).save(camera.config)
    }

    /** Inclui ou atualiza. Garante nomes únicos (o nome vira a pasta na nuvem). */
    fun upsert(camera: SavedCamera): SavedCamera = synchronized(LOCK) {
        val cameras = list().toMutableList()
        val others = cameras.filter { it.id != camera.id }

        var name = camera.config.name.trim().ifBlank { "Câmera" }
        var counter = 2
        val base = name
        while (others.any { cameraSlug(it.config.name) == cameraSlug(name) }) {
            name = "$base $counter"
            counter++
        }

        val fixed = camera.copy(config = camera.config.copy(name = name))
        val index = cameras.indexOfFirst { it.id == fixed.id }
        if (index >= 0) cameras[index] = fixed else cameras += fixed
        write(cameras)

        val selectedId = prefs.getString(KEY_SELECTED, null)
        if (selectedId == null || selectedId == fixed.id || cameras.size == 1) {
            select(fixed.id)
        }
        // Conta logada: a câmera vai para a conta (e aparece nos outros celulares).
        AccountSync.pushLater(context, fixed)
        fixed
    }

    fun remove(id: String): Unit = synchronized(LOCK) {
        val cameras = list().filter { it.id != id }
        write(cameras)
        AccountSync.deleteLater(context, id)

        if (prefs.getString(KEY_SELECTED, null) == id) {
            val next = cameras.firstOrNull()
            if (next != null) {
                select(next.id)
            } else {
                prefs.edit().remove(KEY_SELECTED).apply()
                SecureCameraStore(context).save(CameraConfig(host = "", password = ""))
            }
        }
    }

    fun newId(): String = "cam-${System.currentTimeMillis()}"

    private fun read(): List<SavedCamera> {
        val text = prefs.getString(KEY_LIST, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(text)
            (0 until array.length()).map { index ->
                val json = array.getJSONObject(index)
                fromJson(json, cipher.decrypt(json.optString("password")))
            }
        }.getOrDefault(emptyList())
    }

    /** Muda só alguns campos de uma câmera que ainda existe (usado pelo Hub em segundo plano). */
    fun update(id: String, change: (CameraConfig) -> CameraConfig): SavedCamera? = synchronized(LOCK) {
        val camera = list().firstOrNull { it.id == id } ?: return null
        return upsert(camera.copy(config = change(camera.config)))
    }

    /** Senhas guardadas que o Android não conseguiu abrir agora (id -> texto cifrado). */
    private fun unreadablePasswords(): Map<String, String> = runCatching {
        val array = JSONArray(prefs.getString(KEY_LIST, null) ?: return emptyMap())
        (0 until array.length()).map { array.getJSONObject(it) }
            .associate { it.getString("id") to it.optString("password") }
            .filter { it.value.isNotBlank() && cipher.decrypt(it.value).isEmpty() }
    }.getOrDefault(emptyMap())

    private fun write(cameras: List<SavedCamera>) {
        // Se uma senha não pôde ser lida agora, mantém a guardada em vez de gravar vazio por cima.
        val unreadable = if (cameras.any { it.config.password.isEmpty() }) unreadablePasswords() else emptyMap()
        val array = JSONArray()
        cameras.forEach { camera ->
            val password = camera.config.password
            val stored = if (password.isEmpty()) unreadable[camera.id].orEmpty() else cipher.encrypt(password)
            array.put(toJson(camera).put("password", stored))
        }
        prefs.edit().putString(KEY_LIST, array.toString()).apply()
    }

    /** Troca a lista toda (sincronização com a conta), sem disparar envio de volta. */
    fun replaceAll(cameras: List<SavedCamera>) {
        write(cameras)
    }

    companion object {
        /** Câmera em JSON, SEM a senha (cada destino criptografa do seu jeito). */
        fun toJson(camera: SavedCamera): JSONObject {
            val c = camera.config
            return JSONObject()
                .put("id", camera.id)
                .put("recordInDvr", camera.recordInDvr)
                .put("name", c.name)
                .put("host", c.host.trim())
                .put("rtspPort", c.rtspPort)
                .put("onvifPort", c.onvifPort)
                .put("rtspPath", if (c.rtspPath.startsWith("/")) c.rtspPath else "/${c.rtspPath}")
                .put("rtspUser", c.rtspUser)
                .put("onvifUser", c.onvifUser)
                .put("talkbackCodec", c.talkbackCodec.name)
                .put("brand", c.brand)
                .put("subPath", c.subPath)
                .put("publicHost", c.publicHost)
                .put("publicRtspPort", c.publicRtspPort)
                .put("publicOnvifPort", c.publicOnvifPort)
                .put("publicIp", c.publicIp)
                .put("publicIpAt", c.publicIpAt)
                .put("deviceId", c.deviceId)
        }

        fun fromJson(json: JSONObject, password: String): SavedCamera =
            SavedCamera(
                id = json.getString("id"),
                recordInDvr = json.optBoolean("recordInDvr", true),
                config = CameraConfig(
                    name = json.optString("name", "Câmera"),
                    host = json.optString("host"),
                    rtspPort = json.optInt("rtspPort", 554),
                    onvifPort = json.optInt("onvifPort", 5000),
                    rtspPath = json.optString("rtspPath", "/onvif1"),
                    rtspUser = json.optString("rtspUser", "admin"),
                    onvifUser = json.optString("onvifUser", "administrator"),
                    password = password,
                    talkbackCodec = runCatching {
                        TalkbackCodec.valueOf(json.optString("talkbackCodec"))
                    }.getOrDefault(TalkbackCodec.PCM16),
                    brand = json.optString("brand").ifBlank {
                        // Câmeras salvas antes da v0.17: palpite pela porta ONVIF.
                        when (json.optInt("onvifPort", 5000)) {
                            8899 -> "icsee"
                            2020 -> "tapo"
                            else -> "yoosee"
                        }
                    },
                    subPath = json.optString("subPath", ""),
                    publicHost = json.optString("publicHost", ""),
                    publicRtspPort = json.optInt("publicRtspPort", 0),
                    publicOnvifPort = json.optInt("publicOnvifPort", 0),
                    publicIp = json.optString("publicIp", ""),
                    publicIpAt = json.optLong("publicIpAt", 0L),
                    deviceId = json.optString("deviceId", "")
                )
            )

        private val LOCK = Any()

        private const val KEY_LIST = "cameras"
        private const val KEY_SELECTED = "selected_id"
        private const val KEY_MIGRATED = "migrated_v07"
    }
}

/** Configuração do celular como câmera (só vale no celular Hub). */
data class PhoneCameraSettings(
    val enabled: Boolean = false,
    val name: String = "Celular",
    val useFrontLens: Boolean = false,
    val rotation: Int = 0,
    val highQuality: Boolean = true,
    val recordAudio: Boolean = true,
    /** Senha para ver esta câmera ao vivo em outros celulares (usuário admin). */
    val livePassword: String = "",
    /** Acender a lanterna quando houver movimento no escuro. */
    val lightOnMotion: Boolean = false,
    /** No escuro, usa exposição mais longa: imagem mais clara, com menos quadros por segundo. */
    val nightBoost: Boolean = true
)

class PhoneCameraStore(context: Context) {
    private val prefs =
        context.getSharedPreferences("meucftv_phone_camera", Context.MODE_PRIVATE)

    fun load(): PhoneCameraSettings {
        var livePassword = prefs.getString("live_password", null)
        if (livePassword.isNullOrBlank()) {
            livePassword = (10_000_000 + java.security.SecureRandom().nextInt(90_000_000)).toString()
            prefs.edit().putString("live_password", livePassword).apply()
        }
        return loadWith(livePassword)
    }

    private fun loadWith(livePassword: String): PhoneCameraSettings = PhoneCameraSettings(
        enabled = prefs.getBoolean("enabled", false),
        name = prefs.getString("name", "Celular") ?: "Celular",
        useFrontLens = prefs.getBoolean("front", false),
        rotation = prefs.getInt("rotation", 0),
        highQuality = prefs.getBoolean("high_quality", true),
        recordAudio = prefs.getBoolean("audio", true),
        livePassword = livePassword,
        lightOnMotion = prefs.getBoolean("light_motion", false),
        nightBoost = prefs.getBoolean("night_boost", true)
    )

    fun setLightOnMotion(on: Boolean) {
        prefs.edit().putBoolean("light_motion", on).apply()
    }

    fun save(settings: PhoneCameraSettings) {
        prefs.edit()
            .putBoolean("enabled", settings.enabled)
            .putString("name", settings.name.trim().ifBlank { "Celular" })
            .putBoolean("front", settings.useFrontLens)
            .putInt("rotation", ((settings.rotation % 360) + 360) % 360)
            .putBoolean("high_quality", settings.highQuality)
            .putBoolean("audio", settings.recordAudio)
            .putBoolean("light_motion", settings.lightOnMotion)
            .putBoolean("night_boost", settings.nightBoost)
            .apply()
    }
}
