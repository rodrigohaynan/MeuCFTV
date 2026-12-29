package com.rodrigohaynan.meucftv

import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Envio que não trava: o Android não tem limite de tempo para ESCREVER numa conexão.
 * Se a internet cair no meio do envio, sem isto a fila podia ficar parada por muitos minutos.
 */
internal object StallGuard {
    private const val STALL_MS = 45_000L

    private val timer = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "MeuCFTV-VigiaEnvio").apply { isDaemon = true }
    }

    fun copy(connection: HttpURLConnection, input: InputStream, output: OutputStream) {
        val last = AtomicLong(System.nanoTime())
        val watch = timer.scheduleWithFixedDelay({
            if (System.nanoTime() - last.get() > STALL_MS * 1_000_000L) {
                runCatching { connection.disconnect() }
            }
        }, 10, 10, TimeUnit.SECONDS)
        try {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                last.set(System.nanoTime())
            }
            output.flush()
        } finally {
            watch.cancel(false)
        }
    }
}
