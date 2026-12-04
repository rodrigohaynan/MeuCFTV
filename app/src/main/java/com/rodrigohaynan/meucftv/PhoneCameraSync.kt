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

    /** Retorna true se a lista de câmeras mudou. Rodar fora da thread principal. */
    fun sync(context: Context, registry: CameraRegistry): Boolean {
        var changed = false
        val phone = PhoneCameraStore(context).load()
        val cloud = CloudStore(context).load()
        val thisPhoneIsCamera = phone.enabled && HubPreferences(context).isEnabled()
        val cameras = registry.list()

        val local = cameras.firstOrNull { it.id == LOCAL_ID }
        if (thisPhoneIsCamera) {
            val stale = local == null ||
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

            if (info != null && info.addresses.isNotEmpty() && info.password.isNotBlank()) {
                val host = pickReachable(info)
                val remote = cameras.firstOrNull { it.id == REMOTE_ID }
                val stale = remote == null ||
                    remote.config.host != host ||
                    remote.config.password != info.password ||
                    cameraSlug(remote.config.name) != cameraSlug(info.name)
                if (stale) {
                    registry.upsert(liveCamera(REMOTE_ID, info.name, host, info.password))
                    changed = true
                }
            }
        }

        return changed
    }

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
