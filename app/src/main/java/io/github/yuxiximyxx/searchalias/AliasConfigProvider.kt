package io.github.yuxiximyxx.searchalias

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/**
 * 别名配置 Provider（荣耀工具箱 v1.6.5 起的已验范式）：hook
 * 所在进程（荣耀搜索）没有任何特殊权限也能跨进程拿到当前
 * 别名表的通道。exported、call("get") 返回 Bundle，配置不含
 * 敏感信息、不做调用方校验（同工具箱各 ConfigProvider 口径）。
 *
 * 数据源与设置页同源：设置页读写的镜像偏好
 * [AliasStore.PREFS_NAME]，本 Provider 在本应用进程内经
 * [AliasStore.readEntries] 读同一份、按 [AliasStore.format]
 * 供出——页面显示什么，hook 就读到什么，不经文件、不存在
 * 副本与权限问题。
 *
 * 只读：除 call("get") 外不提供任何读写方法。
 */
class AliasConfigProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        return when (method) {
            AliasStore.PROVIDER_METHOD_GET -> Bundle().apply {
                putString(
                    AliasStore.PROVIDER_EXTRA_CONFIG,
                    AliasStore.format(AliasStore.readEntries(ctx)),
                )
            }
            else -> null
        }
    }

    override fun query(
        uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}
