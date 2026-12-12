package io.github.fermin214.moerise.data

import kotlinx.serialization.Serializable
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.cert.CertPathValidator
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class LanPairingLink(val hosts: List<String>, val port: Int, val fingerprint: String, val token: String) {
    fun origin(host: String) = "https://$host" + if (port == 443) "" else ":$port"

    companion object {
        fun parse(input: String): LanPairingLink {
            val raw = input.trim()
            fun invalid(): Nothing = throw IllegalArgumentException("INVALID_PAIRING_LINK")
            if (raw.length > 2048) invalid()
            val uri = runCatching { URI(raw) }.getOrElse { invalid() }
            if (uri.scheme != "moerise-pair" || uri.rawAuthority != "v1" || uri.rawPath != "" || uri.rawFragment != null) invalid()
            val fields = mutableMapOf<String, String>()
            for (part in uri.rawQuery?.split('&') ?: invalid()) {
                val key = part.substringBefore('=')
                if (key !in setOf("hosts", "port", "fp", "token") || key in fields || '=' !in part) invalid()
                fields[key] = runCatching { URLDecoder.decode(part.substringAfter('='), "UTF-8") }.getOrElse { invalid() }
            }
            val hosts = fields["hosts"]?.split(',')?.distinct() ?: invalid()
            if (hosts.size !in 1..4 || hosts.any { !privateIPv4(it) }) invalid()
            val port = fields["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: invalid()
            val fingerprint = fields["fp"]?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: invalid()
            val token = fields["token"]?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{43}")) } ?: invalid()
            return LanPairingLink(hosts, port, fingerprint, token)
        }

        private fun privateIPv4(host: String): Boolean {
            val octets = host.split('.')
            if (octets.size != 4 || octets.any { !it.matches(Regex("0|[1-9][0-9]{0,2}")) }) return false
            val numbers = octets.map(String::toInt)
            if (numbers.any { it > 255 }) return false
            val (first, second) = numbers
            return first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168 || first == 100 && second in 64..127
        }
    }
}

@Serializable
internal data class LanTrust(val fingerprint: String, val caDer: String, val candidateOrigins: List<String>) {
    fun verifier() = LanTrustManager(fingerprint, caDer)
}

internal class LanTrustManager(private val fingerprint: String, private val savedCA: String? = null) : X509TrustManager {
    @Volatile private var authority: String? = null

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
        throw CertificateException("Client certificates are unsupported")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        if (chain.size != 2 || authType.isBlank()) throw CertificateException("Moerise certificate chain is incomplete")
        val leaf = chain[0]
        val ca = chain[1]
        val encoded = Base64.getEncoder().encodeToString(ca.encoded)
        val actual = MessageDigest.getInstance("SHA-256").digest(ca.encoded).joinToString("") { "%02x".format(it) }
        if (actual != fingerprint || savedCA != null && encoded != savedCA || ca.basicConstraints != 0 ||
            ca.keyUsage?.getOrNull(5) != true || ca.subjectX500Principal != ca.issuerX500Principal ||
            leaf.basicConstraints >= 0 || leaf.extendedKeyUsage?.contains("1.3.6.1.5.5.7.3.1") != true ||
            leaf.keyUsage?.getOrNull(0) != true) throw CertificateException("Moerise certificate identity is invalid")
        try {
            ca.checkValidity()
            ca.verify(ca.publicKey)
            val path = CertificateFactory.getInstance("X.509").generateCertPath(listOf(leaf))
            val parameters = PKIXParameters(setOf(TrustAnchor(ca, null))).apply { isRevocationEnabled = false }
            CertPathValidator.getInstance("PKIX").validate(path, parameters)
        } catch (error: java.security.GeneralSecurityException) {
            throw CertificateException("Moerise certificate chain is invalid", error)
        }
        authority = encoded
    }

    fun verifiedAuthority(): String = checkNotNull(authority) { "LAN_CERTIFICATE_REJECTED" }
}

internal suspend fun probeLan(
    origins: List<String>, fingerprint: String, caDer: String? = null,
): Pair<String, LanTrust> = withContext(Dispatchers.IO) {
    for (origin in origins) {
        val verifier = LanTrustManager(fingerprint, caDer)
        val http = buildOkHttpClient(origin, verifier).newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
        val ready = try {
            http.newCall(Request.Builder().url("$origin/health/live").build()).execute().use { it.isSuccessful }
        } catch (error: IOException) {
            false
        } finally {
            http.connectionPool.evictAll()
        }
        if (ready) return@withContext origin to LanTrust(fingerprint, verifier.verifiedAuthority(), origins)
    }
    throw IllegalArgumentException("LAN_CONNECTION_FAILED")
}

internal class PairingSecrets : SecretStore {
    private var cookie: String? = null
    override suspend fun read(key: String): String? = cookie
    override suspend fun write(key: String, value: String?) { cookie = value }
}
