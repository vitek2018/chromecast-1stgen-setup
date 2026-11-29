package com.example.ccsetup

import android.net.Network
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Client for the local "/setup" HTTP API that unconfigured Chromecasts expose
 * on their own setup hotspot (the protocol the original desktop Chromecast
 * setup app and early Android app used).
 *
 *  - Device IP on its hotspot: 192.168.255.249
 *  - 1st-gen firmware: plain HTTP on port 8008, no auth needed in setup mode
 *  - Newer firmware: HTTPS on 8443 (self-signed cert); tried as a fallback
 *
 * Wi-Fi passwords are sent as `enc_passwd` = base64( RSA/PKCS#1 v1.5 encrypt(
 * password ) ) using the device's `public_key` from /setup/eureka_info.
 */
class CastSetupClient(
    private val host: String = DEFAULT_HOST,
    private val network: Network? = null,
    private val log: (String) -> Unit = {}
) {
    companion object {
        const val DEFAULT_HOST = "192.168.255.249"
        private const val TIMEOUT_MS = 8000
    }

    /** Which base URL worked; discovered on first request. */
    private var baseUrl: String? = null

    // ---------------------------------------------------------------- API

    fun eurekaInfo(): JSONObject {
        val body = get(
            "/setup/eureka_info?options=detail&params=" +
                "version,name,build_info,device_info,net,wifi,setup,settings,opt_in"
        )
        return JSONObject(body)
    }

    fun startScan() {
        post("/setup/scan_wifi", null)
    }

    fun scanResults(): List<WifiNet> {
        val arr = JSONArray(get("/setup/scan_results"))
        val out = ArrayList<WifiNet>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val ssid = o.optString("ssid")
            if (ssid.isEmpty()) continue
            out.add(
                WifiNet(
                    ssid = ssid,
                    bssid = o.optString("bssid", ""),
                    signal = o.optInt("signal_level", -100),
                    wpaAuth = o.optInt("wpa_auth", 7),
                    wpaCipher = o.optInt("wpa_cipher", 4)
                )
            )
        }
        // Strongest signal first, one entry per SSID
        return out.sortedByDescending { it.signal }.distinctBy { it.ssid }
    }

    fun setName(name: String, sendStats: Boolean) {
        val body = JSONObject()
            .put("name", name)
            .put(
                "opt_in", JSONObject()
                    .put("stats", sendStats)
                    .put("opencast", false)
                    .put("preview_channel", false)
            )
        post("/setup/set_eureka_info", body)
    }

    fun setTimezone(tz: String) {
        post("/setup/set_eureka_info", JSONObject().put("settings", JSONObject().put("timezone", tz)))
    }

    /**
     * Sends Wi-Fi credentials. [publicKeyB64] is the device public key from eureka_info.
     * For open networks pass an empty password.
     */
    fun connectWifi(net: WifiNet, password: String, publicKeyB64: String?) {
        val body = JSONObject()
            .put("ssid", net.ssid)
            .put("wpa_auth", net.wpaAuth)
            .put("wpa_cipher", net.wpaCipher)
        if (net.bssid.isNotEmpty()) body.put("bssid", net.bssid)
        if (net.signal > -100) body.put("signal_level", net.signal)
        if (password.isNotEmpty()) {
            require(!publicKeyB64.isNullOrBlank()) { "Device did not report a public_key; cannot encrypt password" }
            body.put("enc_passwd", encryptPassword(password, publicKeyB64))
        }
        post("/setup/connect_wifi", body)
    }

    fun saveWifi() {
        post("/setup/save_wifi", JSONObject().put("keep_hotspot_until_connected", true))
    }

    fun configuredNetworks(): String = get("/setup/configured_networks")

    fun reboot() {
        post("/setup/reboot", JSONObject().put("params", "now"))
    }

    fun factoryReset() {
        post("/setup/reboot", JSONObject().put("params", "fdr"))
    }

    /** Free-form request for the debug console. */
    fun raw(method: String, path: String, body: String?): String =
        if (method == "GET") get(path) else post(path, body?.takeIf { it.isNotBlank() }?.let { JSONObject(it) })

    // ---------------------------------------------------------------- crypto

    fun encryptPassword(password: String, publicKeyB64: String): String {
        val key = parsePublicKey(publicKeyB64)
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val enc = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(enc, Base64.NO_WRAP)
    }

    /** Accepts SubjectPublicKeyInfo (X.509) or raw PKCS#1 RSAPublicKey, base64 or PEM. */
    private fun parsePublicKey(text: String): PublicKey {
        val cleaned = text
            .replace(Regex("-----[A-Z ]+-----"), "")
            .replace(Regex("\\s"), "")
        val der = Base64.decode(cleaned, Base64.DEFAULT)
        // Chromecast sends PKCS#1 RSAPublicKey. Detect it and wrap it in an X.509
        // SubjectPublicKeyInfo so the standard (non-Keystore) provider accepts it.
        // A fresh KeyFactory is used per attempt: after one failed spec, Android's
        // KeyFactory can fall through to the AndroidKeyStore provider, which rejects it.
        val spki = if (isPkcs1(der)) {
            log("Public key is PKCS#1; wrapping as X.509")
            wrapPkcs1AsSpki(der)
        } else der
        return try {
            KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(spki))
        } catch (e: Exception) {
            val r = DerReader(der)
            r.expect(0x30); r.readLength()
            val n = r.readInteger()
            val exp = r.readInteger()
            KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, exp))
        }
    }

    /** PKCS#1 starts SEQUENCE{INTEGER...}; SPKI starts SEQUENCE{SEQUENCE{OID...}}. */
    private fun isPkcs1(der: ByteArray): Boolean {
        if (der.isEmpty() || der[0].toInt() != 0x30) return false
        var p = 1
        val l = der[p++].toInt() and 0xff
        if (l and 0x80 != 0) p += (l and 0x7f)
        return p < der.size && der[p].toInt() == 0x02
    }

    private fun wrapPkcs1AsSpki(pkcs1: ByteArray): ByteArray {
        val algId = byteArrayOf(
            0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(),
            0x0D, 0x01, 0x01, 0x01, 0x05, 0x00
        )
        val bitString = byteArrayOf(0x03) + derLen(pkcs1.size + 1) + byteArrayOf(0x00) + pkcs1
        val body = algId + bitString
        return byteArrayOf(0x30) + derLen(body.size) + body
    }

    private fun derLen(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
    }

    private class DerReader(private val b: ByteArray) {
        private var p = 0
        fun expect(tag: Int) {
            val t = b[p++].toInt() and 0xff
            require(t == tag) { "DER: expected tag $tag got $t" }
        }
        fun readLength(): Int {
            var len = b[p++].toInt() and 0xff
            if (len and 0x80 != 0) {
                val n = len and 0x7f
                len = 0
                repeat(n) { len = (len shl 8) or (b[p++].toInt() and 0xff) }
            }
            return len
        }
        fun readInteger(): BigInteger {
            expect(0x02)
            val len = readLength()
            val v = b.copyOfRange(p, p + len); p += len
            return BigInteger(1, v)
        }
    }

    // ---------------------------------------------------------------- HTTP

    private fun candidates(): List<String> =
        baseUrl?.let { listOf(it) } ?: listOf("http://$host:8008", "https://$host:8443")

    private fun get(path: String): String = request("GET", path, null)

    private fun post(path: String, body: JSONObject?): String = request("POST", path, body?.toString())

    private fun request(method: String, path: String, body: String?): String {
        var last: Exception? = null
        for (base in candidates()) {
            try {
                val res = doRequest(method, base + path, body)
                baseUrl = base
                return res
            } catch (e: HttpStatusException) {
                // Server answered: this base URL is the right one, the request just failed.
                baseUrl = base
                throw e
            } catch (e: Exception) {
                log("  $base unreachable: ${e.javaClass.simpleName}: ${e.message}")
                last = e
            }
        }
        throw last ?: IllegalStateException("No base URL")
    }

    private fun doRequest(method: String, url: String, body: String?): String {
        log("→ $method $url" + (body?.let { "  " + redact(it) } ?: ""))
        val u = URL(url)
        val conn = (network?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        if (conn is HttpsURLConnection) trustSelfSigned(conn)
        conn.requestMethod = method
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.setRequestProperty("Content-Type", "application/json")
        if (method == "POST") {
            conn.doOutput = true
            conn.outputStream.use { it.write((body ?: "").toByteArray()) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        log("← $code ${text.take(400)}")
        if (code !in 200..299) throw HttpStatusException(code, text)
        return text
    }

    /** The device uses a self-signed cert on 8443. Only applied to the setup host. */
    private fun trustSelfSigned(conn: HttpsURLConnection) {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(tm), SecureRandom())
        conn.sslSocketFactory = ctx.socketFactory
        conn.setHostnameVerifier { h, _ -> h == host }
    }

    private fun redact(s: String) = s.replace(Regex("\"enc_passwd\":\"[^\"]*\""), "\"enc_passwd\":\"…\"")

    class HttpStatusException(val code: Int, val body: String) : Exception("HTTP $code $body")
}

data class WifiNet(
    val ssid: String,
    val bssid: String,
    val signal: Int,
    val wpaAuth: Int,
    val wpaCipher: Int
) {
    val isOpen get() = wpaAuth <= 1
    override fun toString() = "$ssid  (${signal} dBm${if (isOpen) ", open" else ""})"
}

/** Recursively finds the first value for [key] anywhere in a JSON tree. */
fun JSONObject.findString(key: String): String? {
    if (has(key) && get(key) is String) return getString(key)
    for (k in keys()) {
        val v = get(k)
        if (v is JSONObject) v.findString(key)?.let { return it }
    }
    return null
}
