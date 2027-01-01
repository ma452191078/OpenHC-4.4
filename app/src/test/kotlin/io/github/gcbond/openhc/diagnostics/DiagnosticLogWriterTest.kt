package io.github.gcbond.openhc.diagnostics

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiagnosticLogWriterTest {
    private class CountingSink(file: File, append: Boolean) : OutputStream() {
        private val delegate = FileOutputStream(file, append)
        var writeCalls = 0
        var flushCalls = 0
        var bytesWritten = 0L

        override fun write(b: Int) {
            delegate.write(b)
            writeCalls++
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            writeCalls++
            bytesWritten += len
        }

        override fun flush() {
            flushCalls++
            delegate.flush()
        }

        override fun close() = delegate.close()
    }

    private fun tempFolder() = Files.createTempDirectory("openhc-logw-test").toFile().apply { deleteOnExit() }

    private fun newWriter(
        dir: File,
        sinks: MutableList<CountingSink>,
        maxFileBytes: Long = 1024 * 1024,
        flushBytes: Long = 4096,
        now: MutableList<Long> = mutableListOf(10_000L),
    ) = DiagnosticLogWriter(
        folder = dir,
        currentName = "log.txt",
        previousName = "log.1.txt",
        maxFileBytes = maxFileBytes,
        flushBytes = flushBytes,
        flushIntervalMs = 1_000L,
        nowMs = { now[0] },
        streamOpener = { f, append -> CountingSink(f, append).also { sinks += it } },
    )

    @Test
    fun shortLinesAreBatchedInsteadOfFlushedOneByOne() {
        val dir = tempFolder()
        val sinks = mutableListOf<CountingSink>()
        val writer = newWriter(dir, sinks)

        repeat(20) { writer.append("短日志第 $it 行 abcdefghijklmnopqrstuvwxyz") }

        // 总量未达字节阈值、时间未推进：不应该每行 flush 或写底层流。
        assertEquals(0, sinks.sumOf { it.flushCalls }, "不应再每行 flush")
        assertEquals(0, sinks.sumOf { it.writeCalls }, "小批量日志应留在内存缓冲中")

        writer.flush()
        assertTrue(sinks.sumOf { it.flushCalls } in 1..2, "显式 flush 只产生一次底层刷写")
        assertEquals(20, File(dir, "log.txt").readLines().size)
    }

    @Test
    fun explicitFlushPersistsBufferedLinesForExport() {
        val dir = tempFolder()
        val sinks = mutableListOf<CountingSink>()
        val writer = newWriter(dir, sinks)

        writer.append("第一行")
        writer.append("第二行 中文 UTF-8")
        val file = File(dir, "log.txt")
        assertTrue(!file.isFile || file.length() == 0L, "导出前未 flush 时文件还未落盘")

        writer.flush()
        assertEquals(listOf("第一行", "第二行 中文 UTF-8"), file.readLines(Charsets.UTF_8))
    }

    @Test
    fun intervalAndByteThresholdsTriggerFlush() {
        val dir = tempFolder()
        val sinks = mutableListOf<CountingSink>()
        val now = mutableListOf(10_000L)
        val writer = newWriter(dir, sinks, flushBytes = 1024, now = now)

        writer.append("a".repeat(100))
        assertEquals(0, sinks.sumOf { it.flushCalls })

        now[0] += 1_000L
        writer.append("b".repeat(10)) // 时间间隔满 1s -> 触发落盘
        assertTrue(sinks.sumOf { it.flushCalls } >= 1, "间隔到期应触发落盘")

        val before = sinks.sumOf { it.flushCalls }
        writer.append("c".repeat(1_200)) // 超字节阈值 -> 触发落盘
        assertTrue(sinks.sumOf { it.flushCalls } > before, "超过字节阈值应触发落盘")
    }

    @Test
    fun rotationPreservesUnflushedTailAndKeepsConsecutiveOrder() {
        val dir = tempFolder()
        val sinks = mutableListOf<CountingSink>()
        val writer = newWriter(dir, sinks, maxFileBytes = 200, flushBytes = 64 * 1024)

        val all = (0 until 40).map { "line-$it-" + "x".repeat(24) }
        all.forEach { writer.append(it) }
        writer.flush()

        val prev = File(dir, "log.1.txt").readLines(Charsets.UTF_8)
        val cur = File(dir, "log.txt").readLines(Charsets.UTF_8)
        assertTrue(prev.isNotEmpty() && cur.isNotEmpty())
        val combined = prev + cur
        assertEquals(all.takeLast(combined.size), combined, "换卷后两段文件应构成按顺序的连续末尾片段")
        assertTrue(cur.last() == all.last())
    }
}
