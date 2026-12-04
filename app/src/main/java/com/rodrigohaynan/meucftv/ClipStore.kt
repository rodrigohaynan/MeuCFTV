package com.rodrigohaynan.meucftv

import android.content.Context
import java.io.File

/** Um clipe na nuvem (R2: id = chave; Drive: id = id do arquivo). */
data class ClipRef(
    val id: String,
    val camera: String,
    val stamp: String,
    val size: Long
)

/** De onde o player baixa o clipe (o Drive exige cabeçalho de autorização). */
class PlaybackSource(
    val url: String,
    val headers: Map<String, String>
)

/** Armazenamento dos clipes do DVR (Google Drive ou Cloudflare R2). */
interface ClipStore {
    fun upload(file: File, camera: String, stamp: String)
    fun listCameras(): List<String>
    fun listClips(camera: String, day: String): List<ClipRef>
    /** Apaga os clipes mais antigos para ficar abaixo do limite. Retorna quantos apagou. */
    fun enforceQuota(limitBytes: Long): Int
    fun playback(clip: ClipRef): PlaybackSource
    /** Teste de conexão: mensagem curta para a tela. */
    fun describe(): String
    /** Como achar o celular Hub ao vivo (JSON pequeno, privado na nuvem do usuário). */
    fun putHubInfo(json: String)
    fun getHubInfo(): String?

    /** Arquivinhos de texto na raiz (ex.: convites do acesso remoto). */
    fun putText(name: String, text: String)
    fun getText(name: String): String?
}

object ClipStores {
    fun create(context: Context, cloud: CloudConfig): ClipStore =
        if (cloud.isDrive) DriveClipStore(context.applicationContext) else R2ClipStore(cloud)
}

/** Nome local "Camera__20261124-051800.mp4" -> (camera, stamp). */
fun parseLocalClipName(name: String): Pair<String, String>? {
    val base = name.removeSuffix(".mp4")
    val index = base.lastIndexOf("__")
    if (index <= 0) return null
    val camera = base.substring(0, index)
    val stamp = base.substring(index + 2)
    if (stamp.length < 15 || stamp[8] != '-') return null
    return camera to stamp
}

class R2ClipStore(cloud: CloudConfig) : ClipStore {

    private val client = R2Client(cloud)

    override fun upload(file: File, camera: String, stamp: String) {
        client.putFile("${DvrKeys.ROOT}$camera/${DvrKeys.dayFromStamp(stamp)}/$stamp.mp4", file)
    }

    override fun listCameras(): List<String> =
        client.list(DvrKeys.ROOT, "/")
            .prefixes
            .map { it.removePrefix(DvrKeys.ROOT).trim('/') }
            .filter { it.isNotBlank() }
            .sorted()

    override fun listClips(camera: String, day: String): List<ClipRef> =
        client.list(DvrKeys.dayPrefix(camera, day))
            .objects
            .filter { it.key.endsWith(".mp4") }
            .map { ClipRef(it.key, camera, DvrKeys.stamp(it.key), it.size) }
            .sortedBy { it.stamp }

    override fun enforceQuota(limitBytes: Long): Int {
        val clips = client.list(DvrKeys.ROOT).objects.filter { it.key.endsWith(".mp4") }
        var total = clips.sumOf { it.size }
        if (total <= limitBytes) return 0

        val target = (limitBytes * 0.95).toLong()
        var removed = 0
        for (obj in clips.sortedBy { DvrKeys.stamp(it.key) }) {
            if (total <= target) break
            client.delete(obj.key)
            total -= obj.size
            removed++
        }
        return removed
    }

    override fun playback(clip: ClipRef): PlaybackSource =
        PlaybackSource(client.presignGet(clip.id), emptyMap())

    override fun describe(): String {
        val cameras = client.list(DvrKeys.ROOT, "/").prefixes.size
        return "Conexão OK • $cameras câmera(s) com gravações"
    }

    override fun putHubInfo(json: String) {
        client.putBytes(HUB_KEY, json.toByteArray(Charsets.UTF_8), "application/json")
    }

    override fun getHubInfo(): String? = client.getText(HUB_KEY)

    override fun putText(name: String, text: String) {
        client.putBytes(DvrKeys.ROOT + name, text.toByteArray(Charsets.UTF_8), "application/json")
    }

    override fun getText(name: String): String? = client.getText(DvrKeys.ROOT + name)

    companion object {
        private const val HUB_KEY = "${DvrKeys.ROOT}_hub.json"
    }
}
