package com.rodrigohaynan.meucftv

import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Detecta movimento comparando o brilho da imagem com o "fundo" da cena.
 *
 * Usado na câmera do próprio celular: o codificador do aparelho segura o tamanho dos
 * quadros (taxa constante), então o método por tamanho de quadro ([MotionDetector])
 * quase nunca acusava movimento nela.
 *
 * sensibilidade: 0 = desligada, 1 = baixa, 2 = média, 3 = alta.
 */
internal class LumaMotionDetector(private val sensitivity: Int) {
    private var background: FloatArray? = null
    private var frames = 0
    private var streak = 0
    private var ignore = 0

    /** A luz mudou de propósito (lanterna): espera a câmera se ajustar e reaprende a cena. */
    fun restart() {
        background = null
        ignore = SETTLE_FRAMES
    }

    /** [cells] = brilho médio (0..255) de cada bloco da imagem. */
    fun onFrame(cells: IntArray): Boolean {
        if (sensitivity <= 0 || cells.isEmpty()) return false
        if (ignore > 0) {
            ignore--
            return false
        }
        val bg = background
        if (bg == null || bg.size != cells.size) {
            reset(cells)
            return false
        }
        frames++

        // Mudança geral de luz (nuvem, exposição automática): desconta a mediana.
        val diffs = FloatArray(cells.size) { cells[it] - bg[it] }
        val global = diffs.copyOf().also { it.sort() }[cells.size / 2]

        val threshold = when (sensitivity) {
            1 -> 22f
            2 -> 14f
            else -> 9f
        }
        val minCells = when (sensitivity) {
            1 -> cells.size * 15 / 1000
            2 -> cells.size * 8 / 1000
            else -> cells.size * 4 / 1000
        }.coerceAtLeast(2)

        var changed = 0
        for (i in cells.indices) {
            val moved = abs(diffs[i] - global) > threshold
            if (moved) changed++
            // Aprende devagar onde há movimento, para não "acostumar" logo com ele.
            bg[i] += diffs[i] * if (moved) 0.01f else 0.05f
        }

        // Quase tudo mudou: luz acesa/apagada ou celular mexido. Recomeça o fundo.
        if (changed > cells.size * 6 / 10) {
            reset(cells)
            return false
        }

        streak = if (changed >= minCells) streak + 1 else 0
        return frames > WARMUP_FRAMES && streak >= 2
    }

    private fun reset(cells: IntArray) {
        background = FloatArray(cells.size) { cells[it].toFloat() }
        frames = 0
        streak = 0
    }

    companion object {
        const val WARMUP_FRAMES = 10
        const val SETTLE_FRAMES = 8
        const val COLUMNS = 32
        const val ROWS = 24

        /** Reduz o plano Y (brilho) a [COLUMNS] x [ROWS] médias. */
        fun sample(
            luma: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
            out: IntArray
        ) {
            val limit = luma.limit()
            for (row in 0 until ROWS) {
                val y0 = row * height / ROWS
                val y1 = (row + 1) * height / ROWS
                for (column in 0 until COLUMNS) {
                    val x0 = column * width / COLUMNS
                    val x1 = (column + 1) * width / COLUMNS
                    var sum = 0
                    var count = 0
                    var y = y0
                    while (y < y1) {
                        var x = x0
                        while (x < x1) {
                            val index = y * rowStride + x * pixelStride
                            if (index < limit) {
                                sum += luma.get(index).toInt() and 0xFF
                                count++
                            }
                            x += 2
                        }
                        y += 2
                    }
                    out[row * COLUMNS + column] = if (count > 0) sum / count else 0
                }
            }
        }
    }
}
