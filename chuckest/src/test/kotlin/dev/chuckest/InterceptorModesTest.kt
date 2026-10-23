package dev.chuckest

import android.content.ContextWrapper
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.internal.model.Transaction
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * integration tests (T-F002, T-F005, T-F006): the interceptor runs as an
 * application and network interceptor against a real [MockWebServer] —
 * success, redirect, cache hit, TLS handshake, transport error and skip
 * behavior. Runs on the JVM (OkHttp + MockWebServer); storage dispatch fails
 * on JVM stubs and is contained by design (F002/F012 invariant), so these
 * tests assert the caller- and server-observable behavior plus the recorded
 * metadata hook ([dev.chuckest.internal.capture.MetadataRecorder.lastBuiltTransaction]).
 */
class InterceptorModesTest {

    private val context = ContextWrapper(null)
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(path: String) = server.url(path)

    private fun client(
        interceptor: Interceptor,
        mode: Mode = Mode.APPLICATION,
        cache: Cache? = null,
    ): OkHttpClient =
        OkHttpClient.Builder()
            .apply {
                when (mode) {
                    Mode.APPLICATION -> addInterceptor(interceptor)
                    Mode.NETWORK -> addNetworkInterceptor(interceptor)
                }
                if (cache != null) cache(cache)
            }
            .build()

    private enum class Mode { APPLICATION, NETWORK }

    // --- F002: both modes pass the response through unchanged ---

    @Test
    fun applicationModeSuccessReturnsCallerResponseUnchanged() {
        server.enqueue(
            MockResponse().setBody("hello world")
                .addHeader("Content-Type", "text/plain")
                .addHeader("X-Server-Header", "yes")
        )
        val interceptor = ChuckestInterceptor(context)
        val client = client(interceptor, Mode.APPLICATION)

        val response = client.newCall(Request.Builder().url(url("/payload")).build()).execute()

        assertEquals(200, response.code)
        assertEquals("hello world", response.body!!.string())
        assertEquals("yes", response.header("X-Server-Header"))
        assertEquals("text/plain", response.header("Content-Type"))
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        assertEquals(200, tx!!.responseCode)
        assertEquals("/payload", tx.path)
    }

    @Test
    fun networkModeSuccessReturnsCallerResponseUnchanged() {
        server.enqueue(MockResponse().setBody("wire bytes"))
        val interceptor = ChuckestInterceptor(context)
        val client = client(interceptor, Mode.NETWORK)

        val response = client.newCall(Request.Builder().url(url("/wire")).build()).execute()

        assertEquals(200, response.code)
        assertEquals("wire bytes", response.body!!.string())
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        assertEquals(200, tx!!.responseCode)
    }

    @Test
    fun bothModesRecordOneCapturePerRequest() {
        server.enqueue(MockResponse().setBody("a"))
        server.enqueue(MockResponse().setBody("b"))
        val appInterceptor = ChuckestInterceptor(context)
        val netInterceptor = ChuckestInterceptor(context)
        val appClient = client(appInterceptor, Mode.APPLICATION)
        val netClient = client(netInterceptor, Mode.NETWORK)

        val a = appClient.newCall(Request.Builder().url(url("/a")).build()).execute()
        assertEquals(200, a.code)
        a.body!!.string()
        assertEquals(2, appInterceptor.metadataRecorder.eventCount.toInt())
        val b = netClient.newCall(Request.Builder().url(url("/b")).build()).execute()
        assertEquals(200, b.code)
        b.body!!.string()
        assertEquals(2, netInterceptor.metadataRecorder.eventCount.toInt())
    }

    // --- F002: redirect is observed per chain position ---

    @Test
    fun applicationModeRedirectReturnsFinalResponseWithSingleCapture() {
        server.enqueue(
            MockResponse().setResponseCode(302).setHeader("Location", "/final")
        )
        server.enqueue(MockResponse().setBody("final body"))
        val interceptor = ChuckestInterceptor(context)
        val client = client(interceptor, Mode.APPLICATION)

        val response = client.newCall(Request.Builder().url(url("/start")).build()).execute()

        assertEquals(200, response.code)
        assertEquals("final body", response.body!!.string())
        assertEquals(url("/final"), response.request.url)
        // One capture: the application interceptor sees a single logical call.
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        // The server handled both attempts.
        assertEquals(2, server.requestCount)
    }

    @Test
    fun networkModeRedirectIsObservedOncePerAttempt() {
        server.enqueue(
            MockResponse().setResponseCode(302).setHeader("Location", "/final")
        )
        server.enqueue(MockResponse().setBody("final body"))
        val interceptor = ChuckestInterceptor(context)
        val client = client(interceptor, Mode.NETWORK)

        val response = client.newCall(Request.Builder().url(url("/start")).build()).execute()

        assertEquals(200, response.code)
        assertEquals("final body", response.body!!.string())
        // The network interceptor sees each wire attempt: two captures.
        assertEquals(4, interceptor.metadataRecorder.eventCount.toInt())
        assertEquals(2, server.requestCount)
    }

    // --- F002: cache hit is observed per chain position ---

    @Test
    fun cacheHitIsCapturedInApplicationModeAndSkippedInNetworkMode() {
        fun cacheable() = MockResponse().setBody("cached").addHeader("Cache-Control", "max-age=3600")
        server.enqueue(cacheable())

        // Shared cache: OkHttp only persists an entry after the body is fully
        // consumed, so both clients must fully read the response and share one
        // cache instance for the "single wire request" assertion to hold.
        val sharedCache = Cache(tempCacheDir(), 5L * 1024 * 1024)
        val appInterceptor = ChuckestInterceptor(context)
        val appClient = client(appInterceptor, Mode.APPLICATION, sharedCache)
        val first = appClient.newCall(Request.Builder().url(url("/c")).build()).execute()
        assertEquals(200, first.code)
        assertEquals("cached", first.body!!.string())
        assertEquals(2, appInterceptor.metadataRecorder.eventCount.toInt())
        // Second identical request is served from the cache; the application
        // interceptor still observes it (OkHttp cache sits below app interceptors).
        // Consume the body so the terminal response event (deferred to body
        // EOF/close by the tee) fires for the second request as well.
        val cachedHit = appClient.newCall(Request.Builder().url(url("/c")).build()).execute()
        assertEquals(200, cachedHit.code)
        cachedHit.body!!.string()
        assertEquals(4, appInterceptor.metadataRecorder.eventCount.toInt())

        val netInterceptor = ChuckestInterceptor(context)
        val netClient = client(netInterceptor, Mode.NETWORK, sharedCache)
        // Cache hit: no network attempt, so the network interceptor is not
        // invoked at all — the exchange is served entirely from the shared cache.
        val netFirst = netClient.newCall(Request.Builder().url(url("/c")).build()).execute()
        assertEquals(200, netFirst.code)
        assertEquals("cached", netFirst.body!!.string())
        assertEquals(0, netInterceptor.metadataRecorder.eventCount.toInt())
        // Repeated cache hit: still no network interceptor invocation.
        assertEquals(200, netClient.newCall(Request.Builder().url(url("/c")).build()).execute().code)
        assertEquals(0, netInterceptor.metadataRecorder.eventCount.toInt())

        // Both clients: exactly one wire request total.
        assertEquals(1, server.requestCount)
    }

    // --- F002: transport errors propagate unchanged ---

    @Test
    fun networkIOExceptionIsRethrownUnchangedAndErrorIsRecorded() {
        // A port that is not listening: the transport fails with a ConnectException.
        val deadSocket = java.net.ServerSocket(0)
        val deadPort = deadSocket.localPort
        deadSocket.close()

        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .connectTimeout(2, TimeUnit.SECONDS)
            .build()

        val failure = runCatching {
            client.newCall(Request.Builder().url("http://127.0.0.1:$deadPort/").build()).execute()
        }.exceptionOrNull()

        assertNotNull("the transport IOException must propagate", failure)
        assertTrue("original transport error must propagate, was $failure", failure is IOException)
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        assertNotNull(tx!!.error)
        assertEquals(Transaction.Status.Failed, tx.status)
    }

    @Test
    fun plainClientAgainstTlsServerPropagatesTheOriginalTransportError() {
        server.useHttps(tlsServerSocketFactory(), false)
        server.enqueue(MockResponse().setBody("tls"))

        val interceptor = ChuckestInterceptor(context)
        val plainClient = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()

        val failure = runCatching {
            plainClient.newCall(Request.Builder().url("https://${server.hostName}:${server.port}/").build()).execute()
        }.exceptionOrNull()

        assertNotNull("the transport error must propagate", failure)
        assertTrue("TLS mismatch must surface as a transport error, was $failure", failure is IOException)
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        assertNotNull(interceptor.metadataRecorder.lastBuiltTransaction?.error)
    }

    // --- F005/F006: peer IP and TLS metadata ---

    @Test
    fun networkModeRecordsPeerIpFromTheLiveRoute() {
        server.enqueue(MockResponse().setBody("ip"))
        val interceptor = ChuckestInterceptor(context)
        val client = client(interceptor, Mode.NETWORK)

        // Consume the body so the terminal response event — where the peer
        // address is applied (F005) — is dispatched before the assertion.
        val response = client.newCall(Request.Builder().url(url("/ip")).build()).execute()
        response.body!!.string()

        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        // The loopback peer is either IPv4 or IPv6 depending on the JVM resolver.
        val ip = tx!!.hostIp
        assertNotNull("network mode must record the peer address", ip)
        assertTrue("unexpected peer address: $ip", ip in setOf("127.0.0.1", "0:0:0:0:0:0:0:1", "::1"))
    }

    @Test
    fun cacheHitHasNoPeerIpBecauseNoConnectionExists() {
        server.enqueue(MockResponse().setBody("x").addHeader("Cache-Control", "max-age=3600"))
        val interceptor = ChuckestInterceptor(context)
        val client = client(interceptor, Mode.APPLICATION, Cache(tempCacheDir(), 5L * 1024 * 1024))

        // The first call must fully consume the body so the entry is persisted;
        // the second call is then served from the cache without any connection.
        val first = client.newCall(Request.Builder().url(url("/ip")).build()).execute()
        assertEquals(200, first.code)
        assertEquals("x", first.body!!.string())
        val second = client.newCall(Request.Builder().url(url("/ip")).build()).execute()
        assertEquals(200, second.code)
        assertEquals("x", second.body!!.string())

        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        assertNull("cache hit must not fabricate a peer address", tx!!.hostIp)
    }

    @Test
    fun tlsFixtureRecordsHandshakeMetadata() {
        server.useHttps(tlsServerSocketFactory(), false)
        server.enqueue(MockResponse().setBody("secure"))

        val manager = trustAllManager()
        val interceptor = ChuckestInterceptor(context)
        val client = OkHttpClient.Builder()
            .addNetworkInterceptor(interceptor)
            .sslSocketFactory(trustFactory(manager), manager)
            .hostnameVerifier { _, _ -> true }
            .build()

        val response = client.newCall(Request.Builder().url("https://${server.hostName}:${server.port}/secure").build()).execute()
        assertEquals(200, response.code)
        assertEquals("secure", response.body!!.string())

        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        assertEquals("https", tx!!.scheme)
        assertTrue(tx.isSsl)
        assertNotNull("TLS fixture must record the negotiated version", tx.responseTlsVersion)
        assertNotNull("TLS fixture must record the negotiated cipher", tx.responseCipherSuite)
    }

    // --- F018/F019: skips leave no capture events ---

    @Test
    fun skippedPathLeavesNoCaptureAndReturnsTheResponse() {
        server.enqueue(MockResponse().setBody("skipped"))
        val interceptor = ChuckestInterceptor.Builder(context).skipPaths("/skip").build()
        val client = client(interceptor, Mode.APPLICATION)

        val response = client.newCall(Request.Builder().url(url("/skip")).build()).execute()

        assertEquals(200, response.code)
        assertEquals("skipped", response.body!!.string())
        assertEquals(0, interceptor.metadataRecorder.eventCount.toInt())
        assertNull(interceptor.metadataRecorder.lastBuiltTransaction)
    }

    @Test
    fun skippedDomainLeavesNoCaptureAndReturnsTheResponse() {
        server.enqueue(MockResponse().setBody("dom-skipped"))
        val interceptor = ChuckestInterceptor.Builder(context).skipDomains(server.hostName).build()
        val client = client(interceptor, Mode.APPLICATION)

        val response = client.newCall(Request.Builder().url(url("/x")).build()).execute()

        assertEquals(200, response.code)
        assertEquals(0, interceptor.metadataRecorder.eventCount.toInt())
    }

    // --- F017: redaction never mutates the wire headers ---

    @Test
    fun redactionDoesNotMutateTheHeadersSentOverTheWire() {
        server.enqueue(MockResponse().setBody("ok"))
        val interceptor = ChuckestInterceptor.Builder(context).redactHeaders("Authorization").build()
        val client = client(interceptor, Mode.APPLICATION)

        val response = client.newCall(
            Request.Builder()
                .url(url("/auth"))
                .header("Authorization", "Bearer secret-token")
                .build()
        ).execute()
        assertEquals(200, response.code)

        val wireRequest = server.takeRequest()
        assertEquals("Bearer secret-token", wireRequest.getHeader("Authorization"))

        // The persisted copy is redacted.
        val tx = interceptor.metadataRecorder.lastBuiltTransaction
        assertNotNull(tx)
        val persisted = tx!!.requestHeaders!!
        val auth = persisted.first { it.first.equals("Authorization", ignoreCase = true) }
        assertEquals("**", auth.second)
    }

    // --- F002/F012: capture failure never breaks the caller transfer ---

    @Test
    fun captureFailureNeverBlocksTheCallerTransfer() {
        // On the JVM the storage dispatch fails (no SQLite in the stubs); the
        // whole exchange must still complete with the caller's bytes intact.
        server.enqueue(MockResponse().setBody("bytes"))
        val interceptor = ChuckestInterceptor(context)
        val client = client(interceptor, Mode.APPLICATION)

        val response = client.newCall(Request.Builder().url(url("/fail-contained")).build()).execute()

        assertEquals(200, response.code)
        assertEquals("bytes", response.body!!.string())
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        assertTrue("JVM storage failures must be counted and contained", interceptor.metadataRecorder.captureFailureCount > 0)
    }

    // --- TLS fixtures ---

    private fun tlsServerSocketFactory(): SSLSocketFactory {
        val keyStore = java.security.KeyStore.getInstance("PKCS12")
        keyStore.load(javaClass.getResourceAsStream("/test-keystore.p12"), "password".toCharArray())
        val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keyManagerFactory.init(keyStore, "password".toCharArray())
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(keyManagerFactory.keyManagers, null, null)
        return sslContext.socketFactory
    }

    private fun trustAllManager(): X509TrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private fun trustFactory(manager: X509TrustManager): SSLSocketFactory {
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(manager), null)
        return sslContext.socketFactory
    }

    /** OkHttp's Cache requires a directory; a temp file breaks it silently. */
    private fun tempCacheDir(): File {
        val dir = java.nio.file.Files.createTempDirectory("chuckest-cache").toFile()
        dir.deleteOnExit()
        return dir
    }

    // --- Fake chain: exactly-one-proceed and error-propagation semantics ---

    @Test
    fun interceptProceedsExactlyOnceWithTheUnmodifiedRequest() {
        val request = Request.Builder().url("https://example.invalid/fake").build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("ok".toResponseBody())
            .build()
        val chain = FakeChain(request, response)

        val interceptor = ChuckestInterceptor(context)
        val result = interceptor.intercept(chain)

        // wraps the body source for capture (F009/F010), so the returned
        // response is a distinct object with identical observable content
        // (F002). Consuming the body also fires the terminal response event.
        assertEquals(response.code, result.code)
        assertEquals(response.message, result.message)
        assertEquals(response.protocol, result.protocol)
        assertEquals("ok", result.body!!.string())
        assertEquals(1, chain.proceedCount)
        assertSame(request, chain.seenRequest)
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
    }

    @Test
    fun interceptRethrowsTheOriginalIOException() {
        val request = Request.Builder().url("https://example.invalid/fake").build()
        val chain = FakeChain(request, null, error = IOException("original network failure"))

        val interceptor = ChuckestInterceptor(context)
        val thrown: Throwable? = try {
            interceptor.intercept(chain)
            null
        } catch (t: Throwable) {
            t
        }

        assertTrue("the original IOException must be rethrown", thrown is IOException)
        assertEquals("original network failure", (thrown as IOException).message)
        assertEquals(1, chain.proceedCount)
        // Request event + terminal error event.
        assertEquals(2, interceptor.metadataRecorder.eventCount.toInt())
        assertNotNull(interceptor.metadataRecorder.lastBuiltTransaction?.error)
    }

    private class FakeChain(
        private val request: Request,
        private val response: Response?,
        private val error: IOException? = null,
    ) : Interceptor.Chain {
        var proceedCount = 0
        var seenRequest: Request? = null

        override fun proceed(request: Request): Response {
            proceedCount++
            seenRequest = request
            error?.let { throw it }
            return response!!
        }

        override fun request(): Request = request
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException("not used by the interceptor")
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }
}
