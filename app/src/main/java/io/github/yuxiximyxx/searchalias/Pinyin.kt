package io.github.yuxiximyxx.searchalias

import android.icu.text.Transliterator
import de.robv.android.xposed.XposedBridge
import java.text.Normalizer
import java.util.Locale

/**
 * 别名的拼音展开（全拼 + 音节首字母），给别名匹配补齐荣耀
 * 搜索对应用原名已有的拼音/首字母能力：
 *
 * - 拼音来源：系统 ICU 的 Han-Latin 转写（android.icu，
 *   搜索进程内应可达），结果形如 "wēi bó"：按非字母切分
 *   音节、去声调（NFD 分解后剥组合记号），拼出全拼
 *   "weibo" 与首字母串 "wb"。
 * - 可用性自检：首次使用时拿「微」试转；类缺失、转写抛
 *   错、或结果里解析不出拉丁字母，一律判定不可用，此后
 *   只走原文匹配，并向 LSPosed 日志打一次
 *   [SearchAlias] pinyin unavailable。绝不让拼音路径把
 *   hook 带崩。
 * - 多音字不特殊处理：ICU 给哪个默认读音就用哪个。
 * - 结果按别名缓存：搜索逐字触发匹配、别名表又小，缓存
 *   后每键只有查表开销。
 */
object Pinyin {

    /** 一个别名的拼音展开：[full] 全拼（去声调无空格），[initials] 音节首字母串。 */
    data class Forms(val full: String, val initials: String)

    private const val TAG = "[SearchAlias]"
    private const val STATE_UNKNOWN = 0
    private const val STATE_OK = 1
    private const val STATE_UNAVAILABLE = 2

    @Volatile
    private var state = STATE_UNKNOWN
    private var transliterator: Transliterator? = null

    private val cache = HashMap<String, Forms?>()

    /** 别名是否含汉字（无汉字时拼音路径自然无操作）。 */
    private fun hasHan(text: String): Boolean = text.any { it in '一'..'鿿' }

    /**
     * 取别名的拼音展开；不可用、无汉字或转写失败时返回
     * null，调用方据此只走原文匹配。
     */
    fun forms(alias: String): Forms? {
        if (!hasHan(alias)) return null
        synchronized(cache) {
            if (cache.containsKey(alias)) return cache[alias]
            val result = compute(alias)
            cache[alias] = result
            return result
        }
    }

    private fun compute(alias: String): Forms? {
        val t = transliterator() ?: return null
        return try {
            // Transliterator 非线程安全：串行化转写调用。
            val raw = synchronized(t) { t.transliterate(alias) } ?: return null
            parse(raw)
        } catch (e: Throwable) {
            markUnavailable("transliterate threw: ${e.javaClass.name}: ${e.message}")
            null
        }
    }

    /** Han-Latin 转写结果（带声调、空格分音节）→ 全拼 + 首字母。 */
    private fun parse(raw: String): Forms? {
        val syllables = ArrayList<String>()
        for (token in raw.split(Regex("[^\\p{L}]+"))) {
            if (token.isEmpty()) continue
            val plain = Normalizer.normalize(token, Normalizer.Form.NFD)
                .replace(Regex("\\p{Mn}+"), "")
                .lowercase(Locale.ROOT)
                .filter { it in 'a'..'z' }
            if (plain.isNotEmpty()) syllables.add(plain)
        }
        if (syllables.isEmpty()) return null
        val full = syllables.joinToString("")
        val initials = syllables.map { it[0] }.joinToString("")
        return Forms(full, initials)
    }

    /** 懒初始化 + 自检：成功返回转写器；失败置不可用状态并记一次日志。 */
    private fun transliterator(): Transliterator? {
        if (state == STATE_OK) return transliterator
        if (state == STATE_UNAVAILABLE) return null
        synchronized(this) {
            if (state != STATE_UNKNOWN) return transliterator
            try {
                val t = Transliterator.getInstance("Han-Latin")
                val probe = t.transliterate("微") ?: ""
                val parsed = parse(probe)
                if (parsed == null || parsed.full.isEmpty()) {
                    markUnavailable("probe transliteration unusable: '$probe'")
                    return null
                }
                transliterator = t
                state = STATE_OK
                log("pinyin available (ICU Han-Latin), probe -> ${parsed.full}")
            } catch (e: Throwable) {
                markUnavailable("init threw: ${e.javaClass.name}: ${e.message}")
                return null
            }
            return transliterator
        }
    }

    private fun markUnavailable(reason: String) {
        if (state != STATE_UNAVAILABLE) {
            state = STATE_UNAVAILABLE
            transliterator = null
            log("pinyin unavailable ($reason); alias matching falls back to raw text only")
        }
    }

    private fun log(message: String) {
        try {
            XposedBridge.log("$TAG $message")
        } catch (e: Throwable) {
            // 设置 App 进程里没有 XposedBridge 运行时：静默。
        }
    }
}
