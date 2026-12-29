package com.rodrigohaynan.meucftv

import android.accounts.Account
import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Login Google com acesso só aos arquivos que o próprio app cria no Drive. */
object DriveAuth {
    const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
    const val SCOPE_EMAIL = "https://www.googleapis.com/auth/userinfo.email"

    fun request(): AuthorizationRequest =
        AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(SCOPE_DRIVE_FILE), Scope(SCOPE_EMAIL)))
            .build()

    /** Token de acesso sem abrir tela (precisa de login feito antes no app). */
    fun accessToken(context: Context): String {
        val result = Tasks.await(
            Identity.getAuthorizationClient(context).authorize(request()),
            30,
            TimeUnit.SECONDS
        )
        if (result.hasResolution()) {
            throw IOException("Entre com o Google de novo no app (Configurações > Nuvem)")
        }
        return result.accessToken ?: throw IOException("O Google não devolveu o acesso")
    }

    fun clearToken(context: Context, token: String) {
        runCatching {
            Tasks.await(
                Identity.getAuthorizationClient(context)
                    .clearToken(ClearTokenRequest.builder().setToken(token).build()),
                15,
                TimeUnit.SECONDS
            )
        }
    }

    fun revoke(context: Context, email: String) {
        if (email.isBlank()) return
        Tasks.await(
            Identity.getAuthorizationClient(context).revokeAccess(
                RevokeAccessRequest.builder()
                    .setAccount(Account(email, "com.google"))
                    .setScopes(listOf(Scope(SCOPE_DRIVE_FILE), Scope(SCOPE_EMAIL)))
                    .build()
            ),
            30,
            TimeUnit.SECONDS
        )
    }

    /** E-mail da conta conectada. */
    fun email(context: Context): String {
        val token = accessToken(context)
        val connection = URL("https://www.googleapis.com/oauth2/v3/userinfo")
            .openConnection() as HttpURLConnection
        connection.setRequestProperty("Authorization", "Bearer $token")
        try {
            if (connection.responseCode !in 200..299) {
                throw IOException("Não foi possível ler a conta (HTTP ${connection.responseCode})")
            }
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            return json.optString("email").ifBlank { "conta Google" }
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * Clipes no Google Drive do usuário, na pasta "MeuCFTV/<câmera>/".
 * Cada arquivo guarda o dia em appProperties para listar rápido.
 */
class DriveClipStore(private val context: Context) : ClipStore {

    private class Response(val code: Int, val body: String, val location: String?)

    override fun upload(file: File, camera: String, stamp: String) {
        val folder = cameraFolder(camera, create = true)
            ?: throw IOException("Não foi possível criar a pasta da câmera no Drive")

        val metadata = JSONObject()
            .put("name", "$stamp.mp4")
            .put("mimeType", "video/mp4")
            .put("parents", org.json.JSONArray().put(folder))
            .put(
                "appProperties",
                JSONObject()
                    .put("day", DvrKeys.dayFromStamp(stamp))
                    .put("stamp", stamp)
            )
            .toString()

        // Upload resumível: 1) cria a sessão, 2) envia o vídeo.
        val start = call(
            method = "POST",
            url = "$UPLOAD_API/files?uploadType=resumable&fields=id",
            body = metadata.toByteArray(Charsets.UTF_8),
            contentType = "application/json; charset=UTF-8",
            extraHeaders = mapOf(
                "X-Upload-Content-Type" to "video/mp4",
                "X-Upload-Content-Length" to file.length().toString()
            )
        )
        val session = start.location ?: throw IOException("O Drive não abriu o envio")

        withToken { token ->
            val connection = PowerOutage.openCloud(URL(session))
            try {
                connection.requestMethod = "PUT"
                connection.connectTimeout = 15_000
                connection.readTimeout = 120_000
                connection.doOutput = true
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Content-Type", "video/mp4")
                connection.setFixedLengthStreamingMode(file.length())
                connection.outputStream.use { output ->
                    FileInputStream(file).use { StallGuard.copy(connection, it, output) }
                }
                val code = connection.responseCode
                val body = readBody(connection)
                Response(code, body, null)
            } finally {
                connection.disconnect()
            }
        }.also { response ->
            if (response.code !in 200..299) {
                throw IOException("Envio ao Drive falhou (HTTP ${response.code}): ${errorMessage(response.body)}")
            }
        }
    }

    override fun listCameras(): List<String> {
        val root = rootFolder(create = false) ?: return emptyList()
        return listFiles(
            "'$root' in parents and mimeType='$FOLDER' and trashed=false",
            "files(id,name)"
        ).map { it.optString("name") }.filter { it.isNotBlank() }.sorted()
    }

    override fun listClips(camera: String, day: String): List<ClipRef> {
        val folder = cameraFolder(camera, create = false) ?: return emptyList()
        return listFiles(
            "'$folder' in parents and trashed=false and " +
                "appProperties has { key='day' and value='$day' }",
            "files(id,name,size)"
        ).map { json ->
            ClipRef(
                id = json.optString("id"),
                camera = camera,
                stamp = json.optString("name").removeSuffix(".mp4"),
                size = json.optString("size").toLongOrNull() ?: 0L
            )
        }.sortedBy { it.stamp }
    }

    override fun enforceQuota(limitBytes: Long): Int {
        val root = rootFolder(create = false) ?: return 0
        val folders = listFiles(
            "'$root' in parents and mimeType='$FOLDER' and trashed=false",
            "files(id,name)"
        )

        val clips = folders.flatMap { folder ->
            listFiles(
                "'${folder.optString("id")}' in parents and trashed=false and mimeType!='$FOLDER'",
                "files(id,name,size)"
            )
        }.map { json ->
            Triple(
                json.optString("id"),
                json.optString("name").removeSuffix(".mp4"),
                json.optString("size").toLongOrNull() ?: 0L
            )
        }

        val total = clips.sumOf { it.third }

        // Também respeita o espaço livre real do Drive (dividido com Gmail e Fotos).
        var limit = limitBytes
        runCatching {
            val about = JSONObject(
                call("GET", "$API/about?fields=storageQuota(limit,usage)").body
            ).optJSONObject("storageQuota")
            val driveLimit = about?.optString("limit")?.toLongOrNull()
            val usage = about?.optString("usage")?.toLongOrNull()
            if (driveLimit != null && usage != null) {
                val freeForUs = total + (driveLimit - usage) - RESERVE_BYTES
                if (freeForUs < limit) limit = freeForUs.coerceAtLeast(0L)
            }
        }

        var removed = 0
        val old = ClipRetention.toDelete(
            clips.map { ClipRetention.Item(it.first, it.second, it.third) },
            limit,
            System.currentTimeMillis()
        )
        for (clip in old) {
            val response = call("DELETE", "$API/files/${clip.id}", allowError = true)
            if (response.code in 200..299 || response.code == 404) removed++
        }
        return removed
    }

    override fun playback(clip: ClipRef): PlaybackSource =
        PlaybackSource(
            "$API/files/${clip.id}?alt=media",
            mapOf("Authorization" to "Bearer ${DriveAuth.accessToken(context)}")
        )

    override fun describe(): String {
        val email = DriveAuth.email(context)
        val cameras = listCameras().size
        val free = runCatching {
            val quota = JSONObject(
                call("GET", "$API/about?fields=storageQuota(limit,usage)").body
            ).optJSONObject("storageQuota")
            val limit = quota?.optString("limit")?.toLongOrNull()
            val usage = quota?.optString("usage")?.toLongOrNull()
            if (limit != null && usage != null) {
                String.format(java.util.Locale.US, " • %.1f GB livres", (limit - usage) / 1_073_741_824.0)
            } else {
                ""
            }
        }.getOrDefault("")
        return "Conectado: $email • $cameras câmera(s) com gravações$free"
    }

    override fun putHubInfo(json: String) = putText(HUB_FILE, json)

    override fun getHubInfo(): String? = getText(HUB_FILE)

    override fun putText(name: String, text: String) {
        val root = rootFolder(create = true) ?: return
        val id = fileCache[name] ?: findRootFile(root, name) ?: JSONObject(
            call(
                "POST",
                "$API/files?fields=id",
                JSONObject()
                    .put("name", name)
                    .put("mimeType", "application/json")
                    .put("parents", org.json.JSONArray().put(root))
                    .toString()
                    .toByteArray(Charsets.UTF_8),
                "application/json; charset=UTF-8"
            ).body
        ).getString("id")
        fileCache[name] = id

        // HttpURLConnection não tem PATCH: o Google aceita o "override".
        val response = call(
            "POST",
            "$UPLOAD_API/files/$id?uploadType=media",
            text.toByteArray(Charsets.UTF_8),
            "application/json",
            mapOf("X-HTTP-Method-Override" to "PATCH"),
            allowError = true
        )
        if (response.code == 404) {
            fileCache.remove(name)
            putText(name, text)
        } else if (response.code !in 200..299) {
            throw IOException("Drive recusou $name (HTTP ${response.code})")
        }
    }

    override fun getText(name: String): String? {
        val root = rootFolder(create = false) ?: return null
        val id = fileCache[name] ?: findRootFile(root, name) ?: return null
        fileCache[name] = id
        val response = call("GET", "$API/files/$id?alt=media", allowError = true)
        if (response.code == 404) fileCache.remove(name)
        return if (response.code in 200..299) response.body else null
    }

    private fun findRootFile(root: String, name: String): String? =
        listFiles(
            "name='$name' and '$root' in parents and trashed=false",
            "files(id,name)"
        ).firstOrNull()?.optString("id")?.takeIf { it.isNotBlank() }

    // ---------- Pastas ----------

    private fun rootFolder(create: Boolean): String? {
        folderCache[ROOT_NAME]?.let { return it }
        val found = listFiles(
            "name='$ROOT_NAME' and mimeType='$FOLDER' and 'root' in parents and trashed=false",
            "files(id,name)"
        ).firstOrNull()?.optString("id")
        val id = found ?: if (create) createFolder(ROOT_NAME, null) else null
        if (id != null) folderCache[ROOT_NAME] = id
        return id
    }

    private fun cameraFolder(camera: String, create: Boolean): String? {
        folderCache["cam:$camera"]?.let { return it }
        val root = rootFolder(create) ?: return null
        val safe = camera.replace("'", "")
        val found = listFiles(
            "name='$safe' and mimeType='$FOLDER' and '$root' in parents and trashed=false",
            "files(id,name)"
        ).firstOrNull()?.optString("id")
        val id = found ?: if (create) createFolder(safe, root) else null
        if (id != null) folderCache["cam:$camera"] = id
        return id
    }

    private fun createFolder(name: String, parent: String?): String {
        val json = JSONObject()
            .put("name", name)
            .put("mimeType", FOLDER)
        if (parent != null) json.put("parents", org.json.JSONArray().put(parent))
        val response = call(
            "POST",
            "$API/files?fields=id",
            json.toString().toByteArray(Charsets.UTF_8),
            "application/json; charset=UTF-8"
        )
        return JSONObject(response.body).getString("id")
    }

    // ---------- HTTP ----------

    private fun listFiles(query: String, fields: String): List<JSONObject> {
        val results = ArrayList<JSONObject>()
        var pageToken: String? = null
        var pages = 0
        do {
            val url = StringBuilder("$API/files?pageSize=1000&spaces=drive")
                .append("&q=").append(URLEncoder.encode(query, "UTF-8"))
                .append("&fields=").append(URLEncoder.encode("nextPageToken,$fields", "UTF-8"))
            if (pageToken != null) {
                url.append("&pageToken=").append(URLEncoder.encode(pageToken, "UTF-8"))
            }
            val json = JSONObject(call("GET", url.toString()).body)
            val files = json.optJSONArray("files")
            if (files != null) {
                for (i in 0 until files.length()) results += files.getJSONObject(i)
            }
            pageToken = json.optString("nextPageToken").ifBlank { null }
            pages++
        } while (pageToken != null && pages < 50)
        return results
    }

    private fun call(
        method: String,
        url: String,
        body: ByteArray? = null,
        contentType: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        allowError: Boolean = false
    ): Response {
        val response = withToken { token ->
            val connection = PowerOutage.openCloud(URL(url))
            try {
                connection.requestMethod = method
                connection.connectTimeout = 15_000
                connection.readTimeout = 60_000
                connection.setRequestProperty("Authorization", "Bearer $token")
                extraHeaders.forEach { (k, v) -> connection.setRequestProperty(k, v) }
                if (body != null) {
                    connection.doOutput = true
                    if (contentType != null) connection.setRequestProperty("Content-Type", contentType)
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.outputStream.use { it.write(body) }
                }
                val code = connection.responseCode
                Response(code, readBody(connection), connection.getHeaderField("Location"))
            } finally {
                connection.disconnect()
            }
        }
        if (!allowError && response.code !in 200..299) {
            throw IOException("Drive HTTP ${response.code}: ${errorMessage(response.body)}")
        }
        return response
    }

    /** Executa com token; se o Google disser 401, renova o token e tenta de novo. */
    private fun withToken(block: (String) -> Response): Response {
        val token = DriveAuth.accessToken(context)
        val first = block(token)
        if (first.code != 401) return first
        DriveAuth.clearToken(context, token)
        return block(DriveAuth.accessToken(context))
    }

    private fun readBody(connection: HttpURLConnection): String =
        runCatching {
            val stream = if (connection.responseCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        }.getOrDefault("")

    private fun errorMessage(body: String): String =
        runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "sem detalhes"

    companion object {
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD_API = "https://www.googleapis.com/upload/drive/v3"
        private const val FOLDER = "application/vnd.google-apps.folder"
        private const val ROOT_NAME = "MeuCFTV"
        private const val RESERVE_BYTES = 512L * 1024 * 1024
        private const val HUB_FILE = "hub.json"

        private val folderCache = ConcurrentHashMap<String, String>()
        private val fileCache = ConcurrentHashMap<String, String>()

        fun clearCache() {
            folderCache.clear()
            fileCache.clear()
        }
    }
}
