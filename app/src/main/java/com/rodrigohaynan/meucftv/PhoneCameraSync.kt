package com.rodrigohaynan.meucftv

import android.content.Context
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Mantém a câmera do celular Hub na lista de câmeras, sem o usuário cadastrar:
 * - no próprio Hub: aponta para 127.0.0.1;
 * - nos outros celulares: lê na nuvem os endereços do Hub e usa o que responder
 *   (Wi‑Fi de casa primeiro, depois Tailscale).
 */
object PhoneCameraSync {
    const val LOCAL_ID = "cam-phone-local"
    const val REMOTE_ID = "cam-phone-remote"

    /** Esta entrada da lista é a câmera deste próprio celular (mesmo com um IP antigo)? */
    fun isThisPhone(context: Context, camera: CameraConfig): Boolean {
        if (camera.rtspPath != PhoneLiveServer.PATH || !HubPreferences(context).isEnabled()) return false
        val phone = PhoneCameraStore(context).load()
        if (!phone.enabled) return false
        return camera.host == "127.0.0.1" ||
            camera.password == phone.livePassword ||
            cameraSlug(camera.name) == cameraSlug(phone.name) ||
            HubNetworkInfo.addresses().any { it.address == camera.host.trim() }
    }

    /** Retorna true se a lista de câmeras mudou. Rodar fora da thread principal. */
    fun sync(context: Context, registry: CameraRegistry): Boolean {
        var changed = false
        val phone = PhoneCameraStore(context).load()
        val cloud = CloudStore(context).load()
        val thisPhoneIsCamera = phone.enabled && HubPreferences(context).isEnabled()
        if (thisPhoneIsCamera) {
            // Entradas antigas deste mesmo celular (com um IP que ele já teve): fica só a local.
            val copies = registry.list().filter { it.id != LOCAL_ID && isThisPhone(context, it.config) }
            if (copies.isNotEmpty()) {
                val wasSelected = registry.selected()?.id in copies.map { it.id }
                copies.forEach { registry.remove(it.id) }
                registry.upsert(liveCamera(LOCAL_ID, phone.name, "127.0.0.1", phone.livePassword))
                if (wasSelected) registry.select(LOCAL_ID)
                changed = true
            }
        }
        val cameras = registry.list()

        val local = cameras.firstOrNull { it.id == LOCAL_ID }
        if (thisPhoneIsCamera) {
            val stale = local == null ||
                local.config.host != "127.0.0.1" ||
                local.config.password != phone.livePassword ||
                cameraSlug(local.config.name) != cameraSlug(phone.name)
            if (stale) {
                registry.upsert(liveCamera(LOCAL_ID, phone.name, "127.0.0.1", phone.livePassword))
                changed = true
            }
        } else if (local != null) {
            registry.remove(LOCAL_ID)
            changed = true
        }

        if (!thisPhoneIsCamera && cloud.isConfigured) {
            val info = runCatching { ClipStores.create(context, cloud).getHubInfo() }
                .getOrNull()
                ?.let { HubInfo.parse(it) }

            if (info != null && info.moved.isNotEmpty() && applyMoves(registry, info.moved)) changed = true

            if (info != null && info.addresses.isNotEmpty() && info.password.isNotBlank()) {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_HUB_SLUG, info.slug).apply()
                val host = pickReachable(info)
                val hubHosts = info.addresses.map { it.address }.toSet()

                // Todas as entradas que são este mesmo celular Hub (cadastrada à mão,
                // achada na busca ou criada aqui), mesmo com IP antigo.
                val same = cameras.filter {
                    it.id != LOCAL_ID &&
                        it.config.rtspPath == PhoneLiveServer.PATH &&
                        (
                            it.id == REMOTE_ID ||
                                it.config.password == info.password ||
                                it.config.host in hubHosts
                            )
                }

                if (same.isEmpty()) {
                    // Só cria sozinha se o usuário não tiver removido esta câmera antes.
                    if (!isDismissed(context, info.password)) {
                        registry.upsert(liveCamera(REMOTE_ID, info.name, host, info.password))
                        changed = true
                    }
                } else {
                    // Fica uma só: a cadastrada pelo usuário tem preferência.
                    val keep = same.firstOrNull { it.id != REMOTE_ID } ?: same.first()
                    same.filter { it.id != keep.id }.forEach {
                        registry.remove(it.id)
                        changed = true
                    }
                    if (keep.config.host != host || keep.config.password != info.password) {
                        registry.upsert(
                            keep.copy(config = keep.config.copy(host = host, password = info.password))
                        )
                        changed = true
                    }
                }
            }
        }

        return changed
    }

    /**
     * O Hub achou câmeras que mudaram de IP: atualiza a lista deste celular também.
     * Só troca se, na mesma rede, o IP antigo não responde e o novo aceita a senha da câmera
     * (fora de casa não precisa: o Hub já converte o endereço pelo túnel).
     */
    private fun applyMoves(registry: CameraRegistry, moved: Map<String, String>): Boolean {
        var changed = false
        registry.list().filter { it.config.rtspPath != PhoneLiveServer.PATH }.forEach { camera ->
            val c = camera.config
            val target = moved[c.host.trim()] ?: return@forEach
            if (!CameraDiscovery.isOpen(c.host.trim(), c.rtspPort, 1_200) &&
                CameraDiscovery.isOpen(target, c.rtspPort, 1_200) &&
                CameraRelocator.accepts(c.copy(host = target))
            ) {
                registry.update(camera.id) { it.copy(host = target) }
                changed = true
            }
        }
        return changed
    }

    private const val PREFS = "meucftv_phone_sync"
    private const val KEY_DISMISSED = "dismissed"
    private const val KEY_HUB_SLUG = "hub_slug"

    /** Pasta na nuvem das gravações da câmera do celular Hub (ex.: "Celular-Note-12"). */
    fun hubSlug(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_HUB_SLUG, "").orEmpty()

    /** Pasta na nuvem com as gravações desta câmera da lista. */
    fun cloudFolder(context: Context, camera: CameraConfig): String {
        if (camera.rtspPath == PhoneLiveServer.PATH) {
            if (camera.host == "127.0.0.1") {
                return cameraSlug(PhoneCameraStore(context).load().name)
            }
            hubSlug(context).takeIf { it.isNotBlank() }?.let { return it }
        }
        return cameraSlug(camera.name)
    }

    private fun key(password: String) = password.hashCode().toString()

    /** O usuário removeu a câmera de um celular: não recriar sozinha. */
    fun dismiss(context: Context, password: String) {
        if (password.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = prefs.getStringSet(KEY_DISMISSED, emptySet()).orEmpty() + key(password)
        prefs.edit().putStringSet(KEY_DISMISSED, set).apply()
    }

    /** Cadastrou de novo (busca ou manual): volta a sincronizar normalmente. */
    fun undismiss(context: Context, password: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = prefs.getStringSet(KEY_DISMISSED, emptySet()).orEmpty() - key(password)
        prefs.edit().putStringSet(KEY_DISMISSED, set).apply()
    }

    private fun isDismissed(context: Context, password: String): Boolean =
        key(password) in context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_DISMISSED, emptySet()).orEmpty()

    private fun liveCamera(id: String, name: String, host: String, password: String) =
        SavedCamera(
            id = id,
            config = CameraConfig(
                name = name,
                host = host,
                rtspPort = PhoneLiveServer.PORT,
                onvifPort = PhoneLiveServer.PORT,
                rtspPath = PhoneLiveServer.PATH,
                rtspUser = PhoneLiveServer.USER,
                onvifUser = PhoneLiveServer.USER,
                password = password
            ),
            recordInDvr = false
        )

    private fun pickReachable(info: HubInfo.Data): String {
        val ordered = info.addresses.sortedBy { if (it.isTailscale) 1 else 0 }
        for (address in ordered) {
            val open = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(address.address, PhoneLiveServer.PORT), 900)
                    true
                }
            }.getOrDefault(false)
            if (open) return address.address
        }
        return ordered.first().address
    }
}
