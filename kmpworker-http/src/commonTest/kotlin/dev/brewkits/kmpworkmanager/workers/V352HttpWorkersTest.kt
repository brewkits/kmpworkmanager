package dev.brewkits.kmpworkmanager.workers

import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.workers.builtins.HttpDownloadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpRequestWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpSyncWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpUploadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpDownloadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpUploadWorker
import dev.brewkits.kmpworkmanager.workers.config.HttpDownloadConfig
import dev.brewkits.kmpworkmanager.workers.config.HttpRequestConfig
import dev.brewkits.kmpworkmanager.workers.config.HttpUploadConfig
import dev.brewkits.kmpworkmanager.workers.config.ParallelHttpDownloadConfig
import dev.brewkits.kmpworkmanager.workers.config.ParallelHttpUploadConfig
import dev.brewkits.kmpworkmanager.workers.config.ParallelUploadFile
import dev.brewkits.kmpworkmanager.workers.utils.HttpWorkerJson
import dev.brewkits.kmpworkmanager.workers.utils.installSecureRedirectFollowing
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Broken connections, files that change on the server, answers that mean "later", and redirects. */
class V352HttpWorkersTest {
    private val fs = FileSystem.SYSTEM
    private val path = "v352_${Random.nextInt()}.bin".toPath()
    private val partial = "$path.partial".toPath()
    private val env = WorkerEnvironment(null) { false }
    private val requests = mutableListOf<HttpRequestData>()

    @AfterTest
    fun cleanUp() {
        fs.list(".".toPath()).filter { it.name.startsWith(path.name) }.forEach { fs.delete(it) }
    }

    private fun client(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        HttpClient(
            MockEngine { request ->
                requests += request
                handler(request)
            }
        ) {
            install(HttpTimeout)
            install(ContentEncoding) { gzip() }
            followRedirects = false
        }.installSecureRedirectFollowing()

    /** Sends [data] and breaks, as if the connection was lost. */
    private fun MockRequestHandleScope.broken(data: ByteArray, status: HttpStatusCode, headers: Headers) =
        respond(CoroutineScope(Dispatchers.Default).writer { channel.writeFully(data); channel.flush(); delay(200); throw IOException("reset") }.channel, status, headers)

    private suspend fun download(client: HttpClient, maxBytes: Long? = null, url: String = "https://example.com/f") =
        HttpDownloadWorker(client, fs)
            .doWork(HttpWorkerJson.encodeToString(HttpDownloadConfig(url, "$path", maxBytes = maxBytes)), env)

    private fun saved(path: Path = this.path) = fs.read(path) { readUtf8() }

    private fun fileHeaders(tag: String, total: Int, range: String? = null) = headersOf(
        *listOfNotNull(
            HttpHeaders.ETag to listOf(tag),
            HttpHeaders.ContentLength to listOf("$total"),
            range?.let { HttpHeaders.ContentRange to listOf(it) }
        ).toTypedArray()
    )

    private suspend fun leavePartial(content: String = "AAAA", total: Int = 8) {
        assertIs<WorkerResult.Retry>(
            download(client { broken(content.encodeToByteArray(), HttpStatusCode.OK, fileHeaders("\"v1\"", total)) })
        )
        assertEquals(content, saved(partial), "what came before the error is kept")
        requests.clear()
    }

    // ---- Resuming

    @Test
    fun aBrokenDownloadGoesOn_withTheSameFile() = runTest {
        leavePartial()
        val result = download(client {
            respond("BBBB", HttpStatusCode.PartialContent, fileHeaders("\"v1\"", 4, "bytes 4-7/8"))
        })
        assertIs<WorkerResult.Success>(result)
        assertEquals("AAAABBBB", saved())
        val headers = requests.single().headers
        assertEquals(listOf("bytes=4-", "\"v1\"", "identity"), listOf("Range", "If-Range", "Accept-Encoding").map { headers[it] })
        assertEquals(listOf(path.name), fs.list(".".toPath()).map { it.name }.filter { it.startsWith(path.name) })
    }

    @Test
    fun aFileThatChangedOnTheServer_isNotJoinedWithTheOldOne() = runTest {
        // Whether the server knows If-Range or not.
        for (honoursIfRange in listOf(true, false)) {
            leavePartial()
            val result = download(client { request ->
                when {
                    honoursIfRange || request.headers[HttpHeaders.Range] == null ->
                        respond("CCCCCC", HttpStatusCode.OK, fileHeaders("\"v2\"", 6))
                    else -> respond("CC", HttpStatusCode.PartialContent, fileHeaders("\"v2\"", 2, "bytes 4-5/6"))
                }
            })
            assertIs<WorkerResult.Success>(result)
            assertEquals("CCCCCC", saved())
        }
    }

    @Test
    fun aPartialOfAnotherUrl_orOfUnknownOrigin_isNotUsed() = runTest {
        val whole = client { respond("CCCCCC") }
        leavePartial()
        assertIs<WorkerResult.Success>(download(whole, url = "https://example.com/other"))
        fs.write(partial) { writeUtf8("AAAA") }
        assertIs<WorkerResult.Success>(download(whole))
        assertEquals(listOf(null, null), requests.map { it.headers[HttpHeaders.Range] })
        assertEquals("CCCCCC", saved())
    }

    @Test
    fun status416_isSuccessOnlyIfTheSizeFits() = runTest {
        fun client(total: Int) = client { request ->
            if (request.headers[HttpHeaders.Range] == null) {
                respond("CC")
            } else {
                respond("", HttpStatusCode.RequestedRangeNotSatisfiable, headersOf(HttpHeaders.ContentRange, "bytes */$total"))
            }
        }
        leavePartial()
        assertIs<WorkerResult.Success>(download(client(total = 4)))
        assertEquals("AAAA", saved())
        leavePartial()
        assertIs<WorkerResult.Success>(download(client(total = 2)))
        assertEquals("CC", saved())
    }

    @Test
    fun aBodyThatEndsTooEarly_isNotTheFile() = runTest {
        fs.write(path) { writeUtf8("old") }
        val result = download(client { respond("AAAA", HttpStatusCode.OK, fileHeaders("\"v1\"", 8)) })
        assertIs<WorkerResult.Retry>(result)
        assertEquals("old", saved())
    }

    @Test
    fun maxBytes_stopsTheTransfer_andIsFinal() = runTest {
        val sent = atomic(0L)
        val result = download(client {
            val body = CoroutineScope(Dispatchers.Default).writer {
                repeat(300) { channel.writeFully(ByteArray(100_000)); sent.addAndGet(100_000) }
            }
            respond(body.channel, HttpStatusCode.OK)
        }, maxBytes = 100_000)
        assertIs<WorkerResult.Failure>(result)
        assertFalse(result.shouldRetry)
        assertTrue(sent.value < 5_000_000, "received ${sent.value} bytes")
        assertFalse(fs.exists(partial))
    }

    // ---- Parallel download

    private suspend fun parallel(client: HttpClient, chunks: Int = 2) = ParallelHttpDownloadWorker(client, fs).doWork(
        HttpWorkerJson.encodeToString(ParallelHttpDownloadConfig("https://example.com/f", "$path", numChunks = chunks)), env
    )

    private fun MockRequestHandleScope.rangeOf(content: String, request: HttpRequestData, tag: String): HttpResponseData {
        if (request.method == HttpMethod.Head) {
            return respond(
                "", HttpStatusCode.OK, headersOf(
                    HttpHeaders.ContentLength to listOf("${content.length}"),
                    HttpHeaders.AcceptRanges to listOf("bytes"), HttpHeaders.ETag to listOf(tag)
                )
            )
        }
        val range = request.headers[HttpHeaders.Range] ?: return respond(content)
        val (first, last) = range.removePrefix("bytes=").split('-').map { it.toInt() }
        return respond(
            content.substring(first, last + 1), HttpStatusCode.PartialContent,
            fileHeaders(tag, last - first + 1, "bytes $first-$last/${content.length}")
        )
    }

    @Test
    fun partsOfAnotherVersionOfTheFile_areNotUsed() = runTest {
        val interrupted = parallel(client { request ->
            if (request.headers[HttpHeaders.Range] == "bytes=4-7") throw IOException("reset")
            rangeOf("AAAAAAAA", request, "\"v1\"")
        })
        assertIs<WorkerResult.Retry>(interrupted)
        assertIs<WorkerResult.Success>(parallel(client { rangeOf("BBBBBBBB", it, "\"v2\"") }))
        assertEquals("BBBBBBBB", saved())
        assertEquals(listOf(path.name), fs.list(".".toPath()).map { it.name }.filter { it.startsWith(path.name) })
    }

    @Test
    fun aFileThatChangesBetweenTwoParts_isLoadedInOnePiece() = runTest {
        val result = parallel(client { request ->
            val isNew = request.headers[HttpHeaders.Range] != "bytes=0-3" && request.method == HttpMethod.Get
            if (isNew) rangeOf("BBBBBBBB", request, "\"v2\"") else rangeOf("AAAAAAAA", request, "\"v1\"")
        })
        assertIs<WorkerResult.Success>(result)
        assertEquals("BBBBBBBB", saved())
    }

    // ---- Answers

    @Test
    fun onlyAnswersThatMeanLater_areRetried() = runTest {
        fs.write(path) { writeUtf8("x") }
        val upload = HttpWorkerJson.encodeToString(HttpUploadConfig("https://example.com/u", "$path"))
        val batch = HttpWorkerJson.encodeToString(
            ParallelHttpUploadConfig("https://example.com/u", listOf(ParallelUploadFile("$path")), maxRetries = 0)
        )
        val request = HttpWorkerJson.encodeToString(HttpRequestConfig("https://example.com/r"))
        for ((status, isTransient) in mapOf(408 to true, 429 to true, 503 to true, 400 to false, 404 to false)) {
            val client = client { respond("", HttpStatusCode.fromValue(status)) }
            assertEquals(isTransient, download(client) is WorkerResult.Retry, "download $status")
            val others = mapOf(
                "upload" to HttpUploadWorker(client, fs).doWork(upload, env),
                "batch" to ParallelHttpUploadWorker(client, fs).doWork(batch, env),
                "request" to HttpRequestWorker(client).doWork(request, env),
                "sync" to HttpSyncWorker(client).doWork(request, env)
            )
            for ((name, result) in others) {
                assertEquals(isTransient, assertIs<WorkerResult.Failure>(result).shouldRetry, "$name $status")
            }
        }
    }

    @Test
    fun retryAfter_isHonoured() = runTest {
        val result = download(client {
            respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "120"))
        })
        assertEquals(120_000, assertIs<WorkerResult.Retry>(result).delayMs)
    }

    @Test
    fun whatNeverWorks_isNotRetried() = runTest {
        val client = client { respond("") }
        val missing = HttpWorkerJson.encodeToString(HttpUploadConfig("https://example.com/u", "$path"))
        for (input in listOf(missing, "{", """{"url":"ftp://x","filePath":"y"}""")) {
            assertFalse(assertIs<WorkerResult.Failure>(HttpUploadWorker(client, fs).doWork(input, env)).shouldRetry, input)
        }
        assertFalse(assertIs<WorkerResult.Failure>(HttpSyncWorker(client).doWork("{", env)).shouldRetry)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun names_cannotAddHeadersToTheUpload() = runTest {
        fs.write(path) { writeUtf8("content") }
        var body = ""
        val config = HttpUploadConfig(
            "https://example.com/u", "$path", fileName = "my\"photo.jpg", mimeType = "image/jpeg\r\nX-Evil: 1",
            fields = mapOf("a\"\r\nX-Evil: 1" to "v")
        )
        HttpUploadWorker(client { body = it.body.toByteArray().decodeToString(); respond("") }, fs)
            .doWork(HttpWorkerJson.encodeToString(config), env)
        assertFalse("\r\nX-Evil" in body, body)
        assertTrue("filename=\"my%22photo.jpg\"" in body, body)
        assertTrue("\r\n\r\ncontent\r\n--" in body, body)
    }

    // ---- Redirects

    /** Posts "secret" to https://api.example.com/a and returns the request that follows the redirect. */
    private suspend fun redirected(status: Int, to: String): HttpRequestData {
        client { request ->
            if (request.url.encodedPath != "/a") return@client respond("ok")
            respond("", HttpStatusCode.fromValue(status), headersOf(HttpHeaders.Location, to))
        }.post("https://api.example.com/a") {
            header(HttpHeaders.Authorization, "Bearer s")
            header("X-Api-Key", "k")
            header(HttpHeaders.UserAgent, "test")
            setBody("secret")
        }
        return requests.last()
    }

    @Test
    fun anotherOrigin_getsNoSecrets() = runTest {
        for (url in listOf("https://other.example.org/b", "https://api.example.com:8443/b", "http://api.example.com/b")) {
            val headers = redirected(303, url).headers
            assertNull(headers[HttpHeaders.Authorization], url)
            assertNull(headers["X-Api-Key"], url)
            assertEquals("test", headers[HttpHeaders.UserAgent])
        }
        assertEquals("k", redirected(307, "/b").headers["X-Api-Key"])
        assertFailsWith<IllegalStateException> { redirected(307, "http://api.example.com/b") }
    }

    @Test
    fun aRedirectAfterAPost_isFollowedWithGet_unlessItSaysOtherwise() = runTest {
        for (status in listOf(301, 302, 303)) {
            val request = redirected(status, "/b")
            assertEquals(HttpMethod.Get, request.method, "$status")
            assertContentEquals(ByteArray(0), request.body.toByteArray())
        }
        for (status in listOf(307, 308)) {
            val request = redirected(status, "/b")
            assertEquals(HttpMethod.Post, request.method, "$status")
            assertEquals("secret", request.body.toByteArray().decodeToString())
        }
    }
}
