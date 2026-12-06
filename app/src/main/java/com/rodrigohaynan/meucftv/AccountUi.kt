package com.rodrigohaynan.meucftv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Configurações › Conta: entrar, criar conta, sair. */
@Composable
fun AccountCard(onCamerasChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loggedEmail by remember { mutableStateOf(AccountSync.email(context)) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    fun run(action: suspend () -> String) {
        working = true
        message = ""
        scope.launch {
            message = runCatching { action() }.getOrElse { it.message ?: it.javaClass.simpleName }
            working = false
            loggedEmail = AccountSync.email(context)
            onCamerasChanged()
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Conta MeuCFTV", style = MaterialTheme.typography.titleMedium)

            if (!SupabaseConfig.isReady) {
                Text(
                    "O login por e-mail ainda está sendo ativado nesta versão.",
                    style = MaterialTheme.typography.bodySmall
                )
                return@Column
            }

            val logged = loggedEmail
            if (logged != null) {
                Text("Conectado como $logged", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Suas câmeras ficam salvas na conta: entre com o mesmo e-mail em outro celular e " +
                        "elas aparecem lá. As senhas das câmeras vão criptografadas com a sua senha.",
                    style = MaterialTheme.typography.bodySmall
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !working,
                        onClick = {
                            run {
                                withContext(Dispatchers.IO) { AccountSync.syncNow(context) }
                                AccountSync.status
                            }
                        }
                    ) { Text("Sincronizar agora") }
                    TextButton(
                        enabled = !working,
                        onClick = {
                            run {
                                withContext(Dispatchers.IO) { AccountSync.signOut(context) }
                                AccountSync.status
                            }
                        }
                    ) { Text("Sair") }
                }
            } else {
                Text(
                    if (creating) "Crie sua conta para guardar as câmeras e vê-las em qualquer celular."
                    else "Entre para ver as suas câmeras em qualquer celular.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it.trim() },
                    label = { Text("E-mail") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(if (creating) "Senha (mín. 6 caracteres)" else "Senha") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !working && email.contains("@") && password.length >= 6,
                        onClick = {
                            val e = email
                            val p = password
                            run {
                                withContext(Dispatchers.IO) {
                                    if (creating) {
                                        val session = SupabaseApi.signUp(e, p)
                                        if (session == null) {
                                            "Conta criada! Abra o link que enviamos para $e e depois toque em Entrar."
                                        } else {
                                            AccountSync.completeLogin(context, session, p)
                                            "Conta criada e conectada. " + AccountSync.status
                                        }
                                    } else {
                                        AccountSync.completeLogin(context, SupabaseApi.signIn(e, p), p)
                                        "Bem-vindo! " + AccountSync.status
                                    }
                                }
                            }
                            password = ""
                        }
                    ) { Text(if (creating) "Criar conta" else "Entrar") }
                    TextButton(enabled = !working, onClick = { creating = !creating; message = "" }) {
                        Text(if (creating) "Já tenho conta" else "Criar conta")
                    }
                }
                if (!creating) {
                    TextButton(
                        enabled = !working && email.contains("@"),
                        onClick = {
                            val e = email
                            run {
                                withContext(Dispatchers.IO) { SupabaseApi.recover(e) }
                                "Enviamos um link para redefinir a senha para $e. Depois disso, as senhas " +
                                    "das câmeras precisam ser digitadas de novo."
                            }
                        }
                    ) { Text("Esqueci a senha") }
                }
            }

            if (working) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
        }
    }
}
