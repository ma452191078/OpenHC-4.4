package io.github.gcbond.openhc.diagnostics

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 诊断日志文件的组成（纯逻辑，JVM 单元测试覆盖）：文件名、开头的说明和摘要、各段的标题。 */
internal object DiagnosticsReport {
    /** 存到「下载」里的子文件夹名。 */
    const val FOLDER = "OpenHC"

    private const val MAX_STACK_CHARS = 128 * 1024
    private const val MAX_CRASH_SECTION_CHARS = 256 * 1024

    /** [timestamp] 形如 `20261122-201530`。 */
    fun fileName(timestamp: String): String = "openhc-diagnostics-$timestamp.txt"

    /** 文件开头：一段说明，再一行一项的摘要（项目：值）。 */
    fun header(facts: List<Pair<String, String>>): String = buildString {
        append("OpenHC 诊断日志\n")
        append("只有 OpenHC 自己的运行记录：不含连接密钥和 WiFi 密码，手机、车机的蓝牙和网卡地址只留首尾几位。\n")
        append("报告问题时把整个文件附上即可。\n\n")
        for ((name, value) in facts) append(name).append("：").append(value.ifBlank { "（空）" }).append('\n')
    }

    fun section(title: String): String = "\n===== $title =====\n"

    /**
     * 导出前逐行处理：完整的蓝牙 / 网卡地址只留首尾几位（和 OpenHC 自己打日志时的写法一样）。OpenHC 自己本来就不打完整地址，
     * 这里兜住系统在本进程里打的日志（各家车机系统打什么不一定）。占位地址（全 0、02:00:00:00:00:00、全 f）不认人，原样留着。
     */
    fun redact(line: String): String = MAC.replace(line) { m ->
        val mac = m.value
        if (mac.lowercase() in KEEP) mac else mac.substring(0, 2) + ":**:**:**:" + mac.substring(12)
    }

    /**
     * 这一行（`logcat -v threadtime` 格式）是不是 [pid] 这个进程打的。不是日志行的（例如「--------- beginning of main」）算是。
     * 安卓 7.0 以下 logcat 不能按进程号过滤，靠这个保证只记本进程的日志（不依赖系统只给应用看自己日志的限制）。
     */
    fun fromProcess(line: String, pid: String): Boolean {
        val m = THREADTIME_PID.find(line) ?: return true
        return m.groupValues[1] == pid
    }

    /** 崩溃记录里的时间戳，和运行日志保持同一种格式。 */
    fun stamp(time: Date = Date()): String =
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(time)

    /** 异常与 cause 链全部展开；超长时截断，避免崩溃循环把诊断文件撑爆。 */
    fun appendStackTrace(out: StringBuilder, throwable: Throwable, maxChars: Int = MAX_STACK_CHARS) {
        val start = out.length
        var current: Throwable? = throwable
        val seen = HashSet<Throwable>()
        while (current != null && seen.add(current)) {
            if (out.length - start >= maxChars) {
                out.append("……堆栈过长，已截断\n")
                return
            }
            if (current !== throwable) out.append("Caused by: ")
            out.append(current.javaClass.name)
            current.message?.let { out.append(": ").append(it) }
            out.append('\n')
            for (element in current.stackTrace) {
                out.append("\tat ").append(element).append('\n')
                if (out.length - start >= maxChars) break
            }
            current = current.cause
        }
    }

    /**
     * 从 crash/main 缓冲里保留与本应用有关的崩溃块。
     *
     * 4.4 的 logcat 没有 --pid，且 crash buffer 常常不存在；main buffer 又混着全车日志。
     * 因此按「FATAL / AndroidRuntime / DEBUG」起始的崩溃块截取，只保留包含本进程 PID、包名，
     * 或属于 native tombstone 的段落，避免把其他应用的崩溃写进报告。
     */
    fun extractSystemCrashes(text: String, ownPid: String, packageName: String): String {
        if (text.isBlank()) return ""
        val lines = text.replace("\r\n", "\n").split('\n')
        val result = StringBuilder()
        var block = ArrayList<String>()

        fun flushBlock() {
            if (block.isEmpty()) return
            // 只看块首：后面的普通日志可能正好是本进程打的，不能据此把别人的崩溃算到自己头上。
            val belongsToUs = block.take(40).any { line ->
                line.contains(packageName) ||
                    THREADTIME_PID.find(line)?.groupValues?.get(1) == ownPid ||
                    NATIVE_PID.find(line)?.groupValues?.get(1) == ownPid
            }
            if (belongsToUs) {
                for (line in block) {
                    if (result.length >= MAX_CRASH_SECTION_CHARS) break
                    result.append(line).append('\n')
                }
            }
            block = ArrayList()
        }

        for (line in lines) {
            if (line.startsWith("--------- beginning of")) {
                flushBlock()
                continue
            }
            if (CRASH_START.containsMatchIn(line)) {
                val tag = THREADTIME_TAG.find(line)?.groupValues?.get(1)?.trim()
                val nativeContinuation = block.isNotEmpty() &&
                    block.first().contains("Fatal signal") && tag in NATIVE_TAGS
                if (!nativeContinuation) flushBlock()
                block.add(line)
                continue
            }
            if (block.isNotEmpty()) {
                val tag = THREADTIME_TAG.find(line)?.groupValues?.get(1)?.trim()
                if (tag != null && tag !in CRASH_TAGS) {
                    flushBlock()
                    continue
                }
                block.add(line)
                if (block.size > 300) flushBlock()
            }
        }
        flushBlock()
        return result.toString().trim()
    }

    private val CRASH_START = Regex(
        "FATAL EXCEPTION|E/AndroidRuntime: FATAL|E AndroidRuntime: FATAL|Fatal signal|" +
            "signal \\d+ \\(SIG|tombstone|Build fingerprint|\\*\\*\\* \\*\\*\\* \\*\\*\\*",
    )
    private val NATIVE_PID = Regex("\\bpid:\\s*(\\d+)\\b")
    private val CRASH_TAGS = setOf("AndroidRuntime", "DEBUG", "libc", "linker", "tombstoned", "art")
    private val NATIVE_TAGS = setOf("DEBUG", "libc", "linker", "tombstoned")

    private val THREADTIME_PID = Regex("^\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d+\\s+(\\d+)\\s+\\d+\\s")
    private val THREADTIME_TAG = Regex(
        "^\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d+\\s+\\d+\\s+\\d+\\s+[VDIWEF]\\s+([^:]+):",
    )

    /** 冒号分隔的 6 段地址；前后紧挨着别的十六进制段的不算（例如更长的 IPv6 地址）。 */
    private val MAC = Regex("(?<![0-9A-Fa-f])(?<![0-9A-Fa-f]:)[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}(?!:?[0-9A-Fa-f])")

    private val KEEP = setOf("00:00:00:00:00:00", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")
}
