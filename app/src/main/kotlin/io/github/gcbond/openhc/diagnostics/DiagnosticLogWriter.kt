package io.github.gcbond.openhc.diagnostics

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * 诊断日志的批量缓冲写入器（纯 JVM、无 Android 依赖，便于单测精确统计底层写盘与 flush 次数）。
 *
 * - 每行只做一次 UTF-8 编码，写进 [BUFFER_BYTES] 内存缓冲流；字节数直接取编码结果长度，不再二次编码估算。
 * - 触发底层落盘的条件：累计未落盘字节达 [flushBytes]、距上次落盘满 [flushIntervalMs]、换卷，
 *   或外部主动调用 [flush]（导出/上传前必调）。配合 [LogRecorder] 的周期定时任务，日志静默期也能在间隔内落盘。
 * - 换卷前先 flush + close 旧文件再改名，缓冲里尚未落盘的日志不会丢。
 */
internal class DiagnosticLogWriter(
    private val folder: File,
    private val currentName: String,
    private val previousName: String,
    private val maxFileBytes: Long,
    private val flushBytes: Long = 16 * 1024,
    private val flushIntervalMs: Long = 1_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val streamOpener: (File, Boolean) -> OutputStream = { file, append -> FileOutputStream(file, append) },
) {
    private val lock = Any()
    private var out: BufferedOutputStream? = null
    private var written = 0L
    private var unflushed = 0L
    private var lastFlushMs = nowMs()

    fun append(line: String) {
        synchronized(lock) {
            try {
                if (out == null) openLocked()
                val target = out ?: return
                val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
                target.write(bytes)
                written += bytes.size
                unflushed += bytes.size
                val now = nowMs()
                if (unflushed >= flushBytes || now - lastFlushMs >= flushIntervalMs) flushLocked()
                if (written >= maxFileBytes) rotateLocked()
            } catch (e: IOException) {
                // 写满或文件异常：丢这一行，保留 writer 下一行再试（与原有容错一致）。
            }
        }
    }

    fun flush() {
        synchronized(lock) { flushLocked() }
    }

    private fun flushLocked() {
        val target = out ?: return
        try {
            target.flush()
            unflushed = 0L
            lastFlushMs = nowMs()
        } catch (e: IOException) {
            // 写不进去时忽略，后续追加或导出时会重试。
        }
    }

    private fun openLocked() {
        val file = File(folder, currentName)
        if (!folder.isDirectory) folder.mkdirs()
        written = if (file.isFile) file.length() else 0L
        unflushed = 0L
        lastFlushMs = nowMs()
        out = try {
            BufferedOutputStream(streamOpener(file, true), BUFFER_BYTES)
        } catch (e: IOException) {
            null
        }
        if (out != null && written >= maxFileBytes) rotateLocked()
    }

    private fun rotateLocked() {
        val old = out
        out = null
        try {
            old?.flush()
        } catch (e: IOException) {
            // 继续关旧文件换卷。
        }
        try {
            old?.close()
        } catch (e: IOException) {
            // 继续换卷。
        }
        unflushed = 0L
        val prev = File(folder, previousName)
        prev.delete()
        File(folder, currentName).renameTo(prev)
        written = 0L
        lastFlushMs = nowMs()
        out = try {
            BufferedOutputStream(streamOpener(File(folder, currentName), false), BUFFER_BYTES)
        } catch (e: IOException) {
            null
        }
    }

    private companion object {
        const val BUFFER_BYTES = 32 * 1024
    }
}
