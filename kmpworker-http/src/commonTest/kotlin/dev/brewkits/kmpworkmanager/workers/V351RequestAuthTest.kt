package dev.brewkits.kmpworkmanager.workers

import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.workers.builtins.HttpDownloadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpSyncWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpUploadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpDownloadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpUploadWorker
import dev.brewkits.kmpworkmanager.workers.config.HmacSigningConfig
import dev.brewkits.kmpworkmanager.workers.config.HttpDownloadConfig
import dev.brewkits.kmpworkmanager.workers.config.HttpSyncConfig
import dev.brewkits.kmpworkmanager.workers.config.HttpUploadConfig
import dev.brewkits.kmpworkmanager.workers.config.ParallelHttpDownloadConfig
import dev.brewkits.kmpworkmanager.workers.config.ParallelHttpUploadConfig
import dev.brewkits.kmpworkmanager.workers.config.ParallelUploadFile
import dev.brewkits.kmpworkmanager.workers.config.TokenRefreshConfig
import dev.brewkits.kmpworkmanager.workers.utils.HttpWorkerJson
import dev.brewkits.kmpworkmanager.workers.utils.computeHmacSignature
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** HMAC signing and token refresh on the workers that gained them in 3.5.2 (the 3.5.1 work). */
class V351RequestAuthTest {

    private val signing = HmacSigningConfig(secretKey = "0123456789abcdef", signBody = false)
    private val refresh = TokenRefreshConfig(refreshUrl = "$BASE/refresh")
    private val stale = mapOf("Authorization" to "Bearer stale")

    private val fs = FileSystem.SYSTEM
    private val dir = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "v351-auth-${Random.nextLong().toULong()}"

    @BeforeTest
    fun createFiles() {
        fs.createDirectories(dir)
        listOf("a", "b", "c").forEach { name -> fs.write(dir / "$name.bin") { writeUtf8("payload-$name") } }
    }

    @AfterTest
    fun deleteFiles() = fs.deleteRecursively(dir)

    /** One server: `/refresh` hands out `fresh`; anything else needs it, then serves [BODY]. */
    private inner class Server(
        private val acceptedToken: String = "fresh",
        private val refreshStatus: HttpStatusCode = HttpStatusCode.OK,
        private val requireToken: Boolean = true
    ) {
        val refreshes = atomic(0)
        val accepted = atomic(emptyList<HttpRequestData>())
        val rejected = atomic(emptyList<HttpRequestData>())

        val client = HttpClient(MockEngine { handle(it) }) {
            install(HttpTimeout)
            expectSuccess = false
        }

        private suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
            if (request.url.encodedPath == "/refresh") {
                refreshes.incrementAndGet()
                delay(20) // let the other requests pile up behind the refresh
                return respond("""{"access_token":"fresh"}""", refreshStatus)
            }
            val auth = request.headers.getAll(HttpHeaders.Authorization)
            if (requireToken && auth != listOf("Bearer $acceptedToken")) {
                append(rejected, request)
                return respond("", HttpStatusCode.Unauthorized)
            }
            append(accepted, request)
            val length = HttpHeaders.ContentLength to listOf(BODY.length.toString())
            val ranges = HttpHeaders.AcceptRanges to listOf("bytes")
            if (request.method == HttpMethod.Head) return respond("", HttpStatusCode.OK, headersOf(length, ranges))
            val range = request.headers[HttpHeaders.Range]
                ?: return respond(BODY, HttpStatusCode.OK, headersOf(length))
            val (from, to) = range.removePrefix("bytes=").split("-").map { it.toInt() }
            return respond(BODY.substring(from, to + 1), HttpStatusCode.PartialContent)
        }

        private fun append(list: kotlinx.atomicfu.AtomicRef<List<HttpRequestData>>, request: HttpRequestData) {
            while (true) {
                val current = list.value
                if (list.compareAndSet(current, current + request)) return
            }
        }
    }

    private suspend inline fun <reified C> Worker.run(config: C): WorkerResult =
        doWork(HttpWorkerJson.encodeToString(config), WorkerEnvironment(null) { false })

    /** The signature a server would compute from what it received. */
    private fun assertSigned(request: HttpRequestData, config: HmacSigningConfig, body: String? = null) {
        val timestamp = assertNotNull(request.headers[config.timestampHeaderName], "no timestamp on ${request.method}")
        assertEquals(
            computeHmacSignature(request.method.value, request.url.toString(), body, timestamp, config),
            request.headers[config.headerName],
            "signature must verify for ${request.method.value}"
        )
    }

    // ---- token refresh --------------------------------------------------------------------

    @Test
    fun download_refreshesOnceAndSucceeds() = runTest {
        val server = Server()
        val result = HttpDownloadWorker(server.client, fs).run(
            HttpDownloadConfig("$BASE/f", "$dir/out", headers = stale, tokenRefresh = refresh)
        )
        assertIs<WorkerResult.Success>(result)
        assertEquals(1, server.refreshes.value)
        assertEquals(BODY, fs.read("$dir/out".toPath()) { readUtf8() })
    }

    @Test
    fun upload_refreshesOnceAndSucceeds() = runTest {
        val server = Server()
        val result = HttpUploadWorker(server.client, fs).run(
            HttpUploadConfig("$BASE/up", "$dir/a.bin", headers = stale, tokenRefresh = refresh)
        )
        assertIs<WorkerResult.Success>(result)
        assertEquals(1, server.refreshes.value)
    }

    @Test
    fun sync_refreshesOnceAndSucceeds() = runTest {
        val server = Server()
        val result = HttpSyncWorker(server.client).run(HttpSyncConfig("$BASE/s", headers = stale, tokenRefresh = refresh))
        assertIs<WorkerResult.Success>(result)
        assertEquals(1, server.refreshes.value)
    }

    /** The probe refreshes; every chunk then starts with the new token instead of failing first. */
    @Test
    fun parallelDownload_sharesOneRefreshBetweenProbeAndChunks() = runTest {
        val server = Server()
        val result = ParallelHttpDownloadWorker(server.client, fs).run(
            ParallelHttpDownloadConfig("$BASE/f", "$dir/out", numChunks = 4, headers = stale, tokenRefresh = refresh)
        )
        assertIs<WorkerResult.Success>(result)
        assertEquals(1, server.refreshes.value)
        assertEquals(1, server.rejected.value.size, "only the probe may be sent with the stale token")
        assertEquals(BODY, fs.read("$dir/out".toPath()) { readUtf8() })
    }

    /** Uploads have no probe, so all files hit 401 together — the case that needs the mutex. */
    @Test
    fun parallelUpload_concurrent401s_shareOneRefresh() = runTest {
        val server = Server()
        val result = ParallelHttpUploadWorker(server.client, fs).run(batch(maxConcurrent = 3))
        assertIs<WorkerResult.Success>(result)
        assertEquals(1, server.refreshes.value)
        assertEquals(3, server.accepted.value.size)
    }

    @Test
    fun parallelUpload_failedRefresh_isNotRepeatedPerFile() = runTest {
        val server = Server(refreshStatus = HttpStatusCode.BadRequest)
        val result = ParallelHttpUploadWorker(server.client, fs).run(batch(maxConcurrent = 1))
        assertIs<WorkerResult.Failure>(result)
        assertEquals(1, server.refreshes.value)
    }

    @Test
    fun parallelUpload_refreshedTokenAlsoRejected_isNotRefreshedAgain() = runTest {
        val server = Server(acceptedToken = "something-else")
        val result = ParallelHttpUploadWorker(server.client, fs).run(batch(maxConcurrent = 1))
        assertIs<WorkerResult.Failure>(result)
        assertEquals(1, server.refreshes.value)
    }

    @Test
    fun unsafeRefreshUrl_isRejectedByEveryWorkerBeforeAnyRequest() = runTest {
        val server = Server()
        val unsafe = TokenRefreshConfig(refreshUrl = "http://169.254.169.254/token")
        val results = listOf(
            HttpDownloadWorker(server.client, fs).run(HttpDownloadConfig("$BASE/f", "$dir/o", tokenRefresh = unsafe)),
            HttpUploadWorker(server.client, fs).run(HttpUploadConfig("$BASE/f", "$dir/a.bin", tokenRefresh = unsafe)),
            HttpSyncWorker(server.client).run(HttpSyncConfig("$BASE/f", tokenRefresh = unsafe)),
            ParallelHttpDownloadWorker(server.client, fs).run(
                ParallelHttpDownloadConfig("$BASE/f", "$dir/o", tokenRefresh = unsafe)
            ),
            ParallelHttpUploadWorker(server.client, fs).run(batch(1).copy(tokenRefresh = unsafe)),
        )
        results.forEach { assertEquals("Invalid or unsafe refresh URL", assertIs<WorkerResult.Failure>(it).message) }
        assertTrue(server.accepted.value.isEmpty() && server.rejected.value.isEmpty())
    }

    /** Stopping the worker mid-refresh is not a failed refresh and must not turn into a 401 result. */
    @Test
    fun cancellationDuringRefresh_propagates() = runTest {
        val client = HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/refresh") throw CancellationException("stopped")
            respond("", HttpStatusCode.Unauthorized)
        }) { install(HttpTimeout) }
        assertFailsWith<CancellationException> {
            HttpSyncWorker(client).run(HttpSyncConfig("$BASE/s", tokenRefresh = refresh))
        }
    }

    // ---- signing --------------------------------------------------------------------------

    @Test
    fun parallelDownload_signsProbeAndEveryChunk() = runTest {
        val server = Server(requireToken = false)
        val result = ParallelHttpDownloadWorker(server.client, fs).run(
            ParallelHttpDownloadConfig("$BASE/f?q=1", "$dir/out", numChunks = 4, hmacSigning = signing)
        )
        assertIs<WorkerResult.Success>(result)
        val requests = server.accepted.value
        assertEquals(5, requests.size)
        assertEquals(1, requests.count { it.method == HttpMethod.Head })
        requests.forEach { assertSigned(it, signing) }
    }

    @Test
    fun downloadAndUploads_areSigned() = runTest {
        val server = Server(requireToken = false)
        HttpDownloadWorker(server.client, fs).run(HttpDownloadConfig("$BASE/f", "$dir/o", hmacSigning = signing))
        HttpUploadWorker(server.client, fs).run(HttpUploadConfig("$BASE/u", "$dir/a.bin", hmacSigning = signing))
        ParallelHttpUploadWorker(server.client, fs).run(batch(2).copy(hmacSigning = signing))
        assertEquals(5, server.accepted.value.size)
        server.accepted.value.forEach { assertSigned(it, signing) }
    }

    @Test
    fun sync_signsTheExactBodySent() = runTest {
        val server = Server(requireToken = false)
        val withBody = signing.copy(signBody = true)
        val body = buildJsonObject { put("name", "Việt \"q\""); put("n", 1.50) }
        HttpSyncWorker(server.client).run(
            HttpSyncConfig("$BASE/s", method = "patch", requestBody = body, hmacSigning = withBody)
        )
        val request = server.accepted.value.single()
        assertEquals(HttpMethod.Patch, request.method)
        assertSigned(request, withBody, body = assertIs<TextContent>(request.body).text)
    }

    /** Signing an empty body would look signed while covering nothing. */
    @Test
    fun uploadConfigs_rejectSignBody() {
        val signsBody = signing.copy(signBody = true)
        assertFailsWith<IllegalArgumentException> { HttpUploadConfig("$BASE/u", "$dir/a", hmacSigning = signsBody) }
        assertFailsWith<IllegalArgumentException> { batch(1).copy(hmacSigning = signsBody) }
    }

    private fun batch(maxConcurrent: Int) = ParallelHttpUploadConfig(
        url = "$BASE/up",
        files = listOf("a", "b", "c").map { ParallelUploadFile("$dir/$it.bin") },
        headers = stale,
        maxConcurrent = maxConcurrent,
        maxRetries = 0,
        tokenRefresh = refresh
    )

    private companion object {
        const val BASE = "https://api.example.com"
        const val BODY = "abcdefghijklmnopqrstuvwxyz0123456789"
    }
}
