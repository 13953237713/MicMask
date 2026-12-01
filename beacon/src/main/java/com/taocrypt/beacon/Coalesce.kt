package com.taocrypt.beacon

import org.json.JSONObject

/**
 * 事件合并（省服务端 D1 写入）：同名且 props 完全相同（键与值都相同）的事件合成一条。
 *
 * - 保留第一条的 `t`；props 里加保留字段 `_n` = 条数（只在 ≥2 时出现）、`_te` = 最后一条的时间戳。
 *   服务端按 SUM(_n 或 1) 计数、用 `_te` 算会话结束；线格式其余不变。
 * - 已经合并过的事件（带 `_n` / `_te`）可以再与同组新事件合并：条数相加、`_te` 取最大。
 * - 只在服务端的同一自然日（北京时间，与服务端 TZ 一致）内合并，避免跨天的次数被记到前一天。
 * - [EXCLUDED] 里的内置事件不合并：服务端对它们按行数单独统计（推荐位/轮播图曝光点击、启动、崩溃）。
 * - props 已有 [maxUserProps] 个以上键的事件不合并：再加两个保留键会超过服务端 LIMITS.props（10）。
 * - 输出保持原有顺序（每组位于其第一条出现的位置），不修改传入的对象。
 */
internal object Coalesce {
    const val COUNT = "_n"
    const val END = "_te"

    /** 服务端 LIMITS.props（apps/api/src/ingest.ts） */
    const val SERVER_MAX_PROPS = 10

    /** 服务端单独按行数读的内置事件：slotstats.ts / stats.ts 汇总用 COUNT(*)、SUM(name = …)；$launch 与 $crash 量小，保持一条一行 */
    val EXCLUDED = setOf(
        "\$launch", "\$crash",
        "\$slot_view", "\$slot_click", "\$banner_view", "\$banner_click",
    )

    /** 服务端按北京时间切日（stats.ts TZ = 8h） */
    private const val TZ_MS = 8 * 3600_000L
    private const val DAY_MS = 86_400_000L

    fun merge(events: List<JSONObject>, maxUserProps: Int = SERVER_MAX_PROPS - 2, excluded: Set<String> = EXCLUDED): List<JSONObject> {
        if (events.size < 2) return events
        val out = ArrayList<JSONObject>(events.size)
        val groups = HashMap<String, Int>() // 合并键 → out 下标
        var merged = false
        for (e in events) {
            val k = key(e, maxUserProps, excluded)
            val at = if (k == null) null else groups[k]
            if (k == null) { out.add(e); continue }
            if (at == null) { groups[k] = out.size; out.add(e); continue }
            out[at] = combine(out[at], e)
            merged = true
        }
        return if (merged) out else events
    }

    /** 不能合并时返回 null */
    internal fun key(e: JSONObject, maxUserProps: Int, excluded: Set<String>): String? {
        val n = e.optString("n", "")
        if (n.isEmpty() || n in excluded) return null
        val t = e.opt("t") as? Number ?: return null
        val p = e.optJSONObject("p") ?: JSONObject()
        val keys = ArrayList<String>()
        val it = p.keys()
        while (it.hasNext()) { val k = it.next(); if (k != COUNT && k != END) keys.add(k) }
        if (keys.size > maxUserProps) return null
        keys.sort()
        val sb = StringBuilder()
        sb.append(n.length).append(':').append(n).append('|').append((t.toLong() + TZ_MS).let { if (it >= 0) it / DAY_MS else (it - DAY_MS + 1) / DAY_MS })
        for (k in keys) {
            val v = canon(p.opt(k)) ?: return null
            sb.append('|').append(k.length).append(':').append(k).append('=').append(v.length).append(':').append(v)
        }
        return sb.toString()
    }

    /** 值的规范形式：类型 + 值。整数值的数字不分 Int/Long/Double（服务端存 JSON，1 与 1.0 本来相同） */
    private fun canon(v: Any?): String? {
        return when (v) {
            is String -> "s$v"
            is Boolean -> "b$v"
            is Number -> {
                val d = v.toDouble()
                if (v is Long || v is Int || v is Short || v is Byte) "n${v.toLong()}"
                else if (!d.isFinite()) null
                else if (d == Math.rint(d) && Math.abs(d) < 9.007199254740992E15) "n${d.toLong()}"
                else "n$d"
            }
            else -> null // JSONObject.NULL / 嵌套对象：不合并
        }
    }

    private fun count(e: JSONObject): Long = (e.optJSONObject("p")?.opt(COUNT) as? Number)?.toLong()?.coerceAtLeast(1) ?: 1L
    private fun end(e: JSONObject): Long {
        val t = (e.opt("t") as Number).toLong()
        val te = (e.optJSONObject("p")?.opt(END) as? Number)?.toLong() ?: t
        return maxOf(t, te)
    }

    private fun combine(a: JSONObject, b: JSONObject): JSONObject {
        val ta = (a.opt("t") as Number).toLong()
        val tb = (b.opt("t") as Number).toLong()
        val first = if (tb < ta) b else a // 队列本身按时间排；以防万一取更早的
        val p = JSONObject(first.optJSONObject("p")?.toString() ?: "{}")
        p.put(COUNT, count(a) + count(b))
        p.put(END, maxOf(end(a), end(b)))
        return JSONObject().put("n", first.optString("n")).put("t", minOf(ta, tb)).put("p", p)
    }
}
