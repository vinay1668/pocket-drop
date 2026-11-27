package org.pocketdrop.app

import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

private val TOKEN = Regex("[A-Za-z0-9_-]{43}")
private val PIN = Regex("[0-9a-f]{64}")
private val ID = Regex("[0-9a-f]{32}")
private val IPV4 = Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
internal const val MAX_TEXT = Long.MAX_VALUE
internal const val MAX_FILE = 512 * 1024 * 1024L

internal data class Pairing(val host: String, val port: Int, val pin: String, val token: String) {
    fun json() = JSONObject().put("host", host).put("port", port).put("pin", pin).put("token", token)

    companion object {
        fun parse(code: String): Pairing {
            val uri = Uri.parse(code.trim())
            require(uri.scheme == "pocketdrop" && uri.authority == "pair") { "Use a Pocket Drop pairing code." }
            return check(uri.getQueryParameter("host").orEmpty(), uri.getQueryParameter("port")?.toIntOrNull() ?: 0,
                uri.getQueryParameter("pin").orEmpty(), uri.getQueryParameter("code").orEmpty())
        }
        fun saved(json: String): Pairing {
            val value = JSONObject(json)
            return check(value.getString("host"), value.getInt("port"), value.getString("pin"), value.getString("token"))
        }
        private fun check(host: String, port: Int, pin: String, token: String): Pairing {
            require(IPV4.matches(host) && host.split('.').all { it.toInt() in 0..255 }) { "The LAN address is invalid." }
            val address = InetAddress.getByName(host)
            require(address.isSiteLocalAddress || address.isLinkLocalAddress) { "Use a computer on your local Wi-Fi." }
            require(port in 1..65535 && PIN.matches(pin) && TOKEN.matches(token)) { "The pairing code is incomplete." }
            return Pairing(host, port, pin, token)
        }
    }
}

internal data class DropItem(val id: String, val name: String, val mime: String,
                             val size: Long, val kind: String, val digest: String) {
    fun json() = JSONObject().put("id", id).put("name", name).put("mime", mime)
        .put("size", size).put("kind", kind).put("sha256", digest)

    companion object {
        fun parse(value: JSONObject): DropItem {
            val kind = value.getString("kind")
            val id = value.getString("id")
            val digest = value.getString("sha256")
            val size = value.getLong("size")
            require(kind == "file" || kind == "text")
            require(ID.matches(id) && PIN.matches(digest) && size in 0..(if (kind == "text") MAX_TEXT else MAX_FILE))
            return DropItem(id, value.getString("name"), value.getString("mime"), size, kind, digest)
        }
    }
}

internal class Transport(private val pair: Pairing) {
    private fun matches(certificate: X509Certificate): Boolean =
        MessageDigest.isEqual(sha256(certificate.encoded).toByteArray(), pair.pin.toByteArray())

    private val tls = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates are not supported.")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("Missing computer certificate.")
                if (!matches(leaf)) throw CertificateException("The computer certificate changed. Pair again.")
                leaf.checkValidity()
            }
        }), SecureRandom())
    }

    private fun open(path: String, method: String): HttpsURLConnection {
        val socket = URL("https://${pair.host}:${pair.port}/v1/$path")
            .openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        socket.sslSocketFactory = tls.socketFactory
        // The QR binds this exact certificate to this LAN endpoint.
        socket.hostnameVerifier = javax.net.ssl.HostnameVerifier { host, session ->
            host == pair.host && (session.peerCertificates.firstOrNull() as? X509Certificate)?.let(::matches) == true
        }
        socket.connectTimeout = 5500
        socket.readTimeout = 20000
        socket.instanceFollowRedirects = false
        socket.requestMethod = method
        socket.setRequestProperty("Authorization", "Bearer ${pair.token}")
        return socket
    }

    fun pair(): Pairing = call("pair", "POST", prepare = {
        setRequestProperty("X-Device", encode(Build.MODEL))
        doOutput = true
        setFixedLengthStreamingMode(0)
        outputStream.close()
    }) { socket ->
        val token = reply(socket).getString("token")
        require(TOKEN.matches(token)) { "The computer returned an invalid pairing token." }
        pair.copy(token = token)
    }

    fun list(): List<DropItem> = call("items", "GET") { socket ->
        val array = reply(socket).getJSONArray("items")
        (0 until array.length()).map { DropItem.parse(array.getJSONObject(it)) }
    }

    fun devices(): List<Pair<String, String>> = call("devices", "GET") { socket ->
        val values = reply(socket).getJSONArray("devices")
        (0 until values.length()).map {
            val value = values.getJSONObject(it)
            val id = value.getString("id")
            require(ID.matches(id))
            id to value.getString("label")
        }
    }

    fun upload(file: File, name: String, kind: String, digest: String, recipient: String = ""): String =
        call("upload", "POST", prepare = {
            setRequestProperty("X-Kind", kind)
            setRequestProperty("X-Name", encode(name))
            setRequestProperty("X-SHA256", digest)
            if (recipient.isNotEmpty()) setRequestProperty("X-Recipient", recipient)
            doOutput = true
            setFixedLengthStreamingMode(file.length())
            outputStream.use { out -> file.inputStream().use { it.copyTo(out, 128 * 1024) } }
        }) { reply(it).getString("saved") }

    fun download(item: DropItem, output: OutputStream) {
        call("items/${item.id}", "GET") { socket ->
            checkStatus(socket)
            val actual = socket.inputStream.use { streamTo(it, output, item.size, item.size) }
            check(actual == item.digest) { "The checksum didn’t match. The transfer is still available." }
        }
    }

    fun acknowledge(item: DropItem) {
        call("items/${item.id}", "DELETE") { reply(it) }
    }

    private fun <T> call(path: String, method: String, prepare: HttpsURLConnection.() -> Unit = {},
                         consume: (HttpsURLConnection) -> T): T {
        val socket = open(path, method)
        try {
            socket.prepare()
            return consume(socket)
        } finally {
            socket.disconnect()
        }
    }

    private fun checkStatus(socket: HttpsURLConnection) {
        val code = socket.responseCode
        if (code !in 200..299) {
            val message = runCatching { socket.errorStream.use {
                JSONObject(it?.bufferedReader()?.readText().orEmpty()).getString("error")
            } }.getOrNull()
            error(message ?: "Ubuntu returned HTTP $code.")
        }
    }

    private fun reply(socket: HttpsURLConnection): JSONObject {
        checkStatus(socket)
        return JSONObject(socket.inputStream.use { it.bufferedReader().readText() })
    }
}

private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
internal fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
internal fun fileDigest(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().hex()
}
private fun ByteArray.hex(): String {
    val digits = "0123456789abcdef"
    return buildString(size * 2) {
        for (byte in this@hex) {
            val value = byte.toInt() and 255
            append(digits[value shr 4])
            append(digits[value and 15])
        }
    }
}

internal fun streamTo(input: InputStream, output: OutputStream, limit: Long, expected: Long? = null): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    var total = 0L
    while (true) {
        val size = input.read(buffer)
        if (size < 0) break
        total += size
        check(total <= limit) { "This transfer is larger than allowed." }
        output.write(buffer, 0, size)
        digest.update(buffer, 0, size)
    }
    check(expected == null || total == expected) { "The transfer ended early." }
    return digest.digest().hex()
}
