package io.github.fermin214.moerise.data

import android.util.Log
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

fun epochMillis(): Long = System.currentTimeMillis()

internal class StateRequestNotSent(cause: Exception? = null) : IOException("State request not sent", cause)

private class StateRequestTransmission(var started: Boolean = false)

internal fun buildOkHttpClient(origin: String, verifier: LanTrustManager): OkHttpClient {
    val target = io.ktor.http.Url(origin)
    val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(verifier), null) }
    return OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY).sslSocketFactory(context.socketFactory, verifier)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .addInterceptor { chain ->
            val url = chain.request().url
            if (!url.isHttps || url.host != target.host || url.port != target.port) throw IOException("LAN origin changed")
            chain.proceed(chain.request())
        }.build()
}

fun platformHttpEngine(): HttpClientEngine = platformHttpEngine(OkHttpClient())

internal fun platformHttpEngine(http: OkHttpClient): HttpClientEngine = OkHttp.create {
    preconfigured = http
    config {
        followRedirects(false)
        followSslRedirects(false)
        retryOnConnectionFailure(false)
        callTimeout(0, TimeUnit.MILLISECONDS)
        connectTimeout(10, TimeUnit.SECONDS)
        readTimeout(135, TimeUnit.SECONDS)
        writeTimeout(135, TimeUnit.SECONDS)
        addInterceptor { chain ->
            val request = chain.request()
            if (request.method != "PATCH" || !request.url.encodedPath.startsWith("/api/app/v1/notes/")) {
                chain.proceed(request)
            } else {
                val transmission = StateRequestTransmission()
                try {
                    chain.proceed(request.newBuilder().tag(StateRequestTransmission::class.java, transmission).build())
                } catch (error: IOException) {
                    if (!transmission.started) throw StateRequestNotSent(error)
                    throw error
                }
            }
        }
        addNetworkInterceptor { chain ->
            val request = chain.request()
            request.tag(StateRequestTransmission::class.java)?.started = true
            chain.proceed(request)
        }
    }
}

internal suspend fun discardIdleHttpConnections(engine: HttpClientEngine) {
    withContext(Dispatchers.IO) {
        closeIdleHttpConnections(engine)
    }
}

internal fun closeIdleHttpConnections(engine: HttpClientEngine) {
    (engine as? OkHttpEngine)?.config?.preconfigured?.connectionPool?.evictAll()
}

internal fun logClientFailure(operation: String, error: Exception) {
    val chain = generateSequence<Throwable>(error) { it.cause }.take(5).joinToString("->") { it.javaClass.simpleName }
    Log.w("MoeriseClient", "operation=$operation failure=$chain")
}

fun newLocalId(): String = java.util.UUID.randomUUID().toString()
