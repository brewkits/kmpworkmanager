# Built-in Workers Guide

## Overview

KMP WorkManager ships **9 built-in workers** across two artifacts so the core scheduling engine stays 100% Ktor-free:

- **Core (`dev.brewkits:kmpworkmanager`)**: `FileCompressionWorker` (Android + iOS) and iOS-only `IosBackgroundDownloadWorker` / `IosBackgroundUploadWorker` (`URLSessionConfiguration.background`).
- **HTTP (`dev.brewkits:kmpworkmanager-http`, Ktor 3.1.x)**: `HttpRequestWorker`, `HttpDownloadWorker`, `ParallelHttpDownloadWorker`, `HttpUploadWorker`, `ParallelHttpUploadWorker`, and `HttpSyncWorker`.

---

## Quick Start

Because `KmpWorkManager.initialize(...)` requires a platform-typed `AndroidWorkerFactory` on Android and `IosWorkerFactory` on iOS, wire `BuiltinWorkerRegistry` (and `HttpWorkerRegistry` when using `kmpworkmanager-http`) as a fallback inside your platform factory:

### 1. Android Factory Wiring (`androidMain`)

```kotlin
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.workers.BuiltinWorkerRegistry
import dev.brewkits.kmpworkmanager.workers.HttpWorkerRegistry // from kmpworkmanager-http

class AppAndroidWorkerFactory(
    private val custom: AndroidWorkerFactory? = null // e.g. AndroidWorkerFactoryGenerated()
) : AndroidWorkerFactory {
    override fun createWorker(workerClassName: String): AndroidWorker? {
        custom?.createWorker(workerClassName)?.let { return it }
        val builtin: Worker = HttpWorkerRegistry.createWorker(workerClassName)
            ?: BuiltinWorkerRegistry.createWorker(workerClassName)
            ?: return null
        return object : AndroidWorker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment) =
                builtin.doWork(input, env)
        }
    }
}

// In Application.onCreate():
KmpWorkManager.initialize(
    context = this,
    workerFactory = AppAndroidWorkerFactory()
)
```

---

## iOS Setup

### 1. `Info.plist`

Because KMP WorkManager routes arbitrary runtime task IDs through its **master dispatcher** and chains through the **chain executor**, you do **not** register individual built-in worker IDs in `Info.plist`:

```xml
<key>BGTaskSchedulerPermittedIdentifiers</key>
<array>
    <string>kmp_master_dispatcher_task</string>
    <string>kmp_chain_executor_task</string>
</array>
```

### 2. iOS Factory Wiring (`iosMain`)

```kotlin
import dev.brewkits.kmpworkmanager.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.data.IosWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.workers.BuiltinWorkerRegistry
import dev.brewkits.kmpworkmanager.workers.HttpWorkerRegistry // from kmpworkmanager-http
import dev.brewkits.kmpworkmanager.workers.builtins.IosBackgroundDownloadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.IosBackgroundUploadWorker

class AppIosWorkerFactory(
    private val custom: IosWorkerFactory? = null // e.g. IosWorkerFactoryGenerated()
) : IosWorkerFactory {
    override fun createWorker(workerClassName: String): IosWorker? {
        custom?.createWorker(workerClassName)?.let { return it }
        val builtin: Worker = when (workerClassName.substringAfterLast('.')) {
            "IosBackgroundDownloadWorker" -> IosBackgroundDownloadWorker()
            "IosBackgroundUploadWorker" -> IosBackgroundUploadWorker()
            else -> HttpWorkerRegistry.createWorker(workerClassName)
                ?: BuiltinWorkerRegistry.createWorker(workerClassName)
                ?: return null
        }
        return object : IosWorker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment) = builtin.doWork(input, env)
            override fun close() = builtin.close()
        }
    }
}
```

### 3. (No Info.plist or scheduler changes required)

Built-in workers are scheduled with the same `scheduler.enqueue(...)` API as your
own workers. Whatever task ID you pass — including IDs you generate at runtime
such as `"upload-photo-${userId}"` — is routed through the master dispatcher
declared in section 1. Chains use the chain executor. **You do not need to maintain a per-worker allow-list.**

---

## Available Workers

### 1. HttpRequestWorker

**Purpose**: Execute HTTP requests without processing responses (fire-and-forget)

**Use Cases**:
- Analytics events
- Webhook notifications
- Health check pings
- Simple API calls

**Configuration**:
```kotlin
val config = HttpRequestConfig(
    url = "https://api.example.com/analytics",
    method = "POST",
    headers = mapOf(
        "Authorization" to "Bearer token",
        "Content-Type" to "application/json"
    ),
    body = """{"event":"app_opened","timestamp":$nowMs}""",
    timeoutMs = 30000
)

val inputJson = Json.encodeToString(HttpRequestConfig.serializer(), config)

scheduler.enqueue(
    id = "analytics-event",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "HttpRequestWorker",
    inputJson = inputJson,
    constraints = Constraints(requiresNetwork = true)
)
```

**Supported Methods**: GET, POST, PUT, DELETE, PATCH

---

### 2. HttpSyncWorker

**Purpose**: Send JSON, or trigger a sync on the server. The response body is discarded, only the status is used

**Use Cases**:
- Data synchronization
- Batch analytics uploads
- Periodic data sync
- API sync endpoints

**Configuration**:
```kotlin
val requestBody = buildJsonObject {
    put("lastSyncTime", lastSyncMs)
    put("deviceId", "device-123")
}

val config = HttpSyncConfig(
    url = "https://api.example.com/sync",
    method = "POST",
    headers = mapOf("Authorization" to "Bearer token"),
    requestBody = requestBody,
    timeoutMs = 60000
)

val inputJson = Json.encodeToString(HttpSyncConfig.serializer(), config)

scheduler.enqueue(
    id = "data-sync",
    trigger = TaskTrigger.Periodic(intervalMs = 3600000), // Every hour
    workerClassName = "HttpSyncWorker",
    inputJson = inputJson,
    constraints = Constraints(requiresNetwork = true)
)
```

**Features**:
- Sets `Content-Type: application/json`
- Default timeout: 60 seconds

---

### 3. HttpDownloadWorker

**Purpose**: Download files from HTTP/HTTPS URLs

**Use Cases**:
- File downloads
- App updates
- Media downloads
- Document downloads

**Configuration**:
```kotlin
val config = HttpDownloadConfig(
    url = "https://example.com/large-file.zip",
    savePath = "/storage/downloads/file.zip",
    headers = mapOf("User-Agent" to "MyApp/1.0"),
    timeoutMs = 300000 // 5 minutes
)

val inputJson = Json.encodeToString(HttpDownloadConfig.serializer(), config)

scheduler.enqueue(
    id = "download-file",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "HttpDownloadWorker",
    inputJson = inputJson,
    constraints = Constraints(
        requiresNetwork = true,
        requiresCharging = true // Only download when charging
    )
)
```

**Features**:
- Files up to 50 MB (`SecurityValidator.MAX_RESPONSE_BODY_SIZE`), streamed to disk
- Default timeout: 5 minutes
- Resumes after an interruption, if the file on the server is still the same (`Range`, `If-Range`)
- Optional checksum, bandwidth limit, HMAC signature and token refresh
- Atomic file operations (writes to `.partial`, then renames)
- Auto-creates parent directories
- Progress tracking support

---

### 4. HttpUploadWorker

**Purpose**: Upload files using multipart/form-data

**Use Cases**:
- Photo/video uploads
- Document uploads
- File sharing
- Profile picture updates

**Configuration**:
```kotlin
val config = HttpUploadConfig(
    url = "https://api.example.com/upload",
    filePath = "/storage/photo.jpg",
    fileFieldName = "photo",
    fileName = "profile.jpg",
    mimeType = "image/jpeg",
    headers = mapOf("Authorization" to "Bearer token"),
    fields = mapOf(
        "userId" to "123",
        "albumId" to "profile-photos"
    ),
    timeoutMs = 120000 // 2 minutes
)

val inputJson = Json.encodeToString(HttpUploadConfig.serializer(), config)

scheduler.enqueue(
    id = "upload-photo",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "HttpUploadWorker",
    inputJson = inputJson,
    constraints = Constraints(requiresNetwork = true)
)
```

**Features**:
- Files up to 10 MB, streamed from disk as multipart/form-data
- Additional form fields and a custom file name
- `mimeType` is sent as you set it. It is not detected from the file; without it, the type is
  `application/octet-stream`
- Default timeout: 2 minutes

---

### 5. ParallelHttpDownloadWorker

**Purpose**: Download one file in several parts at the same time. Without support for ranges on the server, it downloads
the file as a whole.

```kotlin
val config = ParallelHttpDownloadConfig(
    url = "https://example.com/video.mp4",
    savePath = "$filesDir/video.mp4",
    numChunks = 4 // 1 to 16
)
```

Files up to 50 MB. Default timeout: 10 minutes.

---

### 6. ParallelHttpUploadWorker

**Purpose**: Upload several files, each in a request of its own.

```kotlin
val config = ParallelHttpUploadConfig(
    url = "https://api.example.com/upload",
    files = listOf(
        ParallelUploadFile(filePath = "$filesDir/1.jpg", mimeType = "image/jpeg"),
        ParallelUploadFile(filePath = "$filesDir/2.jpg", mimeType = "image/jpeg")
    ),
    maxConcurrent = 3, // 1 to 16
    maxRetries = 1     // for each file, 0 to 5
)
```

Files up to 10 MB each. Default timeout: 5 minutes.

---

### 7. FileCompressionWorker

**Purpose**: Compress files/directories into ZIP archives

**Use Cases**:
- Log archiving
- Backup preparation
- Storage optimization
- Batch file compression

**Configuration**:
```kotlin
val config = FileCompressionConfig(
    inputPath = "/storage/logs",
    outputPath = "/storage/backups/logs.zip",
    compressionLevel = "high", // low, medium, high
    excludePatterns = listOf("*.tmp", ".DS_Store", "*.lock"),
    deleteOriginal = false
)

val inputJson = Json.encodeToString(FileCompressionConfig.serializer(), config)

scheduler.enqueue(
    id = "compress-logs",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "FileCompressionWorker",
    inputJson = inputJson,
    constraints = Constraints(
        requiresCharging = true,
        // DEVICE_IDLE has no iOS equivalent (Android-only) — see docs/constraints-triggers.md
        systemConstraints = setOf(SystemConstraint.DEVICE_IDLE)
    )
)
```

**Features**:
- Compression levels: low (fast), medium (balanced), high (smallest)
- Recursive directory compression
- Exclude patterns (*.tmp, .DS_Store, etc.)
- Optional source deletion
- Compression statistics logging

**Platform Implementations**:
- **Android**: java.util.zip.ZipOutputStream
- **iOS**: the system's zlib

---

### 8. IosBackgroundDownloadWorker and 9. IosBackgroundUploadWorker

**Purpose**: Hand a transfer to iOS, which continues it while the app is suspended or ended by the system. iOS only, and
experimental. They return `Success` when iOS has accepted the transfer, not when it is done. Setup and limits:
[iOS Background URL Sessions](IOS_BACKGROUND_URL_SESSION.md).

---

## Security Features

- **URLs:** only `http://` and `https://`, and no private, local or cloud metadata addresses. The HTTP workers also check
  every redirect. The two iOS background workers check only the first URL.
- **File paths:** `..` and system directories such as `/etc` are refused.
- **Sizes:** request bodies and uploads up to 10 MB, downloads up to 50 MB. A transfer stops at the limit.
- **Logs:** URLs are logged without the query string. Up to 3.5.2, the iOS background workers logged the whole URL at `INFO`.

Details: [Threat Model](THREAT_MODEL.md).

---

## Configuration Reference

Parameters with a default are optional. Every HTTP config also takes `hmacSigning: HmacSigningConfig?` and `tokenRefresh: TokenRefreshConfig?`
(all of them since v3.5.2, before that only `HttpRequestConfig`). Upload configs reject
`signBody = true`, because the body is streamed. These values are stored with the task input in
plain text — see [Secrets in task input](./THREAT_MODEL.md#secrets-in-task-input).

### HttpRequestConfig
```kotlin
data class HttpRequestConfig(
    val url: String,                          // Required: http:// or https://
    val method: String = "GET",               // GET, POST, PUT, DELETE, PATCH
    val headers: Map<String, String>? = null, // Optional headers
    val body: String? = null,                 // Optional body for POST/PUT/PATCH
    val timeoutMs: Long = 30000               // Default: 30 seconds
)
```

### HttpSyncConfig
```kotlin
data class HttpSyncConfig(
    val url: String,                          // Required: http:// or https://
    val method: String = "POST",              // GET, POST, PUT, PATCH
    val headers: Map<String, String>? = null, // Optional headers
    val requestBody: JsonElement? = null,     // Optional JSON body
    val timeoutMs: Long = 60000               // Default: 60 seconds
)
```

### HttpDownloadConfig
```kotlin
data class HttpDownloadConfig(
    val url: String,                          // Required: http:// or https://
    val savePath: String,                     // Required: use an absolute path
    val headers: Map<String, String>? = null,
    val timeoutMs: Long = 300000,             // Default: 5 minutes
    val resumable: Boolean = true,            // Continue an interrupted download
    val maxBytes: Long? = null,               // A lower limit than 50 MB
    val expectedChecksum: String? = null,     // Hex
    val checksumAlgorithm: ChecksumAlgorithm = ChecksumAlgorithm.SHA256,
    val onDuplicate: DuplicatePolicy = DuplicatePolicy.OVERWRITE,
    val maxBytesPerSecond: Long? = null       // Bandwidth limit (v3.4+); null = unlimited
)
```

### HttpUploadConfig
```kotlin
data class HttpUploadConfig(
    val url: String,                          // Required: http:// or https://
    val filePath: String,                     // Required: file to upload
    val fileFieldName: String = "file",       // Form field name
    val fileName: String? = null,             // Optional: custom filename
    val mimeType: String? = null,             // Optional: application/octet-stream if null
    val headers: Map<String, String>? = null, // Optional headers
    val fields: Map<String, String>? = null,  // Optional form fields
    val timeoutMs: Long = 120000,             // Default: 2 minutes
    val maxBytesPerSecond: Long? = null       // Optional bandwidth cap (v3.4+); null = unlimited
)
```

### FileCompressionConfig
```kotlin
data class FileCompressionConfig(
    val inputPath: String,                    // Required: file or directory
    val outputPath: String,                   // Required: output .zip path
    val compressionLevel: String = "medium",  // low, medium, high
    val excludePatterns: List<String>? = null, // Optional: *.tmp, .DS_Store
    val deleteOriginal: Boolean = false       // Delete source after compress
    // allowIosUncompressedFallback also exists, but has been ignored since v3.2.0
)
```

### ParallelHttpDownloadConfig
```kotlin
data class ParallelHttpDownloadConfig(
    val url: String,
    val savePath: String,
    val numChunks: Int = 4,                   // 1 to 16
    val headers: Map<String, String>? = null,
    val timeoutMs: Long = 600_000,            // Default: 10 minutes
    val expectedChecksum: String? = null,
    val checksumAlgorithm: ChecksumAlgorithm = ChecksumAlgorithm.SHA256,
    val skipExisting: Boolean = false,
    val maxBytesPerSecond: Long? = null
)
```

### ParallelHttpUploadConfig
```kotlin
data class ParallelHttpUploadConfig(
    val url: String,
    val files: List<ParallelUploadFile>,      // filePath, fieldName = "file", fileName, mimeType
    val headers: Map<String, String>? = null,
    val fields: Map<String, String>? = null,
    val maxConcurrent: Int = 3,               // 1 to 16
    val maxRetries: Int = 1,                  // For each file, 0 to 5
    val timeoutMs: Long = 300_000,            // Default: 5 minutes
    val maxBytesPerSecond: Long? = null
)
```

---

## Testing

In your app, use `FakeBackgroundTaskScheduler` from `kmpworker-testing` to check what you schedule. To run the library's
own tests of these workers:

```bash
./gradlew :kmpworker:testDebugUnitTest :kmpworker-http:testDebugUnitTest
./gradlew :kmpworker:iosSimulatorArm64Test :kmpworker-http:iosSimulatorArm64Test
```

---

## Best Practices

### 1. Network Constraints
Always set `requiresNetwork = true` for HTTP workers:
```kotlin
constraints = Constraints(requiresNetwork = true)
```

### 2. Battery Optimization
For heavy operations, require charging:
```kotlin
constraints = Constraints(
    requiresCharging = true,
    systemConstraints = setOf(SystemConstraint.DEVICE_IDLE) // Android only — no iOS equivalent
)
```

### 3. Error Handling
Network errors and the answers 408, 425, 429 and 5xx are tried again, by the rules in `Constraints`
(`maxRetries`, `backoffPolicy`). A download also waits as long as `Retry-After` says. Other answers,
invalid input and missing files are final failures.

### 4. Timeouts
Set appropriate timeouts based on operation:
- Quick API calls: 30 seconds
- Sync operations: 60 seconds
- Downloads: 5+ minutes
- Uploads: 2+ minutes

On iOS, a task is stopped after 25 seconds, or 120 seconds in a chain, whatever `timeoutMs` says. Use the background
workers for longer transfers.

### 5. Progress Tracking
The download and upload workers report progress. Collect it from `TaskProgressBus`.

---

## Limitations

### All HTTP workers
- The body of a response is not available to your app
- Request bodies and uploads up to 10 MB, downloads up to 50 MB
- After a redirect to another origin, only headers such as `Accept`, `Range` and `User-Agent` are
  sent, no credentials and none of your own headers

### HttpDownloadWorker / ParallelHttpDownloadWorker
- They stop when the app does. For large files on iOS, see
  [IOS_BACKGROUND_URL_SESSION.md](IOS_BACKGROUND_URL_SESSION.md)
- If the server sends no `ETag`, `Last-Modified` or size, a changed file cannot be recognised when a
  download resumes. Set `expectedChecksum` then

### HttpUploadWorker / ParallelHttpUploadWorker
- No resume: a retry sends the whole file again
- A retry of `ParallelHttpUploadWorker` sends all files again, also those that arrived

### FileCompressionWorker
- No encryption support
- No password protection
- No multi-volume archives

---

## When to write your own worker

- You need the response.
- Files are larger than the limits above.
- The server replaces the refresh token at each use.
- Requests need logic that a JSON config cannot describe.

Implement `Worker` and register it in your factory, see
[examples.md](examples.md).

---

## Dependencies

Since **v3.0.0** the Ktor-based HTTP workers ship in a separate artifact so the core
engine stays Ktor-free. Add it only if you use `Http*` / `ParallelHttp*` workers:

```kotlin
commonMain.dependencies {
    implementation("dev.brewkits:kmpworkmanager:<version>")        // core engine (no Ktor)
    implementation("dev.brewkits:kmpworkmanager-http:<version>")   // HTTP workers (Ktor 3)
}
```

`kmpworkmanager-http` pulls in Ktor 3.1.x (OkHttp engine on Android, Darwin on iOS),
Okio, and kotlinx-serialization transitively. `FileCompressionWorker` lives in the core
artifact and needs no extra dependency.

Register the HTTP workers with `HttpWorkerRegistry` (see "Quick Start" above).

---

## Troubleshooting

### Worker not found
```
Worker not found: HttpRequestWorker
```
**Solution**: Ensure your `AndroidWorkerFactory` / `IosWorkerFactory` delegates to `HttpWorkerRegistry` (for HTTP workers) and `BuiltinWorkerRegistry` (for `FileCompressionWorker`) as shown in Quick Start above.

### Network error
```
HTTP request failed: Connection refused
```
**Solution**: Check `requiresNetwork = true` in constraints. Verify URL is reachable.

### File not found
```
File does not exist: /storage/file.jpg
```
**Solution**: Verify file path is correct and file exists. Check file permissions.

### Timeout error
```
HTTP request failed: Request timeout has expired
```
**Solution**: Increase `timeoutMs` in config, within the limits of iOS (see "Timeouts" above). Check network speed.

---

## FAQ

**Q: Can I process HTTP response data?**
A: No, only the status, the size and a few other values are returned. Write your own worker for that.

**Q: Do workers support authentication flows?**
A: They support custom headers (Bearer tokens, API keys), HMAC signatures (`hmacSigning`) and a token refresh on `401` (`tokenRefresh`).

**Q: Can I resume failed downloads?**
A: Yes, `HttpDownloadWorker` does it by itself. Uploads start again from the beginning.

**Q: Can I use workers without network?**
A: Only `FileCompressionWorker`. All others need a network.

**Q: How do I handle worker failures?**
A: See "Error Handling" above.

**Q: Can I chain workers?**
A: Yes, using the `TaskChain` API provided by `BackgroundTaskScheduler`.

---

## Examples

For examples of how to use built-in workers, please refer to the main demo application (`composeApp`).

---

## Support

For questions or issues:
- GitHub: https://github.com/brewkits/kmpworkmanager
- Security vulnerabilities: see [SECURITY.md](../SECURITY.md)

---

## License

Copyright © 2026 Nguyễn Tuấn Việt at Brewkits

Built with ❤️ for the KMP community
