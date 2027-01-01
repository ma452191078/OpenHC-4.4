package io.github.gcbond.openhc.core.dmsdp

/**
 * 元数据 JSON 瘦身（ISS-12）：515 里的 `AppIcon` 和 517 里的 `NavTurnImage` 是几十 KB 到几百 KB 的数字数组，
 * 投仪表只用文字字段（封面根本不用，转向走 NaviTurnMode 文字码）。这里在 JSON 解析前按字符串字面量边界扫描，
 * 只把这两个键后面的大数组（内部字符数 ≥ [MIN_ARRAY_CHARS]）替换成 `[]`：
 * - 不构造 `List<Int>` 对象图，避免 30 万字节数组解析出几万个 Integer 造成 GC 峰值；
 * - 跳过所有字符串字面量内部的内容（例如某个说明文字里恰好写了 `"AppIcon":[1,2]` 不会被误改）；
 * - 小数组、不含目标键或非目标 JSON 原样返回（[stripLargeImageArrays] 字节版原样返回同一个 [ByteArray] 实例，零分配）；
 * - 不修改入参数组。改动后顺带去掉末尾可能附带的 `\u0000` 填充，保证结果是干净可解析的 JSON。
 */
object MetadataJsonSanitizer {

    /** 目标数组内部字符数达到这个长度才算「大数组」才剥离；小数组保留原样。 */
    const val MIN_ARRAY_CHARS = 64

    /** 最小可能命中的长度：`"AppIcon":[`（11 字符）+ 64 个字符 + `]`（1 字符）= 76，小于 76 不可能含目标大数组。 */
    private const val MIN_CANDIDATE_BYTES = 76

    private const val KEY_APP_ICON = "\"AppIcon\""
    private const val KEY_NAV_TURN_IMAGE = "\"NavTurnImage\""

    /** 返回处理后的 JSON 字符串；没有改动时返回传入的同一个字符串引用。 */
    fun stripLargeImageArrays(text: String): String {
        val len = text.length
        if (len < MIN_CANDIDATE_BYTES) return text
        var sb: StringBuilder? = null
        var copyFrom = 0
        var i = 0
        while (i < len) {
            val c = text[i]
            if (c != '"') {
                i++
                continue
            }
            // 识别是否是目标键字面量（键本身无转义，直接按完整字面量比对并确认收尾引号）。
            val key = when {
                i + KEY_APP_ICON.length <= len && text.regionMatches(i, KEY_APP_ICON, 0, KEY_APP_ICON.length) -> KEY_APP_ICON
                i + KEY_NAV_TURN_IMAGE.length <= len && text.regionMatches(i, KEY_NAV_TURN_IMAGE, 0, KEY_NAV_TURN_IMAGE.length) ->
                    KEY_NAV_TURN_IMAGE
                else -> null
            }
            val closeQuote = findStringEnd(text, i)
            if (closeQuote < 0) {
                // 字符串没闭合：原样交回，交给后续解析器报错。
                return if (sb == null) text else finishBuffer(sb, text, copyFrom)
            }
            if (key != null && closeQuote - i + 1 == key.length) {
                var j = closeQuote + 1
                while (j < len && text[j].isWhitespace()) j++
                if (j < len && text[j] == ':') {
                    j++
                    while (j < len && text[j].isWhitespace()) j++
                    if (j < len && text[j] == '[') {
                        val endBracket = findArrayEnd(text, j)
                        if (endBracket > j && endBracket - j - 1 >= MIN_ARRAY_CHARS) {
                            val builder = sb ?: StringBuilder(len.coerceAtMost(8192)).also { sb = it }
                            builder.append(text, copyFrom, j).append("[]")
                            copyFrom = endBracket + 1
                            i = copyFrom
                            continue
                        }
                    }
                }
            }
            i = closeQuote + 1
        }
        if (sb == null) return text
        return finishBuffer(sb, text, copyFrom)
    }

    /** 字节版：先做一次 ASCII 关键字预扫，不含关键字或长度过小时零分配返回原数组。 */
    fun stripLargeImageArrays(data: ByteArray): ByteArray {
        if (data.size < MIN_CANDIDATE_BYTES) return data
        if (!containsAscii(data, KEY_APP_ICON) && !containsAscii(data, KEY_NAV_TURN_IMAGE)) return data
        val original = String(data, Charsets.UTF_8)
        val stripped = stripLargeImageArrays(original)
        return if (stripped === original) data else stripped.toByteArray(Charsets.UTF_8)
    }

    private fun finishBuffer(sb: StringBuilder, text: String, copyFrom: Int): String {
        sb.append(text, copyFrom, text.length)
        return sb.toString().trimEnd('\u0000')
    }

    /** 从 [start]（必须是 `"`）找字符串结束引号的下标，正确处理 `\` 转义；未闭合返回 -1。 */
    private fun findStringEnd(text: String, start: Int): Int {
        var i = start + 1
        val len = text.length
        while (i < len) {
            when (text[i]) {
                '\\' -> i += 2
                '"' -> return i
                else -> i++
            }
        }
        return -1
    }

    /** 从 [openBracket]（必须是 `[`）找匹配 `]` 的下标，跳过字符串字面量与嵌套括号；找不到返回 -1。 */
    private fun findArrayEnd(text: String, openBracket: Int): Int {
        var depth = 0
        var i = openBracket
        val len = text.length
        while (i < len) {
            when (text[i]) {
                '"' -> {
                    val end = findStringEnd(text, i)
                    if (end < 0) return -1
                    i = end + 1
                    continue
                }
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    private fun containsAscii(data: ByteArray, ascii: String): Boolean {
        val needleLen = ascii.length
        val limit = data.size - needleLen
        var i = 0
        while (i <= limit) {
            if (data[i].toInt().toChar() == ascii[0]) {
                var j = 1
                while (j < needleLen && data[i + j].toInt() == ascii[j].code) j++
                if (j == needleLen) return true
            }
            i++
        }
        return false
    }
}
