package io.github.yuxiximyxx.searchalias

import android.content.Context
import android.net.Uri
import android.os.Bundle
import java.util.Locale

/** 一条别名：[alias] 是用户给 [pkg] 起的别名。一个应用可有多条。 */
data class AliasEntry(val alias: String, val pkg: String)

/**
 * 别名表存储与跨进程通道（荣耀工具箱 v1.6.5 起的已验范式）：
 *
 * - 设置 App 侧：别名表存本应用 SharedPreferences（镜像），
 *   设置页读回展示、增删都改这一份；
 * - [AliasConfigProvider] 在本应用进程内读同一份镜像，按
 *   [format] 序列化后经 call("get") 供出；
 * - hook 侧（荣耀搜索进程）：[fetchEntries] 向 Provider 现读
 *   并解析，带 3 秒缓存（搜索逐字触发结果组装，不能每次
 *   敲键都发 binder 调用）。
 *
 * 序列化格式：一行一条 `别名<TAB>包名`。别名里不允许出现
 * 制表符与换行（设置页保存时清洗），解析时坏行直接跳过。
 */
object AliasStore {

    const val PREFS_NAME = "searchalias_settings"
    private const val KEY_ENTRIES = "entries"

    const val PROVIDER_AUTHORITY = "io.github.yuxiximyxx.searchalias.config"
    const val PROVIDER_METHOD_GET = "get"
    const val PROVIDER_EXTRA_CONFIG = "config"

    private const val SEPARATOR = "\t"
    private const val CACHE_TTL_MS = 3000L

    // ---------- 序列化 ----------

    fun format(entries: List<AliasEntry>): String =
        entries.joinToString("\n") { "${it.alias}$SEPARATOR${it.pkg}" }

    fun parse(text: String?): List<AliasEntry> {
        if (text.isNullOrBlank()) return emptyList()
        val out = ArrayList<AliasEntry>()
        for (line in text.split("\n")) {
            val idx = line.indexOf(SEPARATOR)
            if (idx <= 0 || idx >= line.length - 1) continue
            val alias = line.substring(0, idx).trim()
            val pkg = line.substring(idx + 1).trim()
            if (alias.isNotEmpty() && pkg.isNotEmpty()) out.add(AliasEntry(alias, pkg))
        }
        return out
    }

    // ---------- 设置 App 侧（镜像偏好） ----------

    fun readEntries(context: Context): List<AliasEntry> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, "") ?: ""
        return parse(raw)
    }

    fun writeEntries(context: Context, entries: List<AliasEntry>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ENTRIES, format(entries)).apply()
    }

    /** 保存前清洗别名：去掉制表符/换行、去首尾空白。 */
    fun sanitizeAlias(raw: String): String =
        raw.replace('\t', ' ').replace('\n', ' ').trim()

    // ---------- hook 侧（Provider 现读 + 缓存） ----------

    private var cachedEntries: List<AliasEntry> = emptyList()
    private var cachedAtMs: Long = 0L

    /**
     * hook 侧读别名表：优先 3 秒内缓存；过期向 Provider 现读，
     * 读失败回退上一份缓存（首次失败为空表 = 不注入、放行
     * 宿主原行为）。
     */
    fun fetchEntries(context: Context): List<AliasEntry> {
        val now = System.currentTimeMillis()
        if (now - cachedAtMs < CACHE_TTL_MS && cachedAtMs != 0L) return cachedEntries
        val fresh = readEntriesFromProvider(context)
        if (fresh != null) {
            cachedEntries = fresh
            cachedAtMs = now
        }
        return cachedEntries
    }

    private fun readEntriesFromProvider(context: Context): List<AliasEntry>? {
        return try {
            val bundle: Bundle? = context.contentResolver.call(
                Uri.parse("content://$PROVIDER_AUTHORITY"),
                PROVIDER_METHOD_GET,
                null,
                null,
            )
            val text = bundle?.getString(PROVIDER_EXTRA_CONFIG)
            if (text == null) null else parse(text)
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 别名命中判定（规格定版）：查询词先归一化（小写、去首尾
     * 空白），任一路径命中即算命中：
     * - 原文：别名包含查询词（中文查询走这条；含前缀场景，
     *   逐字输入时从首字起就能命中）；
     * - 全拼：查询是纯拉丁字母时，别名的拼音全拼（去声调、
     *   无空格，如 weibo）包含查询词（前缀是包含的特例）；
     * - 首字母：别名拼音的音节首字母串（如 wb）以查询词
     *   开头（前缀匹配）。
     * 拼音展开见 [Pinyin]（系统 ICU Han-Latin）；ICU 不可用
     * 时自动只剩原文一条，不影响其余行为。别名本身是英文/
     * 字母时无拼音展开，原文匹配照常。
     */
    fun matches(alias: String, query: String): Boolean {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return false
        if (alias.lowercase(Locale.ROOT).contains(q)) return true
        if (!q.all { it in 'a'..'z' }) return false
        val forms = Pinyin.forms(alias) ?: return false
        if (forms.full.contains(q)) return true
        if (forms.initials.startsWith(q)) return true
        return false
    }
}
