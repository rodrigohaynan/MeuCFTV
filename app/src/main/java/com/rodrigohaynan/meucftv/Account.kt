package com.rodrigohaynan.meucftv

import android.content.Context
import android.util.Base64
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Conta MeuCFTV (Supabase): login por e-mail e as câmeras salvas na conta,
 * para aparecerem em qualquer celular logado.
 *
 * As senhas das câmeras vão para a nuvem criptografadas com uma chave tirada da
 * senha da conta (PBKDF2): nem o servidor consegue lê-las.
 */
object SupabaseConfig {
    /** Preenchidos quando o projeto do Supabase é criado (chave pública por natureza). */
    const val URL = "https://hyfkeevomrgvwzvogdhh.supabase.co"
    const val KEY = "sb_publishable_7FgppA47EBeLDfWQRe7xIA_JNoYxTjb"

    /** Página aberta pelo link do e-mail (confirmar conta / nova senha). */
    const val REDIRECT = "https://rodrigohaynan.github.io/MeuCFTV/conta-confirmada.html"

    /** Login desligado por enquanto (pedido do usuário); o código fica pronto para religar. */
    const val ENABLED = false

    val isReady: Boolean get() = ENABLED && URL.isNotBlank() && KEY.isNotBlank()
}

data class AccountSession(
    val email: String,
    val userId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long
)

/** Guarda a sessão e a chave das senhas, criptografadas no Android Keystore. */
class AccountStore(context: Context) {
    private val prefs = context.getSharedPreferences("meucftv_account", Context.MODE_PRIVATE)
    private val cipher = KeystoreCipher("meucftv_account")

    fun session(): AccountSession? {
        val refresh = cipher.decrypt(prefs.getString("refresh", null))
        if (refresh.isBlank()) return null
        return AccountSession(
            email = prefs.getString("email", "").orEmpty(),
            userId = prefs.getString("user_id", "").orEmpty(),
            accessToken = cipher.decrypt(prefs.getString("access", null)),
            refreshToken = refresh,
            expiresAt = prefs.getLong("expires_at", 0L)
        )
    }

    fun saveSession(session: AccountSession) {
        prefs.edit()
            .putString("email", session.email)
            .putString("user_id", session.userId)
            .putString("access", cipher.encrypt(session.accessToken))
            .putString("refresh", cipher.encrypt(session.refreshToken))
            .putLong("expires_at", session.expiresAt)
            .apply()
    }

    fun dataKey(): ByteArray? =
        cipher.decrypt(prefs.getString("data_key", null)).takeIf { it.isNotBlank() }
            ?.let { Base64.decode(it, Base64.NO_WRAP) }

    fun saveDataKey(key: ByteArray) {
        prefs.edit().putString("data_key", cipher.encrypt(Base64.encodeToString(key, Base64.NO_WRAP))).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}

/** Chamadas REST ao Supabase (Auth + banco), sem bibliotecas extras. */
object SupabaseApi {
    class ApiException(val code: Int, message: String) : IOException(message)

    private fun call(
        method: String,
        path: String,
        body: String? = null,
        token: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val connection = (URL(SupabaseConfig.URL.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("apikey", SupabaseConfig.KEY)
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = connection.responseCode
        val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        if (code !in 200..299) throw ApiException(code, friendlyError(code, text))
        return text
    }

    private fun friendlyError(code: Int, text: String): String {
        val json = runCatching { JSONObject(text) }.getOrNull()
        val raw = listOf("error_description", "msg", "message", "error")
            .firstNotNullOfOrNull { key -> json?.optString(key)?.takeIf { it.isNotBlank() } }
            .orEmpty()
        val lower = raw.lowercase()
        return when {
            "invalid login" in lower -> "E-mail ou senha incorretos."
            "email not confirmed" in lower -> "Confirme o e-mail: abra o link que chegou na sua caixa de entrada."
            "already registered" in lower || "already been registered" in lower -> "Este e-mail já tem conta. Use Entrar."
            "password" in lower && "6" in lower -> "A senha precisa ter pelo menos 6 caracteres."
            "rate limit" in lower -> "Muitas tentativas. Espere alguns minutos."
            raw.isNotBlank() -> raw
            else -> "Erro no servidor (HTTP $code)."
        }
    }

    private fun sessionFrom(json: JSONObject, fallbackEmail: String): AccountSession {
        val user = json.optJSONObject("user")
        return AccountSession(
            email = user?.optString("email").orEmpty().ifBlank { fallbackEmail },
            userId = user?.optString("id").orEmpty(),
            accessToken = json.getString("access_token"),
            refreshToken = json.getString("refresh_token"),
            expiresAt = System.currentTimeMillis() + json.optLong("expires_in", 3600) * 1000L
        )
    }

    /** Cria a conta. Devolve a sessão, ou null se precisar confirmar o e-mail antes. */
    fun signUp(email: String, password: String): AccountSession? {
        val text = call(
            "POST", "/auth/v1/signup?redirect_to=" + URLEncoder.encode(SupabaseConfig.REDIRECT, "UTF-8"),
            JSONObject().put("email", email).put("password", password).toString()
        )
        val json = JSONObject(text)
        return if (json.has("access_token")) sessionFrom(json, email) else null
    }

    fun signIn(email: String, password: String): AccountSession =
        sessionFrom(
            JSONObject(
                call(
                    "POST", "/auth/v1/token?grant_type=password",
                    JSONObject().put("email", email).put("password", password).toString()
                )
            ),
            email
        )

    fun refresh(session: AccountSession): AccountSession =
        sessionFrom(
            JSONObject(
                call(
                    "POST", "/auth/v1/token?grant_type=refresh_token",
                    JSONObject().put("refresh_token", session.refreshToken).toString()
                )
            ),
            session.email
        )

    fun recover(email: String) {
        call(
            "POST",
            "/auth/v1/recover?redirect_to=" + URLEncoder.encode(SupabaseConfig.REDIRECT, "UTF-8"),
            JSONObject().put("email", email).toString())
    }

    fun signOut(token: String) {
        runCatching { call("POST", "/auth/v1/logout", "{}", token) }
    }

    fun profileSalt(token: String): String? {
        val array = JSONArray(call("GET", "/rest/v1/profiles?select=crypto_salt", token = token))
        return array.optJSONObject(0)?.optString("crypto_salt")?.takeIf { it.isNotBlank() }
    }

    fun createProfile(token: String, salt: String) {
        call(
            "POST", "/rest/v1/profiles",
            JSONObject().put("crypto_salt", salt).toString(),
            token,
            mapOf("Prefer" to "return=minimal")
        )
    }

    fun listCameras(token: String): JSONArray =
        JSONArray(call("GET", "/rest/v1/cameras?select=id,data,password_enc,updated_at", token = token))

    fun upsertCamera(token: String, id: String, data: JSONObject, passwordEnc: String) {
        call(
            "POST", "/rest/v1/cameras?on_conflict=user_id,id",
            JSONObject()
                .put("id", id)
                .put("data", data)
                .put("password_enc", passwordEnc)
                .put("updated_at", java.time.Instant.now().toString())
                .toString(),
            token,
            mapOf("Prefer" to "resolution=merge-duplicates,return=minimal")
        )
    }

    fun deleteCamera(token: String, id: String) {
        call("DELETE", "/rest/v1/cameras?id=eq.${URLEncoder.encode(id, "UTF-8")}", token = token)
    }

    /** IP de internet de onde este celular está falando (o servidor vê). */
    fun myPublicIp(token: String): String =
        call("POST", "/rest/v1/rpc/my_ip", "{}", token).trim().trim('"')
}

/** Chave das senhas das câmeras, derivada da senha da conta. */
object CameraCrypto {
    fun deriveKey(password: String, saltB64: String): ByteArray {
        val salt = Base64.decode(saltB64, Base64.NO_WRAP)
        val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    fun newSalt(): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    fun encrypt(key: ByteArray, text: String): String {
        if (text.isEmpty()) return ""
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val out = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(out, Base64.NO_WRAP)
    }

    fun decrypt(key: ByteArray, stored: String): String {
        if (!stored.contains(":")) return ""
        return runCatching {
            val (ivText, body) = stored.split(":", limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, Base64.decode(ivText, Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(body, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrDefault("")
    }
}

/** Liga a lista de câmeras deste celular à conta. */
object AccountSync {
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile var status: String = ""
        private set

    fun isLoggedIn(context: Context): Boolean =
        SupabaseConfig.isReady && AccountStore(context).session() != null

    fun email(context: Context): String? = AccountStore(context).session()?.email

    /** Câmeras de celular são deste aparelho (ou sincronizadas pelo Hub): não vão para a conta. */
    private fun syncable(camera: SavedCamera): Boolean =
        camera.config.rtspPath != PhoneLiveServer.PATH &&
            camera.id != PhoneCameraSync.LOCAL_ID &&
            camera.id != PhoneCameraSync.REMOTE_ID

    /** Token válido (renova se estiver perto de vencer). */
    private fun token(context: Context): String? {
        val store = AccountStore(context)
        val session = store.session() ?: return null
        if (System.currentTimeMillis() < session.expiresAt - 60_000L && session.accessToken.isNotBlank()) {
            return session.accessToken
        }
        return try {
            SupabaseApi.refresh(session).also { store.saveSession(it) }.accessToken
        } catch (error: SupabaseApi.ApiException) {
            if (error.code in 400..403) {
                status = "Sessão expirada: entre de novo na conta."
                store.clear()
            }
            null
        }
    }

    /** Login ou cadastro: prepara a chave das senhas e junta as câmeras deste celular com as da conta. */
    fun completeLogin(context: Context, session: AccountSession, password: String) {
        val store = AccountStore(context)
        store.saveSession(session)
        val salt = SupabaseApi.profileSalt(session.accessToken)
            ?: CameraCrypto.newSalt().also { SupabaseApi.createProfile(session.accessToken, it) }
        store.saveDataKey(CameraCrypto.deriveKey(password, salt))
        syncNow(context, uploadLocalFirst = true)
    }

    fun signOut(context: Context) {
        val store = AccountStore(context)
        store.session()?.let { SupabaseApi.signOut(it.accessToken) }
        store.clear()
        status = "Você saiu da conta. As câmeras continuam neste celular."
    }

    /**
     * Junta: envia as câmeras locais que a conta não tem (no primeiro login) e
     * traz as da conta. Chamar fora da thread principal.
     */
    @Volatile private var lastSyncAt = 0L

    fun syncNow(context: Context, uploadLocalFirst: Boolean = false, force: Boolean = true): Boolean {
        if (!SupabaseConfig.isReady) return false
        if (!force && System.currentTimeMillis() - lastSyncAt < 60_000L) return false
        lastSyncAt = System.currentTimeMillis()
        val token = token(context) ?: return false
        val key = AccountStore(context).dataKey() ?: return false
        val registry = CameraRegistry(context)
        return try {
            val remote = SupabaseApi.listCameras(token)
            val remoteIds = (0 until remote.length()).map { remote.getJSONObject(it).getString("id") }.toSet()
            val local = registry.list()

            if (uploadLocalFirst) {
                local.filter { syncable(it) && it.id !in remoteIds }.forEach { camera ->
                    SupabaseApi.upsertCamera(
                        token, camera.id,
                        CameraRegistry.toJson(camera),
                        CameraCrypto.encrypt(key, camera.config.password)
                    )
                }
            }

            val fromAccount = SupabaseApi.listCameras(token)
            val localById = local.associateBy { it.id }
            val accountCameras = (0 until fromAccount.length()).map { index ->
                val row = fromAccount.getJSONObject(index)
                val id = row.getString("id")
                val data = row.getJSONObject("data").put("id", id)
                val stored = row.optString("password_enc")
                var password = CameraCrypto.decrypt(key, stored)
                if (password.isEmpty() && stored.isNotEmpty()) {
                    // Senha da conta foi trocada: a senha antiga desta câmera não abre mais.
                    // Usa a que este celular conhece e regrava com a chave nova.
                    password = localById[id]?.config?.password.orEmpty()
                    if (password.isNotEmpty()) {
                        SupabaseApi.upsertCamera(token, id, data, CameraCrypto.encrypt(key, password))
                    }
                }
                CameraRegistry.fromJson(data, password)
            }
            // Mantém as câmeras de celular deste aparelho; o resto vem da conta.
            val merged = local.filter { !syncable(it) } + accountCameras
            registry.replaceAll(merged)
            status = "Câmeras sincronizadas com a conta (${accountCameras.size})."
            true
        } catch (error: Exception) {
            status = "Falha ao sincronizar: ${error.message ?: error.javaClass.simpleName}"
            false
        }
    }

    fun pushLater(context: Context, camera: SavedCamera) {
        if (!syncable(camera) || !isLoggedIn(context)) return
        val app = context.applicationContext
        worker.execute {
            runCatching {
                val token = token(app) ?: return@runCatching
                val key = AccountStore(app).dataKey() ?: return@runCatching
                SupabaseApi.upsertCamera(
                    token, camera.id, CameraRegistry.toJson(camera),
                    CameraCrypto.encrypt(key, camera.config.password)
                )
            }.onFailure { status = "Não enviou \"${camera.config.name}\" para a conta: ${it.message}" }
        }
    }

    fun deleteLater(context: Context, id: String) {
        if (!isLoggedIn(context) || id == PhoneCameraSync.LOCAL_ID || id == PhoneCameraSync.REMOTE_ID) return
        val app = context.applicationContext
        worker.execute {
            runCatching {
                val token = token(app) ?: return@runCatching
                SupabaseApi.deleteCamera(token, id)
            }
        }
    }

    /**
     * Aprende o IP de internet das redes das câmeras com porta aberta no roteador:
     * se este celular alcança a câmera pela rede local, o IP de internet dele é o da casa dela.
     */
    fun learnPublicIps(context: Context) {
        if (!isLoggedIn(context)) return
        val token = token(context) ?: return
        val registry = CameraRegistry(context)
        val candidates = registry.list().filter { syncable(it) && it.config.publicRtspPort > 0 }
        if (candidates.isEmpty()) return
        var myIp: String? = null
        candidates.forEach { camera ->
            val c = camera.config
            val local = runCatching {
                Socket().use { it.connect(InetSocketAddress(c.host.trim(), c.rtspPort), 1_200) }
                true
            }.getOrDefault(false)
            if (!local) return@forEach
            val ip = myIp ?: runCatching { SupabaseApi.myPublicIp(token) }.getOrNull()?.also { myIp = it }
                ?: return@forEach
            val fresh = System.currentTimeMillis() - c.publicIpAt < 30 * 60_000L
            if (ip.isNotBlank() && (ip != c.publicIp || !fresh)) {
                registry.upsert(camera.copy(config = c.copy(publicIp = ip, publicIpAt = System.currentTimeMillis())))
            }
        }
    }

    /** Mantém o projeto gratuito ativo (o Supabase pausa após 7 dias sem uso). */
    fun keepAlive(context: Context) {
        if (!isLoggedIn(context)) return
        runCatching { token(context)?.let { SupabaseApi.listCameras(it) } }
    }
}
