package com.rodrigohaynan.meucftv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import kotlinx.coroutines.delay

/** "Manter o Hub sempre ligado": o que o Android exige para não fechar o app. */
@Composable
fun HubKeepAliveSection() {
    val context = LocalContext.current
    var exempt by remember { mutableStateOf(HubWatchdog.isBatteryExempt(context)) }
    var gap by remember { mutableStateOf(HubHealth.lastGap(context)) }
    var overlay by remember { mutableStateOf(AutoResumeActivity.canAutoResume(context)) }

    // Atualiza ao voltar da tela de configurações do Android.
    LaunchedEffect(Unit) {
        while (true) {
            exempt = HubWatchdog.isBatteryExempt(context)
            gap = HubHealth.lastGap(context)
            overlay = AutoResumeActivity.canAutoResume(context)
            delay(2_000)
        }
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Manter o Hub sempre ligado", style = MaterialTheme.typography.titleSmall)

        Text(
            if (exempt) "✓ Bateria sem restrição: o Android não fecha o Hub e o vigia consegue religá-lo."
            else "✗ Bateria com restrição: com a tela apagada o Android pode fechar o Hub e parar as gravações.",
            style = MaterialTheme.typography.bodySmall,
            color = if (exempt) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
        )
        if (!exempt) {
            Button(
                onClick = {
                    runCatching { context.startActivity(HubWatchdog.batteryExemptionIntent(context)) }
                        .onFailure {
                            runCatching { context.startActivity(HubWatchdog.autostartIntents(context).last()) }
                        }
                }
            ) { Text("Liberar bateria") }
        }

        Text(
            if (HubWatchdog.isXiaomi()) {
                "Xiaomi/Redmi/POCO: ligue também o Início automático do MeuCFTV e, na tela de " +
                    "apps recentes, segure o MeuCFTV e toque no cadeado."
            } else {
                "Na tela de apps recentes, não feche o MeuCFTV. Se o celular tiver \"Início " +
                    "automático\", ligue para o MeuCFTV."
            },
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedButton(
            onClick = {
                val opened = HubWatchdog.autostartIntents(context).any { intent ->
                    runCatching { context.startActivity(intent) }.isSuccess
                }
                if (!opened) return@OutlinedButton
            }
        ) { Text(if (HubWatchdog.isXiaomi()) "Abrir Início automático" else "Abrir ajustes do app") }

        Text(
            if (overlay) "✓ Sobrepor liberado: depois de reiniciar, o app se abre sozinho por alguns segundos para religar a câmera."
            else "✗ Depois de reiniciar, a câmera deste celular só volta se alguém abrir o app.",
            style = MaterialTheme.typography.bodySmall,
            color = if (overlay) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
        )
        if (!overlay) {
            Button(
                onClick = { runCatching { context.startActivity(AutoResumeActivity.overlayPermissionIntent(context)) } }
            ) { Text("Permitir sobrepor a outros apps") }
            if (HubWatchdog.isXiaomi()) {
                Text(
                    "Xiaomi: em Outras permissões do MeuCFTV, ligue também \"Exibir janelas pop-up " +
                        "em segundo plano\" e \"Exibir na tela de bloqueio\".",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        Text(
            "Depois de reiniciar, o Android só deixa o app funcionar após o primeiro desbloqueio. " +
                "Para o Hub voltar sem ninguém mexer, deixe o bloqueio de tela deste celular em " +
                "\"Nenhum\" ou \"Deslizar\" (sem senha).",
            style = MaterialTheme.typography.bodySmall
        )

        gap?.let {
            Text(
                "Última queda: $it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Text(
            "A cada 10 minutos o app confere se o Hub está ligado e religa se precisar. A câmera " +
                "deste celular só volta com o app aberto: nesse caso chega um aviso para tocar.",
            style = MaterialTheme.typography.bodySmall
        )
    }
}

/** "Falta de energia": gravar leve na bateria e enviar pelo 4G. */
@Composable
fun PowerOutageSection() {
    val context = LocalContext.current
    var settings by remember { mutableStateOf(PowerOutage.settings(context)) }
    var status by remember { mutableStateOf(PowerOutage.statusLine(context)) }

    LaunchedEffect(Unit) {
        while (true) {
            status = PowerOutage.statusLine(context)
            delay(2_000)
        }
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Falta de energia", style = MaterialTheme.typography.titleSmall)
        Text(
            "Quando o carregador e o Wi‑Fi caem juntos, a câmera deste celular continua gravando na " +
                "bateria e guarda os clipes no celular. Quando a internet volta, tudo sobe para a nuvem. " +
                "As câmeras Yoosee/iCSee desligam sem energia (só com nobreak).",
            style = MaterialTheme.typography.bodySmall
        )
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Economizar bateria", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Grava em 480p e 10 quadros/s e pausa o acesso remoto. Com " +
                        "${PowerOutage.LOW_BATTERY_PCT}% de bateria a gravação pausa para o celular não desligar.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            androidx.compose.material3.Switch(
                checked = settings.saveBattery,
                onCheckedChange = {
                    PowerOutage.setSaveBattery(context, it)
                    settings = PowerOutage.settings(context)
                }
            )
        }
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Enviar pelo 4G (se tiver chip)", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Os clipes com movimento sobem na hora pelos dados móveis (cerca de 1,5 MB cada); " +
                        "os outros ficam no celular e sobem quando o Wi‑Fi voltar. Deixe os dados móveis ligados.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            androidx.compose.material3.Switch(
                checked = settings.use4g,
                onCheckedChange = {
                    PowerOutage.setUse4g(context, it)
                    settings = PowerOutage.settings(context)
                }
            )
        }
        if (status.isNotBlank()) {
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = if (PowerOutage.active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
