package com.rodrigohaynan.meucftv

import android.content.Context
import org.json.JSONObject

/**
 * Câmeras que mudaram de IP (roteador reiniciado, queda de energia): IP antigo -> novo.
 * O Hub usa isto para atender celulares de fora que ainda têm o IP antigo.
 */
object CameraMoves {
    private const val PREFS = "meucftv_camera_moves"
    private const val KEY = "moves"

    @Synchronized
    fun all(context: Context): Map<String, String> = runCatching {
        val json = JSONObject(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "{}") ?: "{}"
        )
        json.keys().asSequence().associateWith { json.optString(it) }
    }.getOrDefault(emptyMap())

    @Synchronized
    fun add(context: Context, from: String, to: String) {
        val updated = merge(all(context), from, to)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, JSONObject(updated).toString()).apply()
    }

    /** A -> B e depois B -> C vira A -> C e B -> C; voltar ao IP original limpa o registro. */
    internal fun merge(moves: Map<String, String>, from: String, to: String): Map<String, String> =
        (moves.mapValues { if (it.value == from) to else it.value } + (from to to))
            .filter { it.key != it.value && it.key != to }

    /** Novo IP de [host], se ele mudou e nenhuma câmera cadastrada usa mais o antigo. */
    fun resolve(context: Context, host: String): String? {
        val target = all(context)[host] ?: return null
        val inUse = runCatching { CameraRegistry(context).list().any { it.config.host.trim() == host } }
            .getOrDefault(false)
        return if (inUse) null else target
    }
}

/** Acha de novo, na rede de casa, uma câmera que mudou de IP. Rodar fora da thread principal. */
object CameraRelocator {

    /** Guarda a identidade ONVIF das câmeras que estão respondendo, para reconhecê-las depois. */
    fun learnIdentities(context: Context) {
        val registry = CameraRegistry(context)
        val missing = registry.list().filter {
            it.config.deviceId.isBlank() && it.config.isConfigured && it.config.rtspPath != PhoneLiveServer.PATH
        }
        if (missing.isEmpty()) return
        val found = runCatching { CameraDiscovery.onvifProbe(context) }.getOrDefault(emptyList())
            .filter { it.deviceId.isNotBlank() }
            .associateBy { it.host }
        missing.forEach { camera ->
            val id = found[camera.config.host.trim()]?.deviceId ?: return@forEach
            registry.update(camera.id) { it.copy(deviceId = id) }
        }
    }

    /** Novo IP da câmera, ou null se não deu para ter certeza de qual é. */
    fun find(context: Context, camera: SavedCamera): String? {
        val config = camera.config
        val host = config.host.trim()
        if (!NetRules.isPrivate(host) || CameraDiscovery.isOpen(host, config.rtspPort, 2_000)) return null

        val others = CameraRegistry(context).list()
            .filter { it.id != camera.id && it.config.rtspPath != PhoneLiveServer.PATH }
        val taken = others.map { it.config.host.trim() }.toSet()
        val candidates = CameraDiscovery.scan(context)
            .filter { !it.isPhone && it.host != host && it.host !in taken }

        if (config.deviceId.isNotBlank()) {
            candidates.firstOrNull { it.deviceId == config.deviceId }?.let { return it.host }
        }

        // Sem a identidade: aceita só se UMA câmera nova aceitar a mesma senha e o mesmo caminho,
        // e se nenhuma outra câmera igual também estiver sumida (daria para confundir as duas).
        val twinMissing = others.any {
            it.config.rtspPath == config.rtspPath && it.config.password == config.password &&
                !CameraDiscovery.isOpen(it.config.host.trim(), it.config.rtspPort, 1_500)
        }
        if (twinMissing) return null
        return candidates
            .filter { accepts(config.copy(host = it.host)) }
            .singleOrNull()
            ?.host
    }

    fun accepts(config: CameraConfig): Boolean =
        runCatching { RtspSdpProbe.describeCode(config) in 200..299 }.getOrDefault(false)
}
