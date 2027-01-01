package io.github.gcbond.openhc.diagnostics

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Process
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 把本应用自己的日志一直记进私有目录（「导出诊断日志」用）。车机的日志缓冲常常只有 256 KB、全车共用，
 * 事后再读早就被冲掉了，所以要边跑边记。
 *
 * - 起一个 `logcat` 子进程：普通应用本来就只读得到自己的日志，安卓 7.0 起再按本进程号过滤一遍；
 *   经 [DiagnosticLogWriter] 批量缓冲写进 [CURRENT]（导出/上传前显式 [flush]），满 [MAX_FILE_BYTES] 换成 [PREVIOUS]（旧的删掉），最多两份。
 * - 启动时把系统崩溃缓冲里本应用的记录存进 [CRASH] / [SYSTEM_CRASH]；4.4 没有 crash buffer 时从 main 缓冲筛选。
 * - [installCrashHandler] 另把 Java 未捕获异常同步追加到 [JAVA_CRASH]，不依赖系统 crash buffer。
 * - `logcat` 子进程意外退出时隔几秒重启，最多 [MAX_RESTARTS] 次；起不来就不记（不影响别的功能）。
 *
 * 线程：自己的后台线程写文件；[flush] 和读文件的方法可在任意线程调。
 */
internal object LogRecorder {
    private const val TAG = "OpenHC-Diag"
    const val DIR = "diagnostics"
    const val CURRENT = "log.txt"
    const val PREVIOUS = "log.1.txt"

    /** 会话关键事件独立持久化文件（两卷，单卷 512KB）：避免被音频/视频/导航日志刷屏挤掉早期握手。 */
    const val KEY_CURRENT = "key-events.txt"
    const val KEY_PREVIOUS = "key-events.1.txt"
    const val MAX_KEY_FILE_BYTES = 512L * 1024L

    /** 旧版本沿用的系统崩溃缓冲文件名；现在仍会导出，但不再覆盖它。 */
    const val CRASH = "crash.txt"

    /** 应用自己捕获的 Java 未捕获异常；与系统 crash buffer 分开，避免下一次启动时被覆盖。 */
    const val JAVA_CRASH = "java-crash.txt"
    const val JAVA_CRASH_PREVIOUS = "java-crash.1.txt"

    /** 本次启动读到的系统崩溃缓冲（安卓 4.4 多数没有这个 buffer）。 */
    const val SYSTEM_CRASH = "system-crash.txt"
    private const val PID_FILE = "last-pid"
    const val MAX_FILE_BYTES = 1L * 1024 * 1024
    private const val MAX_CRASH_BYTES = 256 * 1024
    private const val MAX_JAVA_CRASH_FILE_BYTES = 512 * 1024
    private const val MAX_RESTARTS = 20
    private const val RESTART_DELAY_MS = 5_000L

    /** 周期兜底 flush 间隔：日志静默期也保证最多 1 秒内的日志落盘；高频日志由字节阈值提前触发。 */
    private const val PERIODIC_FLUSH_MS = 1_000L

    private val lock = Any()

    @Volatile
    private var dir: File? = null
    @Volatile
    private var previousPid: String? = null
    private var logWriter: DiagnosticLogWriter? = null
    private var keyWriter: DiagnosticLogWriter? = null
    private val keyFilter = KeyEventFilter()
    private val keyTimeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var flushExecutor: ScheduledExecutorService? = null

    /** 开始记（应用启动时调一次；再调不做什么）。 */
    fun start(context: Context) {
        synchronized(lock) {
            if (dir != null) return
            val folder = logFolder(context)
            dir = folder
            previousPid = try {
                File(folder, PID_FILE).takeIf { it.isFile }?.readText(Charsets.US_ASCII)?.trim()?.takeIf { it.isNotEmpty() }
            } catch (e: IOException) {
                null
            }
            try {
                File(folder, PID_FILE).writeText(Process.myPid().toString(), Charsets.US_ASCII)
            } catch (e: IOException) {
                // 记不下上次 PID 时，Java 崩溃仍可靠包名识别，只是 native 崩溃可能认不出来。
            }
        }
        val thread = Thread({ run() }, "OpenHC-LogRecorder")
        thread.isDaemon = true
        thread.start()
    }

    /**
     * 公共「下载/OpenHC」文件夹（车主在文件管理器里直接能看到）。只在安卓 5.0 及以下用：那时写公共目录只要清单里的
     * WRITE_EXTERNAL_STORAGE，不用运行时申请。6.0 起要运行时权限，这里不处理，返回 null，走应用自己的外部目录。
     */
    internal fun downloadsFolder(): File? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) return null
        return try {
            val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DiagnosticsReport.FOLDER)
            if ((folder.isDirectory || folder.mkdirs()) && folder.canWrite()) folder else null
        } catch (e: RuntimeException) {
            null
        }
    }

    /** 日志放的文件夹：能写公共「下载/OpenHC」就放那里，否则放应用自己的外部目录（再不行用内部目录）。 */
    private fun logFolder(context: Context): File {
        downloadsFolder()?.let { return it }
        val external = context.getExternalFilesDir(null)?.let { File(it, DIR) }
        if (external != null && (external.isDirectory || external.mkdirs())) return external
        return File(context.filesDir, DIR).apply { mkdirs() }
    }

    /** 现有的日志文件，旧的在前。 */
    fun logFiles(): List<File> {
        val d = dir ?: return emptyList()
        return listOf(File(d, PREVIOUS), File(d, CURRENT)).filter { it.isFile }
    }

    /** 会话关键事件文件，旧的在前。 */
    fun keyEventFiles(): List<File> {
        val d = dir ?: return emptyList()
        return listOf(File(d, KEY_PREVIOUS), File(d, KEY_CURRENT)).filter { it.isFile && it.length() > 0L }
    }

    /** 所有崩溃证据：应用自记的 Java 异常优先，其次系统 crash 缓冲和 native 崩溃片段。 */
    fun crashFiles(): List<File> {
        val d = dir ?: return emptyList()
        return listOf(JAVA_CRASH, JAVA_CRASH_PREVIOUS, CRASH, SYSTEM_CRASH)
            .map { File(d, it) }
            .filter { it.isFile && it.length() > 0 }
    }

    /**
     * 安装 Java 未捕获异常处理器。必须在 [start] 拿到日志目录之后调用。
     * 只记录，不吞异常：写完仍交给原来的处理器，系统照常弹「已停止运行」并退出。
     */
    fun installCrashHandler() {
        val d = dir ?: return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeJavaCrash(d, thread, throwable)
            } catch (ignored: Throwable) {
                // 崩溃路径上不能再因为写日志失败而改变原有行为。
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** 崩溃线程往往是协议/音频线程，不能等后台 logcat 落盘；这里直接同步追加写。 */
    private fun writeJavaCrash(d: File, thread: Thread, throwable: Throwable) {
        val file = File(d, JAVA_CRASH)
        if (file.isFile && file.length() > MAX_JAVA_CRASH_FILE_BYTES) {
            val old = File(d, JAVA_CRASH_PREVIOUS)
            old.delete()
            file.renameTo(old)
        }
        val report = buildString {
            append('\n')
            append("===== ").append(DiagnosticsReport.stamp()).append(" Java 未捕获异常 =====").append('\n')
            append("进程 ").append(Process.myPid())
            append("，线程 ").append(thread.name).append("（id=").append(thread.id).append("）\n")
            append("OpenHC ").append(io.github.gcbond.openhc.BuildConfig.VERSION_NAME)
            append("（").append(io.github.gcbond.openhc.BuildConfig.VERSION_CODE).append("，")
            append(io.github.gcbond.openhc.BuildConfig.BUILD_TYPE).append("）\n")
            append("Android ").append(Build.VERSION.RELEASE).append("（API ").append(Build.VERSION.SDK_INT).append("）")
            append("，").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
            DiagnosticsReport.appendStackTrace(this, throwable)
        }
        FileOutputStream(file, true).use { out ->
            out.write(report.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
    }

    /** 把还在缓冲里的日志写进文件（导出/上传前与周期兜底定时器调用）。 */
    fun flush() {
        logWriter?.flush()
        keyWriter?.flush()
    }

    /** 显式记录一条关键生命周期事件到关键事件文件（不依赖 logcat 行过滤）。 */
    fun event(text: String) {
        val stamp = synchronized(keyTimeFormat) { keyTimeFormat.format(Date()) }
        keyWriter?.append(keyFilter.formatForStore("$stamp [关键事件] $text"))
    }

    private fun run() {
        saveCrashBuffer()
        synchronized(lock) {
            val d = dir
            if (d != null && logWriter == null) {
                logWriter = DiagnosticLogWriter(d, CURRENT, PREVIOUS, MAX_FILE_BYTES, flushIntervalMs = PERIODIC_FLUSH_MS)
            }
            if (d != null && keyWriter == null) {
                keyWriter = DiagnosticLogWriter(
                    d,
                    KEY_CURRENT,
                    KEY_PREVIOUS,
                    MAX_KEY_FILE_BYTES,
                    flushBytes = 32 * 1024,
                    flushIntervalMs = PERIODIC_FLUSH_MS,
                )
            }
            if (flushExecutor == null && logWriter != null) {
                val executor = Executors.newSingleThreadScheduledExecutor { r ->
                    Thread(r, "OpenHC-LogFlush").apply { isDaemon = true }
                }
                executor.scheduleWithFixedDelay(
                    { try { logWriter?.flush(); keyWriter?.flush() } catch (_: Exception) { /* 兜底不抛 */ } },
                    PERIODIC_FLUSH_MS,
                    PERIODIC_FLUSH_MS,
                    TimeUnit.MILLISECONDS,
                )
                flushExecutor = executor
            }
        }
        mark("进程 ${Process.myPid()} 开始记录")
        var restarts = 0
        while (true) {
            val why = pump(tailOnly = restarts > 0)
            if (restarts >= MAX_RESTARTS) {
                mark("logcat 退出了（$why），已经重启 $MAX_RESTARTS 次，不再记")
                return
            }
            restarts++
            mark("logcat 退出了（$why），${RESTART_DELAY_MS / 1000} 秒后重启")
            try {
                Thread.sleep(RESTART_DELAY_MS)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    /** 跑一个 `logcat` 直到它退出，返回退出原因。[tailOnly]：重启时只接着记新日志，不把缓冲里的旧行再记一遍。 */
    private fun pump(tailOnly: Boolean): String {
        val command = mutableListOf("logcat", "-v", "threadtime")
        // 4.4 fork：-T 选项是安卓 5 起 logcat 才认；更早的系统带上它 logcat 起不来（会反复重启后放弃记录），
        // 5 以下重启时不带它，把缓冲里还没冲掉的旧行再记一遍（只是重复，无害）。
        if (tailOnly && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) command += listOf("-T", "1")
        val ownPid = Process.myPid().toString()
        // 安卓 7.0 起 logcat 自己按进程号过滤；更早的系统逐行看进程号（[DiagnosticsReport.fromProcess]）。
        val filterLines = Build.VERSION.SDK_INT < Build.VERSION_CODES.N
        if (!filterLines) command += "--pid=$ownPid"
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: IOException) {
            Log.w(TAG, "起不来 logcat，诊断日志不记：${e.message}")
            return "起不来：${e.message}"
        }
        try {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (filterLines && !DiagnosticsReport.fromProcess(line, ownPid)) continue
                    write(line)
                }
            }
        } catch (e: IOException) {
            return "读失败：${e.message}"
        } finally {
            process.destroy()
        }
        return "输出结束"
    }

    private fun write(line: String) {
        logWriter?.append(line)
        try {
            val now = System.currentTimeMillis()
            if (keyFilter.accept(line, now)) keyWriter?.append(keyFilter.formatForStore(line))
        } catch (_: RuntimeException) {
            // 关键事件筛选失败不影响主日志记录。
        }
    }

    private fun mark(text: String) {
        val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        write("===== $time OpenHC 诊断记录：$text =====")
    }

    /**
     * 启动时读一次系统崩溃记录。
     *
     * - crash buffer 存在时：整段保存（系统通常已经只给本应用的记录）。
     * - crash buffer 不存在（不少 4.4 ROM 没有 /dev/log/crash）或为空时：再读 main buffer，
     *   只筛出本进程的 Java 崩溃与 native tombstone。
     * 读失败时不删除已有文件：那次失败只说明这次读不到，不代表历史崩溃不存在。
     */
    private fun saveCrashBuffer() {
        val d = dir ?: return
        val crashText = readLogcatBuffer("crash")
        if (crashText != null && crashText.isNotBlank() && !crashText.trimStart().startsWith("logcat:")) {
            writeCrashSnapshot(File(d, CRASH), "系统 crash 缓冲", crashText)
            return
        }
        val mainText = readLogcatBuffer("main") ?: return
        val extracted = DiagnosticsReport.extractSystemCrashes(
            mainText,
            // main 缓冲里是上一个进程的 PID；本次 PID 只用于兜底。
            previousPid ?: Process.myPid().toString(),
            io.github.gcbond.openhc.BuildConfig.APPLICATION_ID,
        )
        if (extracted.isNotBlank()) {
            writeCrashSnapshot(File(d, SYSTEM_CRASH), "系统 main 缓冲中的本应用崩溃片段", extracted)
        }
    }

    /** 读一个 logcat buffer；进程起不来或读失败返回 null，和「缓冲为空」区分开。 */
    private fun readLogcatBuffer(buffer: String): String? {
        val out = StringBuilder()
        return try {
            val process = ProcessBuilder("logcat", "-d", "-b", buffer, "-v", "threadtime")
                .redirectErrorStream(true)
                .start()
            try {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        out.append(line).append('\n')
                        // main 缓冲可能远大于上限：只保留末尾，最近的崩溃才不会被截掉。
                        if (out.length > MAX_CRASH_BYTES * 2) {
                            out.delete(0, out.length - MAX_CRASH_BYTES)
                        }
                    }
                }
            } finally {
                process.destroy()
            }
            if (out.length <= MAX_CRASH_BYTES) out.toString() else out.substring(out.length - MAX_CRASH_BYTES)
        } catch (e: IOException) {
            null
        }
    }

    private fun writeCrashSnapshot(file: File, source: String, text: String) {
        try {
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            file.writeText("（$time 应用启动时读到的$source）\n${text.trim()}\n", Charsets.UTF_8)
        } catch (e: IOException) {
            // 存不下就算了。
        }
    }
}
