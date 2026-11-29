package com.example.chatdemo.nativeui

/**
 * 模型输出的控制标签清理。
 *
 * DeepSeek 在部分端点会把服务端的安全判定 / 工具调用语法混进正文或思考：
 *   <ds_safety>[判定]…</ds_safety>
 *   <arg name="query">…</query>
 *   <|end_of_search|>{"query":"…","count":5}
 * 这些都不是回答内容，展示、复制、朗读和落盘前都应去掉。
 *
 * 清理只作用于正文（代码块里的内容原样保留），避免用户问 XML / 正则时被误伤。
 * 另外提供 [extractSearchQuery]，让上层在「整条回答只剩工具调用」时能自动补一次搜索。
 */
internal object ModelTextSanitizer {

    /**
     * DeepSeek / 兼容层的内部特殊 token。
     *
     * 实测有三种写法，必须一起认：
     *   <|end_of_search|>{"query":…}
     *   <｜end▁of▁search｜>{"query":…}   （全角竖线 + U+2581 下划线）
     *   <｜｜DSML｜｜tool_calls> … </｜｜DSML｜｜tool_calls>
     * 所以管道两侧允许空白、全角/半角竖线都认，内容放宽到 80 字符。
     */
    private val SPECIAL_TOKEN = Regex("<\\s*[|｜]\\s*[^<>\\n]{1,80}?[|｜]\\s*>")

    /** DSML 工具调用块：整块删掉，别把里面的 query / 参数当正文 */
    private val DSML_TOOL_BLOCK = Regex(
        "(?is)<[\\s|｜]*DSML[\\s|｜]*tool_calls\\b[^>]*>.*?</[\\s|｜]*DSML[\\s|｜]*tool_calls\\s*>"
    )
    private val DSML_INVOKE_BLOCK = Regex(
        "(?is)<[\\s|｜]*DSML[\\s|｜]*invoke\\b[^>]*>.*?</[\\s|｜]*DSML[\\s|｜]*invoke\\s*>"
    )
    private val DSML_PARAM_BLOCK = Regex(
        "(?is)<[\\s|｜]*DSML[\\s|｜]*parameter\\b[^>]*>.*?</[\\s|｜]*DSML[\\s|｜]*parameter\\b[^>]*>"
    )
    /** 没闭合的 DSML 调用块：通常就在回答末尾，整段去掉 */
    private val DSML_UNCLOSED = Regex(
        "(?is)<[\\s|｜]*DSML[\\s|｜]*(?:tool_calls|invoke|parameter)\\b[^>]*>.*$"
    )
    private val DSML_TAG = Regex("(?i)</?[\\s|｜]*DSML[\\s|｜]*[^<>]*>")

    /** 旧式搜索包装：<｜search▁begin｜>query<｜search▁end｜> */
    private val SEARCH_WRAPPER = Regex(
        "(?is)<[\\s|｜]*search[▁_]begin[\\s|｜]*>.*?<[\\s|｜]*search[▁_]end[\\s|｜]*>"
    )

    /** <ds_safety>…</ds_safety>，可能跨行 */
    private val DS_SAFETY_BLOCK = Regex("(?is)<ds_safety\\b[^>]*>.*?</ds_safety\\s*>")

    /** 不带标签、只剩 <ds_safety> 字段的尾巴；至少连续两个字段才认，避免误删正文 */
    private val SAFETY_FIELDS = Regex(
        "(?m)^[ \\t]*\\[(?:用户未成年|分类|判定|规则|安全|审核)\\][^\\n]*" +
            "(?:\\n[ \\t]*\\[(?:用户未成年|分类|判定|规则|安全|审核)\\][^\\n]*)+"
    )

    /** <arg name="query">…</arg> / 变体的闭合标签写成 </query>、</url> 也能清掉 */
    private val TOOL_ARG_BLOCK = Regex("(?is)<arg\\b[^>]*>.*?</(?:arg|query|url|count|action)\\s*>")
    private val TOOL_ARG_OPEN = Regex("(?i)<arg\\b[^>]*>")
    private val TOOL_ARG_CLOSE = Regex("(?i)</(?:arg|query|url|count|action)\\s*>")
    private val TOOL_TAG = Regex("(?i)</?(?:ds_tool|tool_call|function_call)\\b[^>]*>")

    /** 从 <arg name="query"> 里取搜索词 */
    private val QUERY_ARG = Regex(
        "(?is)<arg\\b[^>]*name\\s*=\\s*\"(?:query|q)\"[^>]*>(.*?)</(?:arg|query)\\s*>"
    )

    /** 从 {"query":"…"} 里取搜索词（可能出现在特殊 token 后面） */
    private val QUERY_JSON = Regex("(?is)\"query\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")

    /** DeepSeek 搜索工具也用过 {"action":"search","queries":["…"]} 的形状 */
    private val QUERIES_JSON = Regex("(?is)\"queries\"\\s*:\\s*\\[\\s*\"((?:\\\\.|[^\"\\\\])*)\"")

    /** DSML 参数：<｜｜DSML｜｜parameter name="query" …>搜索词</｜｜DSML｜｜parameter> */
    private val DSML_QUERY = Regex(
        "(?is)<[\\s|｜]*DSML[\\s|｜]*parameter\\b[^>]*name\\s*=\\s*\"query\"[^>]*>(.*?)</"
    )

    /** 旧式搜索：<｜search▁begin｜>搜索词<｜search▁end｜> */
    private val SEARCH_QUERY = Regex(
        "(?is)<[\\s|｜]*search[▁_]begin[\\s|｜]*>(.*?)<[\\s|｜]*search[▁_]end[\\s|｜]*>"
    )

    /**
     * 清理一段模型输出。幂等；没有可疑标记时原样返回，避免每次流式重组都跑正则。
     */
    fun clean(text: String): String {
        if (text.isEmpty()) return text
        if (!mightContainControl(text)) return text

        val out = StringBuilder(text.length)
        val prose = StringBuilder()
        var fence: String? = null
        var cursor = 0
        while (cursor < text.length) {
            val lineEnd = text.indexOf('\n', cursor).let { if (it < 0) text.length else it + 1 }
            val line = text.substring(cursor, lineEnd)
            val trimmed = line.trimStart()
            val marker = when {
                trimmed.startsWith("```") -> "```"
                trimmed.startsWith("~~~") -> "~~~"
                else -> null
            }
            if (fence == null && marker != null) {
                out.append(cleanProse(prose.toString()))
                prose.setLength(0)
                fence = marker
                out.append(line)
            } else if (fence != null) {
                out.append(line)
                if (marker == fence) fence = null
            } else {
                prose.append(line)
            }
            cursor = lineEnd
        }
        out.append(cleanProse(prose.toString()))

        var cleaned = out.toString()
        cleaned = cleaned.replace(Regex("[ \\t]+\\n"), "\n")
        cleaned = cleaned.replace(Regex("\\n{3,}"), "\n\n")
        return cleaned.trim()
    }

    /** 整条回答是不是只剩工具调用 / 控制标签（清理后为空，或看起来像一次工具调用） */
    fun hasControlLeak(text: String): Boolean =
        SPECIAL_TOKEN.containsMatchIn(text) ||
            text.contains("DSML", ignoreCase = true) ||
            text.contains("<arg", ignoreCase = true) ||
            text.contains("</arg", ignoreCase = true) ||
            text.contains("<ds_safety", ignoreCase = true) ||
            text.contains("[判定]") ||
            text.contains("[规则]") ||
            text.contains("[分类]") ||
            text.contains("[用户未成年]")

    /**
     * 从泄漏的工具调用里取搜索词。
     *
     * 支持：
     *   <|end_of_search|>{"query":"…","count":5}
     *   <arg name="query">…</arg>
     * 取不到就返回 null。
     */
    fun extractSearchQuery(text: String): String? {
        if (text.isBlank() || !hasControlLeak(text)) return null
        QUERY_JSON.find(text)?.groupValues?.getOrNull(1)?.let { raw ->
            val query = unescape(raw).trim()
            if (query.isNotEmpty()) return query.take(200)
        }
        QUERIES_JSON.find(text)?.groupValues?.getOrNull(1)?.let { raw ->
            val query = unescape(raw).trim()
            if (query.isNotEmpty()) return query.take(200)
        }
        DSML_QUERY.find(text)?.groupValues?.getOrNull(1)?.let { raw ->
            val query = unescape(raw).trim().take(200)
            if (query.isNotEmpty()) return query
        }
        SEARCH_QUERY.find(text)?.groupValues?.getOrNull(1)?.let { raw ->
            val query = unescape(raw).trim().take(200)
            if (query.isNotEmpty()) return query
        }
        QUERY_ARG.find(text)?.groupValues?.getOrNull(1)?.let { raw ->
            val query = raw
                .replace('"', ' ')
                .replace('“', ' ')
                .replace('”', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (query.isNotEmpty()) return query.take(200)
        }
        return null
    }

    private fun mightContainControl(text: String): Boolean =
        SPECIAL_TOKEN.containsMatchIn(text) ||
            text.contains("DSML", ignoreCase = true) ||
            text.contains("<arg", ignoreCase = true) ||
            text.contains("</arg", ignoreCase = true) ||
            text.contains("</query", ignoreCase = true) ||
            text.contains("<ds_safety", ignoreCase = true) ||
            text.contains("</ds_safety", ignoreCase = true) ||
            text.contains("[判定]") ||
            text.contains("[规则]") ||
            text.contains("[分类]") ||
            text.contains("[用户未成年]")

    private fun cleanProse(input: String): String {
        if (input.isEmpty()) return input
        var text = input
        val sawToolSyntax = text.contains("<arg", ignoreCase = true) ||
            text.contains("</arg", ignoreCase = true) ||
            text.contains("</query", ignoreCase = true) ||
            text.contains("</url", ignoreCase = true) ||
            text.contains("DSML", ignoreCase = true) ||
            SPECIAL_TOKEN.containsMatchIn(text)

        // DSML / 旧式搜索包装优先整块删；先删闭合块，再删没闭合的，最后才清标签
        text = DSML_TOOL_BLOCK.replace(text, "")
        text = DSML_INVOKE_BLOCK.replace(text, "")
        text = DSML_PARAM_BLOCK.replace(text, "")
        text = SEARCH_WRAPPER.replace(text, "")
        text = DSML_UNCLOSED.replace(text, "")
        text = DSML_TAG.replace(text, "")
        text = DS_SAFETY_BLOCK.replace(text, "")
        text = stripUnclosedSafety(text)
        text = SAFETY_FIELDS.replace(text, "")
        text = TOOL_ARG_BLOCK.replace(text, "")
        if (sawToolSyntax) {
            text = TOOL_ARG_OPEN.replace(text, "")
            text = TOOL_ARG_CLOSE.replace(text, "")
            text = TOOL_TAG.replace(text, "")
        }
        text = stripSpecialTokens(text)
        return text
    }

    /**
     * 处理只有开标签的 <ds_safety>：如果后面整段都是安全字段，就整段去掉；
     * 否则只去掉标签，保留可能是正常回答的内容。
     */
    private fun stripUnclosedSafety(input: String): String {
        var text = input
        var searchFrom = 0
        while (true) {
            val open = text.indexOf("<ds_safety", searchFrom, ignoreCase = true)
            if (open < 0) return text
            val close = text.indexOf("</ds_safety", open, ignoreCase = true)
            if (close >= 0) {
                val end = text.indexOf('>', close).let { if (it < 0) text.length else it + 1 }
                text = text.removeRange(open, end)
                searchFrom = open
                continue
            }
            val tail = text.substring(open)
            val rest = tail.lineSequence().drop(1).filter { it.isNotBlank() }.toList()
            val safetyLine = Regex(
                "^\\s*\\[(?:用户未成年|分类|判定|规则|安全|审核)\\][^\\n]*$"
            )
            if (rest.all { safetyLine.matches(it.trim()) }) {
                text = text.removeRange(open, text.length)
                return text
            }
            val tagEnd = text.indexOf('>', open).let { if (it < 0) text.length else it + 1 }
            text = text.removeRange(open, tagEnd)
            searchFrom = open
        }
    }

    /**
     * 去掉 <|...|> 特殊 token；如果它后面紧跟一个 JSON 工具参数（query/url/count），一起删掉。
     * 这是 DeepSeek 深度思考 + 联网搜索偶尔泄漏出来的原始调用语法。
     */
    private fun stripSpecialTokens(input: String): String {
        val out = StringBuilder(input.length)
        var last = 0
        for (match in SPECIAL_TOKEN.findAll(input)) {
            if (match.range.first > last) out.append(input.substring(last, match.range.first))
            var end = match.range.last + 1
            var probe = end
            while (probe < input.length && input[probe].isWhitespace()) probe++
            if (probe < input.length && input[probe] == '{') {
                val objectEnd = skipJsonObject(input, probe)
                if (objectEnd != null) {
                    val body = input.substring(probe, objectEnd)
                    if (body.contains("\"query\"") || body.contains("\"queries\"") ||
                        body.contains("\"url\"") || body.contains("\"count\"") ||
                        body.contains("\"action\"")
                    ) {
                        end = objectEnd
                    }
                }
            }
            last = end
        }
        if (last < input.length) out.append(input.substring(last))
        return out.toString()
    }

    /** 返回 JSON 对象的结束下标（exclusive）；不是合法对象就返回 null */
    private fun skipJsonObject(text: String, start: Int): Int? {
        if (start >= text.length || text[start] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return i + 1
                    }
                }
            }
            i++
        }
        return null
    }

    private fun unescape(value: String): String = value
        .replace("\\\"", "\"")
        .replace("\\n", " ")
        .replace("\\r", " ")
        .replace("\\t", " ")
        .replace("\\\\", "\\")
}
