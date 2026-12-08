package com.rodrigohaynan.meucftv

import android.util.Xml
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.xmlpull.v1.XmlPullParser

data class R2Object(
    val key: String,
    val size: Long
)

data class R2Listing(
    val objects: List<R2Object>,
    val prefixes: List<String>
)

/**
 * Cliente mínimo para Cloudflare R2 (API S3, assinatura AWS SigV4).
 * Sem dependências externas: usa HttpURLConnection.
 */
class R2Client(config: CloudConfig) {

    private val accessKeyId = config.accessKeyId.trim()
    private val secretAccessKey = config.secretAccessKey.trim()
    private val bucket = config.bucket.trim().trim('/')
    private val host = "${normalizeAccountId(config.accountId)}.r2.cloudflarestorage.com"

    fun putFile(key: String, file: File, contentType: String = "video/mp4") {
        val path = objectPath(key)
        val payloadHash = sha256Hex(file)
        val headers = signHeaders("PUT", path, emptyMap(), payloadHash)
        val connection = open("PUT", path, emptyMap(), headers)

        connection.doOutput = true
        connection.setRequestProperty("Content-Type", contentType)
        connection.setFixedLengthStreamingMode(file.length())
        connection.outputStream.use { output ->
            FileInputStream(file).use { input ->
                input.copyTo(output, 64 * 1024)
            }
        }

        finish(connection)
    }

    fun putBytes(key: String, bytes: ByteArray, contentType: String) {
        val path = objectPath(key)
        val headers = signHeaders("PUT", path, emptyMap(), sha256Hex(bytes))
        val connection = open("PUT", path, emptyMap(), headers)
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", contentType)
        connection.setFixedLengthStreamingMode(bytes.size)
        connection.outputStream.use { it.write(bytes) }
        finish(connection)
    }

    /** Lê um objeto pequeno de texto. Retorna null se não existir. */
    fun getText(key: String): String? {
        val path = objectPath(key)
        val headers = signHeaders("GET", path, emptyMap(), EMPTY_SHA256)
        val connection = open("GET", path, emptyMap(), headers)
        return try {
            finish(connection)
        } catch (error: IOException) {
            if (error.message?.contains("HTTP 404") == true) null else throw error
        }
    }

    fun delete(key: String) {
        val path = objectPath(key)
        val headers = signHeaders("DELETE", path, emptyMap(), EMPTY_SHA256)
        finish(open("DELETE", path, emptyMap(), headers))
    }

    fun list(prefix: String, delimiter: String? = null): R2Listing {
        val objects = ArrayList<R2Object>()
        val prefixes = ArrayList<String>()
        var token: String? = null
        var pages = 0

        do {
            val query = LinkedHashMap<String, String>()
            query["list-type"] = "2"
            query["prefix"] = prefix
            query["max-keys"] = "1000"
            if (delimiter != null) query["delimiter"] = delimiter
            if (token != null) query["continuation-token"] = token

            val path = "/$bucket"
            val headers = signHeaders("GET", path, query, EMPTY_SHA256)
            val connection = open("GET", path, query, headers)
            val body = finish(connection)
            val page = parseListing(body)

            objects += page.objects
            prefixes += page.prefixes
            token = if (page.truncated) page.nextToken else null
            pages++
        } while (token != null && pages < 50)

        return R2Listing(objects, prefixes)
    }

    /** URL temporária para o player baixar/reproduzir um clipe. */
    fun presignGet(key: String, expiresSeconds: Int = 3600): String {
        val path = objectPath(key)
        val now = Date()
        val amzDate = formatUtc("yyyyMMdd'T'HHmmss'Z'", now)
        val dateStamp = formatUtc("yyyyMMdd", now)
        val (canonicalQuery, canonicalRequest) = presignCanonical(
            host, path, accessKeyId, amzDate, dateStamp, REGION, expiresSeconds
        )
        val signature = signatureFor(secretAccessKey, dateStamp, amzDate, REGION, canonicalRequest)
        return "https://$host$path?$canonicalQuery&X-Amz-Signature=$signature"
    }

    private fun signHeaders(
        method: String,
        path: String,
        query: Map<String, String>,
        payloadHash: String
    ): Map<String, String> {
        val now = Date()
        val amzDate = formatUtc("yyyyMMdd'T'HHmmss'Z'", now)
        val dateStamp = formatUtc("yyyyMMdd", now)
        val scope = "$dateStamp/$REGION/$SERVICE/aws4_request"
        val signedHeaders = "host;x-amz-content-sha256;x-amz-date"

        val canonicalHeaders =
            "host:$host\n" +
                "x-amz-content-sha256:$payloadHash\n" +
                "x-amz-date:$amzDate\n"

        val canonicalRequest = listOf(
            method,
            path,
            canonicalQuery(query),
            canonicalHeaders,
            signedHeaders,
            payloadHash
        ).joinToString("\n")

        val signature = signatureFor(secretAccessKey, dateStamp, amzDate, REGION, canonicalRequest)

        return mapOf(
            "x-amz-date" to amzDate,
            "x-amz-content-sha256" to payloadHash,
            "Authorization" to
                "$ALGORITHM Credential=$accessKeyId/$scope, " +
                "SignedHeaders=$signedHeaders, Signature=$signature"
        )
    }

    private fun open(
        method: String,
        path: String,
        query: Map<String, String>,
        headers: Map<String, String>
    ): HttpURLConnection {
        val queryText = canonicalQuery(query)
        val url = URL(
            "https://$host$path" + if (queryText.isNotEmpty()) "?$queryText" else ""
        )
        val connection = url.openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.useCaches = false
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        return connection
    }

    private fun finish(connection: HttpURLConnection): String {
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                val error = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText() }
                }.getOrNull().orEmpty()
                val message = Regex("<Message>(.*?)</Message>")
                    .find(error)?.groupValues?.get(1)
                    ?: Regex("<Code>(.*?)</Code>").find(error)?.groupValues?.get(1)
                    ?: "sem detalhes"
                throw IOException("R2 HTTP $code: $message")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    internal class ListingPage(
        val objects: List<R2Object>,
        val prefixes: List<String>,
        val truncated: Boolean,
        val nextToken: String?
    )

    internal fun parseListing(xml: String): ListingPage {
        val objects = ArrayList<R2Object>()
        val prefixes = ArrayList<String>()
        var truncated = false
        var nextToken: String? = null

        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))

        var inContents = false
        var inPrefixes = false
        var key = ""
        var size = 0L
        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "Contents" -> {
                        inContents = true
                        key = ""
                        size = 0L
                    }
                    "CommonPrefixes" -> inPrefixes = true
                    "Key" -> if (inContents) key = parser.nextText()
                    "Size" -> if (inContents) {
                        size = parser.nextText().trim().toLongOrNull() ?: 0L
                    }
                    "Prefix" -> if (inPrefixes) prefixes += parser.nextText()
                    "IsTruncated" -> truncated = parser.nextText().trim() == "true"
                    "NextContinuationToken" -> nextToken = parser.nextText()
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "Contents" -> {
                        inContents = false
                        if (key.isNotEmpty()) objects += R2Object(key, size)
                    }
                    "CommonPrefixes" -> inPrefixes = false
                }
            }
            event = parser.next()
        }

        return ListingPage(objects, prefixes, truncated, nextToken)
    }

    private fun objectPath(key: String): String =
        "/$bucket/" + encode(key.trimStart('/'), keepSlash = true)

    companion object {
        private const val ALGORITHM = "AWS4-HMAC-SHA256"
        private const val REGION = "auto"
        private const val SERVICE = "s3"
        private const val EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

        internal fun presignCanonical(
            host: String,
            path: String,
            accessKeyId: String,
            amzDate: String,
            dateStamp: String,
            region: String,
            expiresSeconds: Int
        ): Pair<String, String> {
            val scope = "$dateStamp/$region/$SERVICE/aws4_request"
            val query = linkedMapOf(
                "X-Amz-Algorithm" to ALGORITHM,
                "X-Amz-Credential" to "$accessKeyId/$scope",
                "X-Amz-Date" to amzDate,
                "X-Amz-Expires" to expiresSeconds.toString(),
                "X-Amz-SignedHeaders" to "host"
            )
            val canonicalQuery = canonicalQuery(query)
            val canonicalRequest = listOf(
                "GET",
                path,
                canonicalQuery,
                "host:$host\n",
                "host",
                "UNSIGNED-PAYLOAD"
            ).joinToString("\n")
            return canonicalQuery to canonicalRequest
        }

        internal fun signatureFor(
            secretAccessKey: String,
            dateStamp: String,
            amzDate: String,
            region: String,
            canonicalRequest: String
        ): String {
            val scope = "$dateStamp/$region/$SERVICE/aws4_request"
            val stringToSign = listOf(
                ALGORITHM,
                amzDate,
                scope,
                sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8))
            ).joinToString("\n")

            val kDate = hmac("AWS4$secretAccessKey".toByteArray(Charsets.UTF_8), dateStamp)
            val kRegion = hmac(kDate, region)
            val kService = hmac(kRegion, SERVICE)
            val kSigning = hmac(kService, "aws4_request")
            return hex(hmac(kSigning, stringToSign))
        }

        fun normalizeAccountId(raw: String): String =
            raw.trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')
                .substringBefore(".r2.cloudflarestorage.com")
                .substringBefore('.')
                .lowercase(Locale.US)

        fun canonicalQuery(query: Map<String, String>): String =
            query.entries
                .map { encode(it.key, keepSlash = false) to encode(it.value, keepSlash = false) }
                .sortedWith(compareBy({ it.first }, { it.second }))
                .joinToString("&") { "${it.first}=${it.second}" }

        fun encode(value: String, keepSlash: Boolean): String {
            val builder = StringBuilder()
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xFF
                val ch = c.toChar()
                val unreserved =
                    (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') ||
                        ch == '-' || ch == '_' || ch == '.' || ch == '~'
                if (unreserved || (keepSlash && ch == '/')) {
                    builder.append(ch)
                } else {
                    builder.append('%')
                    builder.append(HEX_UPPER[c shr 4])
                    builder.append(HEX_UPPER[c and 0x0F])
                }
            }
            return builder.toString()
        }

        private const val HEX_UPPER = "0123456789ABCDEF"

        private fun formatUtc(pattern: String, date: Date): String =
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(date)

        fun hmac(key: ByteArray, data: String): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data.toByteArray(Charsets.UTF_8))
        }

        fun sha256Hex(data: ByteArray): String =
            hex(MessageDigest.getInstance("SHA-256").digest(data))

        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return hex(digest.digest())
        }

        fun hex(bytes: ByteArray): String {
            val builder = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                builder.append("0123456789abcdef"[v shr 4])
                builder.append("0123456789abcdef"[v and 0x0F])
            }
            return builder.toString()
        }
    }
}

/** Nomes de arquivos locais e chaves na nuvem. */
object DvrKeys {
    const val ROOT = "dvr/"
    const val MOTION_SUFFIX = "_mov"
    /** Clipe gravado durante uma falta de energia (vem antes do "_mov"). */
    const val OUTAGE_TAG = "_queda"

    fun isMotion(key: String): Boolean = stamp(key).endsWith(MOTION_SUFFIX)

    fun isOutage(key: String): Boolean = stamp(key).contains(OUTAGE_TAG)

    private fun stampFormat() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    fun localName(slug: String, date: Date, suffix: Int = 0): String =
        "${slug}__${stampFormat().format(date)}" +
            (if (suffix > 0) "-$suffix" else "") + ".mp4"

    /** Garagem__20261124-051800.mp4 -> dvr/Garagem/2026-11-24/20261124-051800.mp4 */
    fun keyForLocalName(name: String): String? {
        val base = name.removeSuffix(".mp4")
        val index = base.lastIndexOf("__")
        if (index <= 0) return null
        val slug = base.substring(0, index)
        val stamp = base.substring(index + 2)
        if (stamp.length < 15 || stamp[8] != '-') return null
        return "$ROOT$slug/${dayFromStamp(stamp)}/$stamp.mp4"
    }

    fun dayFromStamp(stamp: String): String =
        "${stamp.substring(0, 4)}-${stamp.substring(4, 6)}-${stamp.substring(6, 8)}"

    fun stamp(key: String): String =
        key.substringAfterLast('/').removeSuffix(".mp4")

    fun timeLabel(key: String): String {
        val s = stamp(key)
        return if (s.length >= 15) {
            "${s.substring(9, 11)}:${s.substring(11, 13)}:${s.substring(13, 15)}"
        } else {
            s
        }
    }

    fun hour(key: String): Int =
        stamp(key).let { if (it.length >= 11) it.substring(9, 11).toIntOrNull() ?: 0 else 0 }

    fun dayPrefix(slug: String, day: String): String = "$ROOT$slug/$day/"
}
