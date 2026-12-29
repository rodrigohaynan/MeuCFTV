package com.rodrigohaynan.meucftv

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Envia os clipes prontos de [outbox] para a nuvem (Google Drive ou Cloudflare R2),
 * do mais antigo para o mais novo, e apaga da nuvem os clipes mais antigos quando
 * o total passa do limite configurado.
 *
 * Sem internet, os clipes ficam guardados no celular (até [LOCAL_MAX_BYTES])
 * e são enviados quando a conexão voltar.
 */
class DvrUploader(
    private val store: ClipStore,
    private val quotaBytes: Long,
    private val outbox: File,
    private val hubInfo: () -> String? = { null },
    /** Falta de energia com o envio pelo 4G desligado: a fila espera. */
    private val canUpload: () -> Boolean = { true },
    /** Pelos dados móveis: envia só os clipes com movimento (não estoura o plano). */
    private val onlyMotion: () -> Boolean = { false },
    private val onStatus: (String) -> Unit
) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var worker: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        outbox.mkdirs()
        worker = Thread({ loop() }, "MeuCFTV-Upload").apply { start() }
    }

    fun stop() {
        running.set(false)
        val thread = worker
        worker = null
        runCatching { thread?.interrupt() }
    }

    private fun loop() {
        var uploadsSinceCleanup = CLEANUP_EVERY
        var backoffMs = 5_000L
        var sent = 0
        // Clipe que falha sempre não pode travar a fila: vai para o fim dela.
        val failures = HashMap<String, Int>()

        while (running.get()) {
            var current: File? = null
            try {
                trimLocal()

                if (!canUpload()) {
                    onStatus(
                        "Nuvem: esperando a internet de casa • ${readyFiles().size} clipes guardados " +
                            "no celular, sobem quando ela voltar"
                    )
                    if (!sleep(15_000)) break
                    continue
                }

                val ready = readyFiles()
                if (onlyMotion() && ready.isNotEmpty() &&
                    ready.none { it.name.removeSuffix(".mp4").endsWith(DvrKeys.MOTION_SUFFIX) }
                ) {
                    onStatus(
                        "Nuvem: pelo 4G sobem só os clipes com movimento • ${ready.size} guardados no " +
                            "celular, o resto sobe quando o Wi‑Fi voltar"
                    )
                    if (!sleep(15_000)) break
                    continue
                }
                val candidates = if (onlyMotion()) {
                    ready.filter { it.name.removeSuffix(".mp4").endsWith(DvrKeys.MOTION_SUFFIX) }
                } else {
                    ready
                }
                val next = candidates.firstOrNull { (failures[it.name] ?: 0) < MAX_FAILURES }
                    ?: candidates.minByOrNull { failures[it.name] ?: 0 }
                if (next == null) {
                    if (uploadsSinceCleanup >= CLEANUP_EVERY) {
                        cleanup()
                        uploadsSinceCleanup = 0
                    }
                    if (!sleep(3_000)) break
                    continue
                }

                val parsed = parseLocalClipName(next.name)
                if (parsed == null || next.length() == 0L) {
                    next.delete()
                    continue
                }

                current = next
                store.upload(next, parsed.first, parsed.second)
                next.delete()
                failures.remove(next.name)
                sent++
                backoffMs = 5_000L

                val queue = readyFiles().size
                onStatus(
                    "Nuvem: ${DvrKeys.timeLabel(parsed.second)} enviado às ${clock()} • " +
                        "$sent enviados • fila $queue"
                )

                uploadsSinceCleanup++
                if (uploadsSinceCleanup >= CLEANUP_EVERY) {
                    cleanup()
                    uploadsSinceCleanup = 0
                }
            } catch (_: InterruptedException) {
                break
            } catch (error: Exception) {
                if (!running.get()) break
                current?.let { failures[it.name] = (failures[it.name] ?: 0) + 1 }
                onStatus(
                    "Nuvem: falha no envio (${error.message ?: error.javaClass.simpleName}) • " +
                        "fila ${readyFiles().size} • nova tentativa em ${backoffMs / 1000}s"
                )
                if (!sleep(backoffMs)) break
                backoffMs = (backoffMs * 2).coerceAtMost(120_000L)
            }
        }
    }

    private fun cleanup() {
        hubInfo()?.let { json -> runCatching { store.putHubInfo(json) } }
        val removed = store.enforceQuota(quotaBytes)
        if (removed > 0) {
            onStatus("Nuvem: $removed clipes antigos apagados para respeitar o limite")
        }
    }

    private fun readyFiles(): List<File> =
        outbox.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mp4") }
            ?.sortedBy { it.name.substringAfterLast("__").removeSuffix(".mp4") }
            ?: emptyList()

    /**
     * Evita lotar o celular se ficar muito tempo sem internet. Apaga até voltar a ter espaço,
     * começando pelos clipes mais antigos e sem movimento.
     */
    private fun trimLocal() {
        val files = readyFiles()
        if (files.isEmpty()) return
        val total = files.sumOf { it.length() }
        val missing = (LOCAL_MIN_FREE_BYTES - outbox.usableSpace).coerceAtLeast(0L)
        val limit = minOf(LOCAL_MAX_BYTES, total - missing)
        if (total <= limit) return

        val byName = files.associateBy { it.name }
        ClipRetention.toDelete(
            files.map {
                ClipRetention.Item(it.name, parseLocalClipName(it.name)?.second.orEmpty(), it.length())
            },
            limit.coerceAtLeast(0L),
            System.currentTimeMillis()
        ).forEach { byName[it.id]?.delete() }
    }

    private fun sleep(ms: Long): Boolean =
        try {
            Thread.sleep(ms)
            running.get()
        } catch (_: InterruptedException) {
            false
        }

    private fun clock(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    companion object {
        private const val CLEANUP_EVERY = 20
        private const val MAX_FAILURES = 4
        private const val LOCAL_MAX_BYTES = 3L * 1024 * 1024 * 1024
        private const val LOCAL_MIN_FREE_BYTES = 500L * 1024 * 1024
    }
}
