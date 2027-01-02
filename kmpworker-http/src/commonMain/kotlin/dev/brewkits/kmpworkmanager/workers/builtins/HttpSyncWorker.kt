package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.workers.utils.applyRequestAuth
import dev.brewkits.kmpworkmanager.workers.utils.discardBody
import dev.brewkits.kmpworkmanager.workers.utils.failureOf
import dev.brewkits.kmpworkmanager.workers.utils.isTransient
import dev.brewkits.kmpworkmanager.workers.utils.isRefreshUrlSafe
import dev.brewkits.kmpworkmanager.workers.utils.executeWithTokenRefresh
import dev.brewkits.kmpworkmanager.workers.utils.HttpWorkerJson
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.workers.config.HttpSyncConfig
import dev.brewkits.kmpworkmanager.workers.utils.HttpClientProvider
import dev.brewkits.kmpworkmanager.workers.utils.SecurityValidator
import io.ktor.client.*
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Built-in worker for standard API data synchronization.
 */
class HttpSyncWorker(
    private val httpClient: HttpClient = HttpClientProvider.instance
) : Worker {

    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        Logger.i("HttpSyncWorker", "Starting data sync worker...")

        if (input == null) {
            return WorkerResult.Failure("Input configuration is null")
        }

        val config = try {
            HttpWorkerJson.decodeFromString<HttpSyncConfig>(input)
        } catch (e: IllegalArgumentException) {
            // Will never become valid. SerializationException is one too.
            return WorkerResult.Failure(
                "Invalid HttpSyncConfig: ${e.message?.substringBefore("JSON input:")?.trim()}"
            )
        }

        return try {
            if (!SecurityValidator.validateURL(config.url)) {
                return WorkerResult.Failure("Invalid sync URL")
            }
            if (!isRefreshUrlSafe("HttpSyncWorker", config.tokenRefresh)) {
                return WorkerResult.Failure("Invalid or unsafe refresh URL")
            }

            syncData(httpClient, config)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Network exceptions are transient — see HttpUploadWorker comment for full
            // rationale (v2.5 chain semantics treat shouldRetry=false as immediate-abandon).
            Logger.e("HttpSyncWorker", "Sync failed", e)
            failureOf("Sync failed", e)
        }
    }

    // Exceptions propagate to the caller's catch (in `doWork` above) — that's where
    // they're tagged shouldRetry=true. The pre-fix wrapped this body in
    // `try { ... } catch (Exception) { throw e }` which was a no-op smell.
    private suspend fun syncData(client: HttpClient, config: HttpSyncConfig): WorkerResult {
        // Serialized here rather than by ContentNegotiation so the signature covers the exact
        // text that is sent.
        val bodyText = config.requestBody?.toString()
        val status = executeWithTokenRefresh(client, config.tokenRefresh, { newToken ->
            client.prepareRequest(config.url) {
                method = when (config.method.uppercase()) {
                    "GET" -> HttpMethod.Get
                    "POST" -> HttpMethod.Post
                    "PUT" -> HttpMethod.Put
                    "PATCH" -> HttpMethod.Patch
                    else -> HttpMethod.Post
                }
                // Was validated by the config but never applied, so the client default won.
                timeout {
                    requestTimeoutMillis = config.timeoutMs
                    connectTimeoutMillis = config.timeoutMs
                    socketTimeoutMillis = config.timeoutMs
                }
                SecurityValidator.sanitizeHeaders(config.headers)?.forEach { (key, value) -> header(key, value) }
                if (bodyText != null) {
                    setBody(TextContent(bodyText, ContentType.Application.Json))
                }
                applyRequestAuth(
                    method.value, config.url, bodyText, newToken, config.tokenRefresh, config.hmacSigning
                )
            }
        }) { response ->
            response.discardBody()
            response.status
        }

        return if (status.isSuccess()) {
            WorkerResult.Success(
                message = "Sync complete",
                data = buildJsonObject {
                    put("url", SecurityValidator.sanitizedURL(config.url))
                    put("status", status.value)
                }
            )
        } else {
            WorkerResult.Failure("HTTP ${status.value} error", shouldRetry = status.isTransient)
        }
    }
}
