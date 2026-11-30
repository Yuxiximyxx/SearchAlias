package io.github.yuxiximyxx.searchalias

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.app.AndroidAppHelper
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 荣耀搜索应用别名（v1.0.0）：用户给应用设别名后，在荣耀
 * 搜索里搜别名也能搜到这个应用（追加匹配，原名照常可搜）。
 *
 * 管线定案（静态分析，证据在 searchalias-probe/jadx4，
 * 底本为真机提取的 classes4.dex）：
 * - 本地搜索由 MatchSearchKitCtl（混淆名 tz8）执行：调搜索
 *   kit 对 smartsearch 索引查询，命中文档（HitDoc）逐个转成
 *   LocalCommonData（应用项是 AppItemData，转换点 tz8.h /
 *   tz8.o，来源包 com.hihonor.android.launcher 与
 *   com.hihonor.android.recovery_apps），再由 tz8.q 组装成
 *   ResultData(InputHintData, floorResults)；旧 brain 路径
 *   （qz8）最终也产出同型 ResultData。两条路径的共同下游
 *   就是 ResultData 本身——注入点定在它的构造器，两条
 *   路径一并覆盖，且用的是未混淆的公开模型类，不依赖
 *   tz8/qz8/xz8 这些随版本漂移的混淆名。
 * - 楼层（SearchResultData）按 pkgName 识别：应用楼层
 *   pkgName == "com.hihonor.android.launcher"（消费方
 *   GeneralTabRepository/dp5 与结果适配器 w01 都按此判定，
 *   并把应用楼层单独抽出置顶展示，与它在 floorResults 里
 *   的原始位置无关）。
 * - 注入项 AppItemData 的字段填法对齐宿主自己的两个构造
 *   模板（tz8.h 与 qz8.g）：packageName / appName /
 *   isKeywordHit=true，父类 LocalCommonData 的 title /
 *   pkgName / identifier 同步填，intentUri 按宿主点击协议
 *   合成（见 buildAppItem 的点击链注）；无参构造器存在
 *   （全默认值），反射新建后逐个 setter 填即可。
 *
 * 注入规则：
 * - 关键词取应用楼层自带的 keyword（楼层由组装方按本次
 *   查询填写）；取不到关键词就整次跳过。
 * - 别名命中（原文/全拼/首字母三路，见 [AliasStore.matches]）且目标应用已安装、
 *   且尚未出现在应用楼层里，才追加到应用楼层末尾——与
 *   宿主自带排序共存，不抢占原名命中的位置。
 * - 没有应用楼层时（纯别名查询、自带结果里一个应用都没
 *   命中）新建一个 pkgName=launcher 的楼层插到最前。
 * - 全部异常吞掉并记 LSPosed 日志：注入失败 = 搜索结果
 *   与原版完全一致，不许把宿主带崩。
 *
 * 配置通道：别名表经本模块的 AliasConfigProvider 直供
 * （call("get")），[AliasStore.fetchEntries] 带 3 秒缓存；
 * 设置里改完别名最迟 3 秒在搜索里生效，不用强停荣耀搜索。
 * 作用域：仅 com.hihonor.search。
 */
class SearchAliasHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        try {
            install(lpparam.classLoader)
            diag("hook installed in ${lpparam.packageName}")
        } catch (t: Throwable) {
            diag("install FAILED: ${t.javaClass.name}: ${t.message}")
        }
    }

    private fun install(classLoader: ClassLoader) {
        val resultDataClass = XposedHelpers.findClass(CLASS_RESULT_DATA, classLoader)
        val inputHintDataClass = XposedHelpers.findClass(CLASS_INPUT_HINT_DATA, classLoader)
        XposedHelpers.findAndHookConstructor(
            resultDataClass,
            inputHintDataClass,
            List::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        inject(param.thisObject, classLoader)
                    } catch (t: Throwable) {
                        diag("inject FAILED: ${t.javaClass.name}: ${t.message}")
                    }
                }
            },
        )
    }

    /** 在一个刚组装好的 ResultData 上执行别名注入。 */
    private fun inject(resultData: Any, classLoader: ClassLoader) {
        val floors = XposedHelpers.callMethod(resultData, "getFloorResults") as? List<*>
            ?: return
        @Suppress("UNCHECKED_CAST")
        val floorList = floors.filterNotNull()

        // 应用楼层与关键词：楼层自带 keyword（组装方按本次查询填写）
        var appFloor: Any? = null
        var keyword: String? = null
        for (floor in floorList) {
            val pkg = XposedHelpers.callMethod(floor, "getPkgName") as? String
            val kw = XposedHelpers.callMethod(floor, "getKeyword") as? String
            if (!kw.isNullOrBlank() && keyword == null) keyword = kw
            if (pkg == LAUNCHER_PACKAGE && appFloor == null) appFloor = floor
        }
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return

        val context = AndroidAppHelper.currentApplication() ?: return
        val entries = AliasStore.fetchEntries(context)
        if (entries.isEmpty()) return

        // 命中的目标包（去重、保别名表顺序）
        val matchedPkgs = LinkedHashSet<String>()
        for (entry in entries) {
            if (AliasStore.matches(entry.alias, query)) matchedPkgs.add(entry.pkg)
        }
        if (matchedPkgs.isEmpty()) return

        // 应用楼层里已有的包（原名已命中的不再重复加）
        val existingPkgs = HashSet<String>()
        val existingItems = ArrayList<Any>()
        if (appFloor != null) {
            val items = XposedHelpers.callMethod(appFloor, "getItemResults") as? List<*>
            if (items != null) {
                for (item in items) {
                    if (item == null) continue
                    existingItems.add(item)
                    if (item.javaClass.name == CLASS_APP_ITEM_DATA) {
                        val p = XposedHelpers.callMethod(item, "getPackageName") as? String
                        if (!p.isNullOrEmpty()) existingPkgs.add(p)
                    }
                }
            }
        }

        val pm = context.packageManager
        val injected = ArrayList<Any>()
        for (pkg in matchedPkgs) {
            if (pkg in existingPkgs) continue
            val label = appLabel(pm, pkg) ?: continue // 未安装/已卸载：跳过
            injected.add(buildAppItem(classLoader, pm, pkg, label))
        }
        if (injected.isEmpty()) return

        if (appFloor != null) {
            val newItems = ArrayList<Any>(existingItems.size + injected.size)
            newItems.addAll(existingItems)
            newItems.addAll(injected)
            XposedHelpers.callMethod(appFloor, "setItemResults", newItems)
            diag("inject into app floor: query='$query' added=${injected.size}")
        } else {
            val floorClass = XposedHelpers.findClass(CLASS_SEARCH_RESULT_DATA, classLoader)
            val newFloor = XposedHelpers.newInstance(floorClass)
            XposedHelpers.callMethod(newFloor, "setPkgName", LAUNCHER_PACKAGE)
            XposedHelpers.callMethod(newFloor, "setKeyword", query)
            XposedHelpers.callMethod(newFloor, "setItemResults", ArrayList<Any>(injected))
            val newFloors = ArrayList<Any>(floorList.size + 1)
            newFloors.add(newFloor)
            newFloors.addAll(floorList)
            XposedHelpers.callMethod(resultData, "setFloorResults", newFloors)
            diag("inject with new app floor: query='$query' added=${injected.size}")
        }
    }

    /** 目标应用的显示名；应用不存在返回 null。 */
    private fun appLabel(pm: PackageManager, pkg: String): String? {
        return try {
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString()
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 按宿主模板（tz8.h / qz8.g）构造一个 AppItemData：
     * 无参构造（全默认值）后填 packageName / appName /
     * isKeywordHit 与父类 LocalCommonData 的 title / pkgName /
     * identifier。图标不填——应用楼层按包名取图标（真机已
     * 验：显示正常）。
     *
     * 点击链（v1.0.1 补，静态定案）：两个宿主模板都会给
     * 父类填 intentUri（tz8 经 g() 抄 CommonItem.url、qz8.g
     * 抄 Suggestion.intentData）；消费方是应用项 ViewHolder
     * 的点击处理 ava.I——intentUri 为 null 时整个启动段被
     * 跳过、只剩埋点，点击毫无反应（v1.0.0 真机实证）。
     * 非空时它先按原文是否含 "user=0" 过分身门（p0a.n）、
     * 再查应用已装（p0a.l），然后 parseUri 成外层 Intent
     * 交给 y40.e 启动：y40.e 从外层 Intent 读 int 型 extra
     * "user" 与 String 型 extra "intent"（内层启动 Intent
     * 的 URI 串），解出组件后走桌面 SEARCH_APPS_CLICK
     * 协议打开应用。故注入项必须按同一格式合成 intentUri，
     * 见 [buildIntentUri]。
     */
    private fun buildAppItem(
        classLoader: ClassLoader,
        pm: PackageManager,
        pkg: String,
        label: String,
    ): Any {
        val itemClass = XposedHelpers.findClass(CLASS_APP_ITEM_DATA, classLoader)
        val item = XposedHelpers.newInstance(itemClass)
        XposedHelpers.callMethod(item, "setPackageName", pkg)
        XposedHelpers.callMethod(item, "setAppName", label)
        XposedHelpers.callMethod(item, "setKeywordHit", true)
        XposedHelpers.callMethod(item, "setTitle", label)
        XposedHelpers.callMethod(item, "setPkgName", pkg)
        XposedHelpers.callMethod(item, "setIdentifier", pkg)
        val intentUri = buildIntentUri(pm, pkg)
        if (intentUri != null) {
            XposedHelpers.callMethod(item, "setIntentUri", intentUri)
        }
        return item
    }

    /**
     * 按宿主点击协议合成 intentUri：外层 Intent 带两个
     * extra——user=0（主用户；序列化后原文含 "user=0"，
     * 正好过消费方的分身门）与 intent=目标应用启动 Intent
     * 的 URI 串（显式组件，y40.e 解出后能 resolve 并交给
     * 桌面打开）。启动 Intent 取不到（应用无桌面入口）时
     * 返回 null，该项退回 v1.0.0 的不可点状态，不影响显示。
     */
    private fun buildIntentUri(pm: PackageManager, pkg: String): String? {
        return try {
            val launch = pm.getLaunchIntentForPackage(pkg) ?: return null
            val inner = launch.toUri(Intent.URI_INTENT_SCHEME)
            val outer = Intent()
            outer.putExtra("user", 0)
            outer.putExtra("intent", inner)
            outer.toUri(Intent.URI_INTENT_SCHEME)
        } catch (t: Throwable) {
            diag("build intentUri FAILED for $pkg: ${t.javaClass.name}: ${t.message}")
            null
        }
    }

    private fun diag(message: String) {
        try {
            XposedBridge.log("$TAG $message")
        } catch (t: Throwable) {
            // ignore
        }
    }

    companion object {
        private const val TAG = "[SearchAlias]"
        private const val TARGET_PACKAGE = "com.hihonor.search"
        private const val LAUNCHER_PACKAGE = "com.hihonor.android.launcher"
        private const val CLASS_RESULT_DATA =
            "com.hihonor.search.feature.mainpage.data.local.model.ResultData"
        private const val CLASS_INPUT_HINT_DATA =
            "com.hihonor.search.feature.mainpage.data.local.model.InputHintData"
        private const val CLASS_SEARCH_RESULT_DATA =
            "com.hihonor.search.feature.mainpage.data.local.model.SearchResultData"
        private const val CLASS_APP_ITEM_DATA =
            "com.hihonor.search.feature.mainpage.data.local.model.AppItemData"
    }
}
