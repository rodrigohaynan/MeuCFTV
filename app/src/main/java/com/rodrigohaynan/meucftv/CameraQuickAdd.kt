package com.rodrigohaynan.meucftv

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Adicionar câmera do jeito mais simples: marca, nome e senha.
 * O app descobre sozinho o endereço do vídeo (ONVIF ou caminhos conhecidos).
 */
@Composable
fun CameraQuickAdd(
    initialHost: String,
    initialName: String,
    initialBrand: CameraBrand,
    onvifPort: Int?,
    onSave: (CameraConfig) -> Unit,
    onManual: (CameraConfig) -> Unit,
    onCancel: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var brand by remember { mutableStateOf(initialBrand) }
    var host by remember { mutableStateOf(initialHost) }
    var name by remember { mutableStateOf(initialName) }
    var user by remember { mutableStateOf(initialBrand.user) }
    var password by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<String?>(null) }

    fun base(): CameraConfig =
        brand.defaults(name.trim().ifBlank { "Câmera" }, host.trim(), onvifPort?.takeIf { brand != CameraBrand.YOOSEE })
            .copy(
                rtspUser = user.trim(),
                onvifUser = if (brand == CameraBrand.YOOSEE) "administrator" else user.trim(),
                password = password
            )
            .let { it.copy(rtspPath = brand.fill(brand.mainPaths.first(), it.rtspUser, password), subPath = brand.fill(brand.subPaths.first(), it.rtspUser, password)) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Adicionar câmera", style = MaterialTheme.typography.titleMedium)
            Text("Qual é o app da câmera?", style = MaterialTheme.typography.bodySmall)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CameraBrand.entries.forEach { option ->
                    FilterChip(
                        selected = brand == option,
                        onClick = {
                            brand = option
                            user = option.user
                            failure = null
                        },
                        label = { Text(option.label) }
                    )
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Nome") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = host,
                onValueChange = { host = it.trim() },
                label = { Text("IP da câmera") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = user,
                onValueChange = { user = it.trim() },
                label = { Text("Usuário") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Senha") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth()
            )
            Text(brand.passwordHint, style = MaterialTheme.typography.bodySmall)

            if (working) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(progress, style = MaterialTheme.typography.bodySmall)
            }
            failure?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !working && host.isNotBlank() && (password.isNotEmpty() || brand != CameraBrand.YOOSEE),
                    onClick = {
                        working = true
                        failure = null
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                CameraAutoSetup.run(base()) { message -> progress = message }
                            }
                            working = false
                            val config = result.config
                            if (config != null) onSave(config) else failure = result.message
                        }
                    }
                ) { Text("Conectar") }
                TextButton(enabled = !working, onClick = { onManual(base()) }) { Text("Ajustar manualmente") }
                TextButton(enabled = !working, onClick = onCancel) { Text("Cancelar") }
            }
        }
    }
}
