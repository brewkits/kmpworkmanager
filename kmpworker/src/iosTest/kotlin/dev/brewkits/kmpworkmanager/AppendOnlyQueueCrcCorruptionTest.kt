@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.AppendOnlyQueue
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.runBlocking
import platform.Foundation.*
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression net for the v2.5.0 QA-review-found bug: CRC corruption in the middle of
 * the queue file caused a **full reset** (wiping every pending task) instead of a
 * **precise truncate** at the corruption point (which would preserve all valid
 * records up to the corruption).
 *
 * Sequence pre-fix:
 *  1. `readSingleRecordWithValidation` catches `CorruptQueueException`, sets
 *     `isQueueCorrupt = true`, sets `corruptionOffset = recordStartOffset` (correct
 *     precise offset), returns null.
 *  2. `readLineAtIndex` returns the null.
 *  3. `dequeue`'s `item == null` branch enters the `cacheValid && containsKey` path
 *     and **unconditionally overwrites** `corruptionOffset = 0UL`.
 *  4. Next dequeue triggers `truncateAtCorruptionPoint`, which sees offset ≤ headerSize
 *     and calls `resetQueueInternal()` — full reset.
 *
 * Post-fix: `dequeue`'s null-handling has an `else if (isQueueCorrupt)` branch that
 * preserves the precise offset set by the validator. Only the "external truncate/replace"
 * scenario (read returned null WITHOUT setting `isQueueCorrupt`) keeps the full-reset
 * behaviour.
 */
@OptIn(ExperimentalForeignApi::class)
class AppendOnlyQueueCrcCorruptionTest {

    private lateinit var queue: AppendOnlyQueue
    private lateinit var testDirectoryURL: NSURL

    @BeforeTest
    fun setup() {
        Logger.setMinLevel(Logger.Level.ERROR)
        val tempDir = platform.Foundation.NSTemporaryDirectory()
        val testDirName = "kmp_crc_${NSDate().timeIntervalSince1970()}_${(0..999999).random()}"
        testDirectoryURL = NSURL.fileURLWithPath("$tempDir$testDirName")
        NSFileManager.defaultManager.createDirectoryAtURL(
            testDirectoryURL,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
        queue = AppendOnlyQueue(testDirectoryURL)
    }

    @AfterTest
    fun tearDown() {
        Logger.setMinLevel(Logger.Level.VERBOSE)
        queue.shutdown()
        NSFileManager.defaultManager.removeItemAtURL(testDirectoryURL, error = null)
    }

    @Test
    fun crcCorruption_costsOnlyTheDamagedRecord() = runBlocking<Unit> {
        // Setup: 5 valid records.
        repeat(5) { queue.enqueue("record-$it") }
        assertEquals(5, queue.getSize())

        // Dequeue the first two so head pointer advances past them.
        assertEquals("record-0", queue.dequeue())
        assertEquals("record-1", queue.dequeue())

        // Now corrupt the CRC of record-2 by overwriting a byte in its CRC field.
        // Binary format: [magic:4][version:4] header, then per record
        // [length:4][data:length][crc:4][\n:1]. We don't need to be precise about
        // which exact byte to flip — any byte in the CRC of record-2 makes the CRC
        // mismatch and triggers the bug path.
        corruptRecordCrcAtHeadOffset()

        // Until 3.5.2 everything after a damaged record was thrown away with it. Only that record
        // is lost now.
        queue.enqueue("later")
        assertEquals(listOf("record-3", "record-4", "later"), List(3) { queue.dequeue() })
        assertEquals(null, queue.dequeue())
    }

    /**
     * Overwrite a byte in the CRC field of the record currently at the head pointer.
     * Reads the file, seeks to a known-CRC-byte position, writes a wrong byte.
     *
     * We don't track exact offsets; instead we find the FIRST record byte boundary
     * after the 8-byte header + length field, then poke a byte 5 bytes after the
     * record's length-field start (which is inside the CRC area for a 1-byte-long
     * record; for longer records, it lands in the data, which also fails CRC).
     * Either way the CRC mismatches.
     */
    private fun corruptRecordCrcAtHeadOffset() {
        val queueFileURL = testDirectoryURL.URLByAppendingPathComponent("queue.jsonl")!!
        val handle = NSFileHandle.fileHandleForWritingToURL(queueFileURL, null) ?: return
        try {
            // Seek into the middle of the third record's data area. Records 0 and 1 have
            // been dequeued (head=2). Approximate offset: 8 (header) + 2 records × ~25
            // bytes each ≈ 58. Just flip byte at offset 50 — within record 1 or 2's
            // payload, guaranteed CRC mismatch on read.
            handle.seekToFileOffset(50uL)
            val poison = ubyteArrayOf(0xFFu).toByteArray()
            val ns = poison.toNSData()
            handle.writeData(ns)
        } finally {
            handle.closeFile()
        }
    }

    private fun ByteArray.toNSData(): NSData {
        if (this.isEmpty()) return NSData()
        return this.usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), this.size.toULong())
        }
    }

    @Test
    fun externalTruncate_stillTriggersFullReset() = runBlocking<Unit> {
        // The pre-fix code's only correct scenario was "file externally truncated/replaced
        // — null read with no CorruptQueueException set". Post-fix keeps that behaviour.
        // We exercise it by enqueueing some records, then externally truncating the file
        // to size 0, then dequeuing. The queue must reset cleanly and accept new records.
        repeat(3) { queue.enqueue("ext-$it") }
        assertEquals("ext-0", queue.dequeue())

        // External truncate: delete and recreate empty.
        val queueFileURL = testDirectoryURL.URLByAppendingPathComponent("queue.jsonl")!!
        NSFileManager.defaultManager.removeItemAtURL(queueFileURL, null)

        // Dequeue may return null and trigger the "externally replaced" reset path.
        // Post-fix: the cache contains an offset for the head index, validator was NOT
        // called (file is gone, so file-not-found path returns early), so isQueueCorrupt
        // stays false and the original full-reset branch fires.
        repeat(3) { queue.dequeue() }  // drain whatever the recovery flow produces

        // After recovery: queue is empty and ready to accept new work.
        queue.enqueue("recovery-test")
        assertEquals("recovery-test", queue.dequeue())
    }
}
