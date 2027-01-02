@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.utils.messageWithoutInput
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlin.concurrent.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.NSString
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Foundation.stringWithContentsOfURL
import platform.Foundation.writeToURL

/**
 * Disk-backed map of in-flight background `NSURLSession` downloads.
 *
 * **Why this exists** — v2.5.0 QA review caught a critical bug:
 * `IosBackgroundUrlSessionManager` kept `savePaths` and `taskNames` only in
 * memory (`MutableMap<Long, String>`). The whole point of
 * `URLSessionConfiguration.background` is that the download survives the app
 * being killed; iOS then cold-launches the app to deliver the completion
 * callback. The in-memory maps are empty after cold-launch, so the delegate
 * had no way to find the `savePath`/`workerName` and the downloaded file was
 * silently orphaned in NSTemporaryDirectory.
 *
 * This store persists the mapping to a small JSON file in Application Support (or
 * the App Group container, see [useAppGroup]) so the data survives every cold-launch scenario. Specifically:
 *
 *  1. User starts an upload → `IosBackgroundUrlSessionManager.enqueueDownload`
 *     adds entry to this store + tells `nsurlsessiond` to start.
 *  2. OS evicts the process for RAM.
 *  3. Download finishes ~10 minutes later; iOS cold-launches the app.
 *  4. `AppDelegate.application(_:handleEventsForBackgroundURLSession:_:)` is
 *     called; library re-registers the session; delegate callback fires.
 *  5. Delegate looks up entry by `(sessionIdentifier, taskIdentifier)` — finds
 *     it on disk, moves the file to `savePath`, emits `TaskCompletionEvent`.
 *  6. Entry removed from store.
 *
 * ### Key design
 *
 * Key is `(sessionIdentifier, taskIdentifier)` because iOS allocates task IDs
 * per-session and they can collide across sessions. The serialised key is
 * `"sessionId:taskId"` — `sessionIdentifier` is a developer-chosen string that
 * must not contain `:`. We don't validate (cheap & rare), we just warn.
 *
 * ### Concurrency
 *
 * Writes are mutex-protected. Reads from disk are also protected so a read
 * mid-write doesn't observe a half-written file. The cost is a few ms per
 * delegate call, which is fine — delegate calls are infrequent (one per
 * download completion).
 *
 * ### Atomic writes
 *
 * `writeToURL(atomically = true)` uses Foundation's atomic-write primitive
 * (write to temp, then rename). Power loss mid-write leaves the previous
 * file intact rather than a half-written one.
 *
 * ### Schema evolution
 *
 * `Json { ignoreUnknownKeys = true }` so a future v2.6 can add fields
 * without breaking v2.5 readers. `Entry` is a flat data class — keep it that
 * way; nested objects make migration harder. Add `schemaVersion: Int = 1` if
 * a breaking change ever happens.
 */
@Suppress("TooManyFunctions") // One file, one lock: splitting it would spread the locking rules.
internal object BackgroundDownloadStateStore {

    /** Which direction a background `NSURLSessionTask` transfers data. */
    @Serializable
    internal enum class TransferType { DOWNLOAD, UPLOAD }

    @Serializable
    internal data class Entry(
        val sessionIdentifier: String,
        val taskIdentifier: Long,
        val savePath: String,
        val workerName: String,
        val createdAtMs: Long,
        // Defaults preserve backward compatibility: an entry written by a pre-3.4.0 version
        // (download-only) decodes here as TransferType.DOWNLOAD with sourcePath = null.
        val transferType: TransferType = TransferType.DOWNLOAD,
        /** Source file path for an upload; unused (null) for a download. */
        val sourcePath: String? = null,
        /** The host had TLS pins when this transfer was enqueued. `false` before 3.5.2. */
        // LIFECYCLE: fixed at enqueue, never updated; dies with the entry. It records what the
        //            transfer was promised, so changing pins later must not rewrite it.
        val pinned: Boolean = false,
        /** App Group of the session, to create it again the same way after a relaunch. `null` before 3.5.2. */
        // LIFECYCLE: fixed at enqueue, never updated; dies with the entry.
        val sharedContainerIdentifier: String? = null,
        /** Whether the session was created as discretionary, for the same purpose. `false` up to 3.5.2. */
        // LIFECYCLE: fixed at enqueue, never updated; dies with the entry.
        val discretionary: Boolean = false,
    ) {
        /** Stable composite key — see class KDoc. */
        val key: String get() = "$sessionIdentifier:$taskIdentifier"
    }

    @Serializable
    private data class StateFile(
        val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
        val entries: Map<String, Entry> = emptyMap(),
    )

    /** Bump on breaking change; additive changes don't need a bump. */
    private const val CURRENT_SCHEMA_VERSION = 1
    private const val STATE_FILENAME = "bg_url_session_state.json"
    private const val APP_GROUP_FILENAME = "bg_url_session_app_group"
    private const val BASE_DIR_NAME = "dev.brewkits.kmpworkmanager"

    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    // In-memory cache mirroring the on-disk state. Populated on first read; kept in sync
    // by every write. The cache exists because the NSURLSession delegate methods are NOT
    // suspend functions, but iOS deletes the temporary download file the moment the
    // delegate returns — we have no time to suspend on a mutex. Reads via [getSync] hit
    // the cache; if the cache is empty (cold-launch), we synchronously load from disk
    // once and then serve from cache for the rest of the process lifetime.
    //
    // Concurrency model: reads from delegate threads (URLSession's NSOperationQueue) are
    // serialised by iOS — delegate methods fire one at a time per session. Writes from
    // suspending callers acquire [mutex]. The cache is a plain MutableMap protected by a
    // platform monitor (synchronized block) rather than the coroutine Mutex so the
    // delegate can read it without suspending.
    private val cacheRef = AtomicReference<Map<String, Entry>?>(null)
    private var cache: Map<String, Entry>?
        get() = cacheRef.value
        set(value) { cacheRef.value = value }

    /** The app's own directory. Always holds [APP_GROUP_FILENAME]; holds the state too unless that names a group. */
    private val privateDir: NSURL by lazy {
        val urls = NSFileManager.defaultManager
            .URLsForDirectory(NSApplicationSupportDirectory, NSUserDomainMask) as List<*>
        val appSupport = urls.firstOrNull() as? NSURL ?: error("Application Support directory unavailable")
        libraryDirectoryIn(appSupport)
    }

    /** Test seam: a simulator test binary has no App Group entitlement. */
    internal var appGroupContainer: (String) -> NSURL? = {
        NSFileManager.defaultManager.containerURLForSecurityApplicationGroupIdentifier(it)
    }

    /** Test seam: runs at the two points where [useAppGroup] can overtake the lock-free [getSync]. */
    internal var raceHookForTest: (() -> Unit)? = null

    // LIFECYCLE: resolved from APP_GROUP_FILENAME on first use, replaced once by useAppGroup().
    private val resolvedDir = AtomicReference<NSURL?>(null)

    private val stateFileURL: NSURL
        get() = stateFileIn(resolvedDir.value ?: publishDir(resolveDir()))

    /**
     * Only if nothing is published yet: [getSync] takes no lock, so by the time it has resolved
     * the private directory, [useAppGroup] may have moved on. Overwriting its result would send
     * later writes to a file that no launch reads again.
     */
    private fun publishDir(dir: NSURL): NSURL {
        raceHookForTest?.invoke()
        resolvedDir.compareAndSet(null, dir)
        return resolvedDir.value ?: dir
    }

    /**
     * iOS can relaunch the app straight into a delegate callback, before the host calls
     * `KmpWorkManager.initialize`. The location therefore cannot come from that call: it is
     * read back from a small file in the private directory.
     */
    private fun resolveDir(): NSURL {
        val marker = privateDir.URLByAppendingPathComponent(APP_GROUP_FILENAME) ?: return privateDir
        val identifier = NSString.stringWithContentsOfURL(marker, NSUTF8StringEncoding, null) ?: return privateDir
        val container = appGroupContainer(identifier) ?: run {
            Logger.e(
                LogTags.WORKER,
                "BackgroundDownloadStateStore: App Group '$identifier' is no longer available; " +
                    "transfers recorded there cannot be matched to their destination"
            )
            return privateDir
        }
        return libraryDirectoryIn(container)
    }

    /**
     * Moves the state into the App Group container and keeps it there on later launches, so an
     * extension can read it. Transfers already in flight keep their entries.
     *
     * Every step leaves a state that a crash can resume from: the merged file is written first,
     * then the marker that makes it the current one, and only then is the old file deleted.
     */
    suspend fun useAppGroup(identifier: String) = mutex.withLock {
        val target = libraryDirectoryIn(
            appGroupContainer(identifier) ?: error("App Group container unavailable: $identifier")
        )
        val source = stateFileURL
        val marker = privateDir.URLByAppendingPathComponent(APP_GROUP_FILENAME) ?: error("Cannot build marker URL")
        if (source != stateFileIn(target)) {
            // Source wins a key clash: it is the location this app was using until now.
            val merged = readFrom(stateFileIn(target)).entries + readFrom(source).entries
            check(writeTo(stateFileIn(target), StateFile(entries = merged))) { "Could not write to the App Group" }
            cache = merged
        }
        check(writeText(marker, identifier)) { "Could not record the App Group" }
        resolvedDir.value = target
        if (source != stateFileIn(target)) NSFileManager.defaultManager.removeItemAtURL(source, null)
    }

    private fun libraryDirectoryIn(parent: NSURL): NSURL {
        val dir = parent.URLByAppendingPathComponent(BASE_DIR_NAME) ?: error("Cannot build base directory URL")
        NSFileManager.defaultManager
            .createDirectoryAtURL(dir, withIntermediateDirectories = true, attributes = null, error = null)
        return dir
    }

    private fun stateFileIn(dir: NSURL): NSURL =
        dir.URLByAppendingPathComponent(STATE_FILENAME) ?: error("Cannot build state file URL")

    /** Read-only view for another process sharing the container. Never touches this object's state. */
    internal fun readFromContainer(container: NSURL): List<Entry> =
        container.URLByAppendingPathComponent(BASE_DIR_NAME)
            ?.let { readFrom(stateFileIn(it)).entries.values.toList() }
            .orEmpty()

    /**
     * Persist a new entry. Idempotent: a second `put` with the same `(session,
     * task)` key overwrites the previous value — which is the right behaviour
     * if a caller re-enqueues the same task identifier (rare but possible).
     */
    suspend fun put(entry: Entry) = mutex.withLock {
        val state = readUnlocked()
        val updated = state.copy(entries = state.entries + (entry.key to entry))
        writeUnlocked(updated)
        cache = updated.entries
    }

    /**
     * Look up by composite key. Returns null if no entry was recorded (e.g.
     * if the state file was wiped by user "Reset Settings", or if a stranger
     * task ID arrives that we never persisted).
     */
    suspend fun get(sessionIdentifier: String, taskIdentifier: Long): Entry? = mutex.withLock {
        ensureCacheLoaded()
        cache?.get("$sessionIdentifier:$taskIdentifier")
    }

    /** The App Group that transfers still in flight on [sessionIdentifier] were started with, if any. */
    suspend fun sharedContainerOf(sessionIdentifier: String): String? = mutex.withLock {
        ensureCacheLoaded()
        cache.orEmpty().values.firstNotNullOfOrNull { entry ->
            entry.sharedContainerIdentifier.takeIf { entry.sessionIdentifier == sessionIdentifier }
        }
    }

    /** Whether transfers still in flight on [sessionIdentifier] were started in a discretionary session. */
    suspend fun isDiscretionary(sessionIdentifier: String): Boolean = mutex.withLock {
        ensureCacheLoaded()
        cache.orEmpty().values.any { it.sessionIdentifier == sessionIdentifier && it.discretionary }
    }

    /**
     * Synchronous lookup for use from `NSURLSessionDelegate` callbacks, which are not
     * suspending functions and must complete before returning to iOS (the temp file iOS
     * provides in `didFinishDownloadingToURL` is deleted as soon as the delegate returns).
     *
     * On the first call after process launch (cold-launch path), this reads the JSON file
     * from disk into the cache; subsequent calls are pure in-memory map lookups. The disk
     * read itself is short (<1 ms for typical sub-KB state files) and atomic file
     * writes guarantee we never observe a half-written file.
     */
    fun getSync(sessionIdentifier: String, taskIdentifier: Long): Entry? {
        // Reading [cache] via @Volatile gives us happens-before relative to any prior
        // suspend put/remove that did `cache = …` after writing to disk. On cold-launch,
        // [cache] is null until the first delegate callback; we load from disk and publish
        // — but ONLY if no other thread (a concurrent put/remove) beat us to it.
        //
        // The pre-fix code used `cache ?: readUnlocked().also { cache = it }` which had
        // a race: between observing cache==null and the `also` write-back, a concurrent
        // put() could have updated the cache with fresh data; the also-block would then
        // clobber that fresh write with our stale disk read. We now compare-and-set on
        // the publish, only writing if the cache is still null. This re-introduces the
        // same orphan-download bug v2.5.0 fixed if not guarded — caught in QA review
        // double-check pass.
        val cached = cache
        if (cached != null) return cached["$sessionIdentifier:$taskIdentifier"]

        val file = stateFileURL
        raceHookForTest?.invoke()
        val fromDisk = readFrom(file).entries
        // Only publish to cache if still null — a concurrent put/remove may have
        // already populated cache with a fresher snapshot, which we must NOT clobber.
        // useAppGroup() relies on this too: it fills the cache before it deletes the old file,
        // so a read that finds the file gone always finds the cache filled.
        cacheRef.compareAndSet(null, fromDisk)

        // Look up against the freshest known map. If a concurrent write landed during
        // our disk read, `cache` is now non-null and newer; prefer it. Otherwise use
        // the disk snapshot we just published.
        val authoritative = cache ?: fromDisk
        return authoritative["$sessionIdentifier:$taskIdentifier"]
    }

    /**
     * Remove an entry after the delegate has finished processing the
     * completion. Safe to call when the key is absent (no-op).
     */
    suspend fun remove(sessionIdentifier: String, taskIdentifier: Long) = mutex.withLock {
        val state = readUnlocked()
        val key = "$sessionIdentifier:$taskIdentifier"
        if (key !in state.entries) return@withLock
        val updated = state.copy(entries = state.entries - key)
        writeUnlocked(updated)
        cache = updated.entries
    }

    /**
     * Sweep entries older than [maxAgeMs]. Call from cold-launch path so
     * abandoned entries (user cancelled the download by uninstalling +
     * reinstalling the app, or the file was deleted out from under us)
     * don't accumulate forever.
     */
    suspend fun sweepStale(maxAgeMs: Long, nowMs: Long) = mutex.withLock {
        val state = readUnlocked()
        val cutoff = nowMs - maxAgeMs
        val survivors = state.entries.filter { it.value.createdAtMs >= cutoff }
        if (survivors.size == state.entries.size) return@withLock
        Logger.i(
            LogTags.WORKER,
            "BackgroundDownloadStateStore: swept ${state.entries.size - survivors.size} stale entries " +
                "(older than ${maxAgeMs}ms)"
        )
        val updated = state.copy(entries = survivors)
        writeUnlocked(updated)
        cache = updated.entries
    }

    /**
     * Test-only: clear the store. Production callers should use [remove] for
     * specific entries; truncating wholesale would lose in-flight downloads.
     */
    suspend fun clearForTest() = mutex.withLock {
        writeUnlocked(StateFile())
        cache = emptyMap()
    }

    /**
     * Test-only: simulate the cold-launch scenario by dropping the in-memory cache.
     * The next [getSync] call must re-read the JSON file from disk. Production code
     * should never call this — the cache is automatically invalidated on every write.
     */
    fun invalidateInMemoryCacheForTest() {
        cache = null
        resolvedDir.value = null
    }

    /** Test-only: back to the private directory, as on a fresh install. */
    suspend fun resetLocationForTest() = mutex.withLock {
        privateDir.URLByAppendingPathComponent(APP_GROUP_FILENAME)
            ?.let { NSFileManager.defaultManager.removeItemAtURL(it, null) }
        resolvedDir.value = null
        cache = null
    }

    private fun ensureCacheLoaded() {
        if (cache == null) {
            cache = readUnlocked().entries
        }
    }

    // ── internals (must be called under [mutex]) ──────────────────────────

    private fun readUnlocked(): StateFile = readFrom(stateFileURL)

    private fun readFrom(file: NSURL): StateFile {
        val fm = NSFileManager.defaultManager
        val path = file.path ?: return StateFile()
        if (!fm.fileExistsAtPath(path)) return StateFile()
        return try {
            val raw = NSString.stringWithContentsOfURL(
                file,
                encoding = NSUTF8StringEncoding,
                error = null,
            ) ?: return StateFile()
            val parsed: StateFile = json.decodeFromString(raw as String)
            if (parsed.schemaVersion > CURRENT_SCHEMA_VERSION) {
                Logger.w(
                    LogTags.WORKER,
                    "BackgroundDownloadStateStore: file schemaVersion=${parsed.schemaVersion} > " +
                        "current=$CURRENT_SCHEMA_VERSION — running on a downgrade. Reading entries " +
                        "anyway via ignoreUnknownKeys=true; unknown fields are dropped."
                )
            }
            parsed
        } catch (e: Exception) {
            // Self-heal: a corrupt file (truncated write, disk error) should not block all
            // future downloads. Surface as warning, reset to empty. In-flight downloads
            // whose entry was in the corrupt file will be orphaned — that's the price of
            // self-healing; logging makes it observable.
            Logger.w(
                LogTags.WORKER,
                "BackgroundDownloadStateStore: corrupt state file — resetting to empty. " +
                    "Any in-flight downloads will not be reattached. Error: ${e.messageWithoutInput()}"
            )
            StateFile()
        }
    }

    private fun writeUnlocked(state: StateFile) {
        if (!writeTo(stateFileURL, state)) {
            Logger.e(
                LogTags.WORKER,
                "BackgroundDownloadStateStore: writeToURL returned false — state not persisted. " +
                    "Subsequent cold-launch completions may orphan their downloaded files."
            )
        }
    }

    private fun writeTo(file: NSURL, state: StateFile): Boolean =
        writeText(file, json.encodeToString(StateFile.serializer(), state))

    private fun writeText(file: NSURL, text: String): Boolean {
        val data = NSString.create(string = text).dataUsingEncoding(NSUTF8StringEncoding)
            ?: error("Could not encode state file as UTF-8")
        // atomically=true writes a temp file and renames it: power loss mid-write keeps the
        // previous version.
        return data.writeToURL(file, atomically = true)
    }
}
