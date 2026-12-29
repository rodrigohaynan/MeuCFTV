package com.rodrigohaynan.meucftv

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Confere no GitHub se há versão nova (no máximo a cada 6 horas). */
object UpdateChecker {
    private const val API = "https://api.github.com/repos/rodrigohaynan/MeuCFTV/releases/latest"
    const val APK_URL = "https://github.com/rodrigohaynan/MeuCFTV/releases/latest/download/MeuCFTV.apk"
    private const val PREFS = "meucftv_update"
    private const val EVERY_MS = 6 * 60 * 60_000L

    /** "v0.20.0-build120" -> [0, 20, 0] */
    internal fun parse(tag: String): List<Int> =
        tag.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

    internal fun isNewer(tag: String, installed: String): Boolean {
        val a = parse(tag)
        val b = parse(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (diff != 0) return diff > 0
        }
        return false
    }

    /** Versão nova disponível (ex.: "0.20.1") ou null. Fora da thread principal. */
    fun newVersion(context: Context, installed: String): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var tag = prefs.getString("tag", "").orEmpty()
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("checked", 0L) !in 0 until EVERY_MS) {
            val connection = URL(API).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                if (connection.responseCode in 200..299) {
                    tag = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        .optString("tag_name")
                    prefs.edit().putString("tag", tag).putLong("checked", now).apply()
                }
            } finally {
                connection.disconnect()
            }
        }
        return tag.takeIf { it.isNotBlank() && isNewer(it, installed) }
            ?.removePrefix("v")?.substringBefore('-')
    }
}

/** Configurações: versão instalada e aviso de versão nova. */
@Composable
fun UpdateCard() {
    val context = LocalContext.current
    val installed = BuildConfigVersion.name
    var newer by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        newer = withContext(Dispatchers.IO) {
            runCatching { UpdateChecker.newVersion(context, installed) }.getOrNull()
        }
    }

    val version = newer
    if (version == null) {
        Text("Versão $installed", style = MaterialTheme.typography.bodySmall)
        return
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Versão $version disponível", style = MaterialTheme.typography.titleMedium)
            Text(
                "Este celular está com a $installed. Instale a mesma versão em todos os celulares; " +
                    "suas câmeras e senhas são mantidas.",
                style = MaterialTheme.typography.bodySmall
            )
            Button(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.APK_URL)))
                    }
                }
            ) { Text("Baixar atualização") }
        }
    }
}
