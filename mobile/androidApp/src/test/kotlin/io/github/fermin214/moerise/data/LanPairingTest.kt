package io.github.fermin214.moerise.data

import io.github.fermin214.moerise.domain.SessionIdentity
import io.github.fermin214.moerise.domain.SessionUser
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import okhttp3.Request
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LanPairingTest {
    private val fingerprint = "f".repeat(64)
    private val token = "a".repeat(43)

    @Test fun linkRequiresPrivateAddressesAndACompleteTrustAnchor() {
        val link = "moerise-pair://v1?hosts=192.168.1.10%2C10.0.0.2&port=8788&fp=$fingerprint&token=$token"
        val parsed = LanPairingLink.parse(link)
        assertEquals(listOf("192.168.1.10", "10.0.0.2"), parsed.hosts)
        assertEquals("https://192.168.1.10:8788", parsed.origin(parsed.hosts.first()))
        for (invalid in listOf(link.replace("192.168.1.10", "8.8.8.8"), link.replace("8788", "65536"),
            "$link&token=$token", link.replace("moerise-pair://", "https://"), link.replace("&fp=$fingerprint", ""))) {
            assertFailsWith<IllegalArgumentException> { LanPairingLink.parse(invalid) }
        }
    }

    @Test fun pinnedAuthorityValidatesTheCompleteCertificateChain() {
        val chain = checkNotNull(javaClass.getResourceAsStream("/lan-chain.pem")).use { pem ->
            CertificateFactory.getInstance("X.509").generateCertificates(pem).map { it as X509Certificate }.toTypedArray()
        }
        val anchor = chain.last().encoded
        val pin = MessageDigest.getInstance("SHA-256").digest(anchor).joinToString("") { "%02x".format(it) }
        val authority = Base64.getEncoder().encodeToString(anchor)
        val manager = LanTrustManager(pin)
        manager.checkServerTrusted(chain, "ECDHE_ECDSA")
        assertEquals(authority, manager.verifiedAuthority())
        LanTrustManager(pin, authority).checkServerTrusted(chain, "ECDHE_ECDSA")
        assertFailsWith<CertificateException> { manager.checkServerTrusted(arrayOf(chain.first()), "ECDHE_ECDSA") }
        assertFailsWith<CertificateException> { LanTrustManager(fingerprint).checkServerTrusted(chain, "ECDHE_ECDSA") }
        assertFailsWith<CertificateException> { manager.checkServerTrusted(arrayOf(chain.last(), chain.last()), "ECDHE_ECDSA") }
        val client = buildOkHttpClient("https://192.168.1.10:8788", manager)
        val request = Request.Builder().url("https://notes.example.org/health/live").build()
        assertEquals("LAN origin changed", assertFailsWith<IOException> { client.newCall(request).execute() }.message)
    }

    @Test fun exchangeUsesTheSameOriginAndRetainsOnlyASecureCookie() = runTest {
        val origin = "https://192.168.1.10:8788"
        val temporary = PairingSecrets()
        val expected = identity()
        val engine = MockEngine { request ->
            assertEquals("/api/app/v1/pairing/exchange", request.url.encodedPath)
            assertEquals(origin, request.headers[HttpHeaders.Origin])
            respond(CoreJson.encodeToString(expected), headers = headersOf(HttpHeaders.SetCookie,
                "__Host-moerise_session=paired-value; Path=/; Max-Age=86400; Secure; HttpOnly"))
        }
        CoreClient(origin, SessionCookies(origin, temporary), engine).use { client ->
            assertEquals(expected, client.exchangePairing(token))
        }
        assertNotNull(temporary.read(sessionCookieKey(origin)))
    }

    @Test fun aNewAddressAndConfirmedCertificateReuseTheSameAccountPartition() = runTest {
        val store = PairingSecretsMap()
        val repository = ConnectionRepository(store)
        val first = "https://192.168.1.10:8788"
        val next = "https://192.168.1.11:8788"
        val identity = identity()
        val paired = repository.selectPaired(first, identity, LanTrust(fingerprint, "ca", listOf(first)), "first cookie", null)
        val updated = repository.selectPaired(next, identity, LanTrust(fingerprint, "ca", listOf(next)), "new cookie", paired)
        assertEquals(updated.accountKey, paired.accountKey)
        assertEquals(next, repository.selected()?.origin)
        assertEquals(listOf(next), repository.lanTrust(updated)?.candidateOrigins)
        assertNull(store.read(sessionCookieKey(first)))
        val rotated = pairedProfile(next, identity, "a".repeat(64), updated)
        assertEquals(updated.accountKey, rotated.accountKey)
        assertNotEquals(rotated.accountKey, pairedProfile(next, identity.copy(instanceId = "other"), fingerprint, updated).accountKey)
        assertNotEquals(rotated.accountKey, pairedProfile(next, identity.copy(user = SessionUser("users/2")), fingerprint, updated).accountKey)
        val rotatedPin = "a".repeat(64)
        repository.selectPaired(next, identity, LanTrust(rotatedPin, "rotated", listOf(next)), "rotation cookie", updated)
        repository.clear()
        val restored = ConnectionRepository(store)
        assertEquals(updated.accountKey, restored.pairProfile(next, identity, rotatedPin, null).accountKey)
        restored.forgetLANPartition(updated.accountKey)
        assertNotEquals(updated.accountKey, restored.pairProfile(next, identity, rotatedPin, null).accountKey)
        repository.clear()
        assertNull(repository.selected())
    }

    private fun identity() = SessionIdentity("test-instance", SessionUser("users/1", "Owner"), "UTC", "2030-01-01T00:00:00Z", "csrf")
}

private class PairingSecretsMap : SecretStore {
    private val values = mutableMapOf<String, String>()
    override suspend fun read(key: String): String? = values[key]
    override suspend fun write(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}
