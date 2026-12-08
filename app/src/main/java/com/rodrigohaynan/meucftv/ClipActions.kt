package com.rodrigohaynan.meucftv

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Baixar clipes da nuvem para a galeria e compartilhar (WhatsApp etc.). */
object ClipActions {

    fun displayName(stampOrKey: String, camera: String): String {
        val stamp = DvrKeys.stamp(stampOrKey).removeSuffix(DvrKeys.MOTION_SUFFIX).replace(DvrKeys.OUTAGE_TAG, "")
        return "MeuCFTV_${camera}_$stamp.mp4"
    }

    /** Salva em Filmes/MeuCFTV. Retorna a mensagem para o usuário. */
    fun saveToGallery(
        context: Context,
        source: PlaybackSource,
        name: String
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/MeuCFTV")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("A galeria recusou o arquivo")

            try {
                resolver.openOutputStream(uri)?.use { output -> download(source, output) }
                    ?: throw IOException("Não foi possível gravar na galeria")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (error: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw error
            }
            return "Clipe salvo na galeria (Filmes/MeuCFTV)"
        }

        // Android 8/9: pasta do app, sem pedir permissão de armazenamento.
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "MeuCFTV")
        dir.mkdirs()
        val file = File(dir, name)
        file.outputStream().use { output -> download(source, output) }
        return "Clipe salvo em ${file.absolutePath}"
    }

    /** Baixa para o cache e devolve o menu de compartilhar do Android. */
    fun prepareShare(context: Context, source: PlaybackSource, name: String): Intent {
        val dir = File(context.cacheDir, "clips")
        dir.mkdirs()
        dir.listFiles()?.forEach { runCatching { it.delete() } }

        val file = File(dir, name)
        file.outputStream().use { output -> download(source, output) }

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )

        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        return Intent.createChooser(send, "Compartilhar clipe")
    }

    private fun download(source: PlaybackSource, output: OutputStream) {
        if (source.url.startsWith("file:")) {
            File(android.net.Uri.parse(source.url).path ?: throw IOException("Arquivo não encontrado"))
                .inputStream().use { input -> input.copyTo(output, 64 * 1024) }
            return
        }
        val connection = URL(source.url).openConnection() as HttpURLConnection
        source.headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("Download falhou (HTTP $code)")
            connection.inputStream.use { input -> input.copyTo(output, 64 * 1024) }
        } finally {
            connection.disconnect()
        }
    }
}
