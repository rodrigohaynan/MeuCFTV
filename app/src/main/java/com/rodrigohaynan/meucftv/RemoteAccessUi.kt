package com.rodrigohaynan.meucftv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Configurações > Acesso remoto: ver as câmeras fora de casa, sem Tailscale. */
@Composable
fun RemoteAccessCard(hubEnabled: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(Rtc.isEnabled(context)) }
    var hostStatus by remember { mutableStateOf(RemoteAccessHost.status) }
    var viewerStatus by remember { mutableStateOf(RemoteAccess.status) }
    var testResult by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    val cloudReady = remember { CloudStore(context).load().isConfigured }

    LaunchedEffect(Unit) {
        while (true) {
            hostStatus = RemoteAccessHost.status
            viewerStatus = RemoteAccess.status
            delay(1_500)
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Acesso remoto (fora de casa)", style = MaterialTheme.typography.titleMedium)
            Text(
                "Veja as câmeras e o celular Hub pelo 4G/5G ou outro Wi‑Fi, sem Tailscale. " +
                    "Os celulares se ligam direto pela internet; a nuvem só troca o convite.",
                style = MaterialTheme.typography.bodySmall
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Usar acesso remoto",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = {
                        enabled = it
                        Rtc.setEnabled(context, it)
                    }
                )
            }

            if (!cloudReady) {
                Text(
                    "⚠ Precisa da nuvem (Google Drive ou R2) conectada, com a mesma conta nos dois celulares.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (hubEnabled) {
                Text(
                    "Este celular é o Hub: $hostStatus",
                    style = MaterialTheme.typography.bodySmall
                )
            } else {
                Text(
                    "Situação: $viewerStatus",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(
                    enabled = enabled && cloudReady && !testing,
                    onClick = {
                        testing = true
                        testResult = "Testando... (pode levar até 1 minuto)"
                        scope.launch {
                            testResult = withContext(Dispatchers.IO) {
                                runCatching { RemoteAccess.test(context) }
                                    .getOrElse { "Não funcionou: ${it.message ?: it.javaClass.simpleName}" }
                            }
                            testing = false
                        }
                    }
                ) {
                    Text("Testar acesso remoto")
                }
                if (testResult.isNotBlank()) {
                    Text(testResult, style = MaterialTheme.typography.bodyMedium)
                }
                var alerts by remember { mutableStateOf(HubAliveMonitor.isEnabled(context)) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Avisar se o Hub ficar fora do ar (confere a cada 30 min)",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = alerts,
                        onCheckedChange = {
                            alerts = it
                            HubAliveMonitor.setEnabled(context, it)
                        }
                    )
                }
                Text(
                    "Para testar como se estivesse na rua: desligue o Wi‑Fi deste celular e toque em Testar.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
