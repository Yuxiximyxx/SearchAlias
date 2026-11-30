package io.github.yuxiximyxx.searchalias

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 设置页（MIUIX）：别名列表（应用图标+原名、别名、删除）+
 * 添加流程（选应用 → 填别名 → 保存）。别名存本应用镜像
 * 偏好，hook 侧经 AliasConfigProvider 直供现读——改完最迟
 * 3 秒在荣耀搜索里生效，不用强停荣耀搜索。
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        run { window.statusBarColor = 0x00000000 }
        setContent {
            val dark = isSystemInDarkTheme()
            val view = LocalView.current
            SideEffect {
                runCatching {
                    val act = view.context as? Activity
                    val w = act?.window ?: return@runCatching
                    val ctl = WindowCompat.getInsetsController(w, view)
                    ctl.isAppearanceLightStatusBars = !dark
                    ctl.isAppearanceLightNavigationBars = !dark
                }
            }
            val controller = remember(dark) {
                ThemeController(if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light)
            }
            MiuixTheme(controller = controller) { SettingsScreen() }
        }
    }
}

private const val PAGE_HOME = "home"
private const val PAGE_APPS = "apps"
private const val PAGE_ALIAS = "alias"

private data class AppEntry(
    val pkg: String,
    val label: String,
)

@Composable
private fun BackNavigationIcon(onClick: () -> Unit) {
    val layoutDirection = LocalLayoutDirection.current
    IconButton(onClick = onClick) {
        Icon(
            modifier = Modifier.graphicsLayer {
                if (layoutDirection == LayoutDirection.Rtl) scaleX = -1f
            },
            imageVector = MiuixIcons.Back,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onBackground,
        )
    }
}

/** 应用图标（IO 线程加载、Drawable 转 Bitmap），加载失败返回 null。 */
@Composable
private fun rememberAppIcon(pkg: String): ImageBitmap? {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(null, pkg) {
        value = withContext(Dispatchers.IO) {
            try {
                val drawable = context.packageManager.getApplicationIcon(pkg)
                val sizePx = 120
                val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, sizePx, sizePx)
                drawable.draw(canvas)
                bmp.asImageBitmap()
            } catch (t: Throwable) {
                null
            }
        }
    }
    return icon
}

/** 应用显示名（列表渲染时同步取，取不到回退包名）。 */
private fun appLabel(context: Context, pkg: String): String {
    return try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (t: Throwable) {
        pkg
    }
}

@Composable
private fun SettingsScreen() {
    val context = LocalContext.current

    var page by remember { mutableStateOf(PAGE_HOME) }
    BackHandler(enabled = page != PAGE_HOME) {
        page = if (page == PAGE_ALIAS) PAGE_APPS else PAGE_HOME
    }

    var entries by remember { mutableStateOf(AliasStore.readEntries(context)) }

    fun persist(next: List<AliasEntry>) {
        entries = next
        AliasStore.writeEntries(context, next)
    }

    // 添加流程的中间状态
    var pendingApp by remember { mutableStateOf<AppEntry?>(null) }
    var appQuery by remember { mutableStateOf("") }
    var appList by remember { mutableStateOf<List<AppEntry>?>(null) }
    var aliasText by remember { mutableStateOf("") }
    var aliasError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(page) {
        if (page == PAGE_APPS && appList == null) {
            appList = withContext(Dispatchers.IO) { loadApps(context) }
        }
        if (page == PAGE_ALIAS) {
            aliasText = ""
            aliasError = null
        }
    }

    val pageTitle = when (page) {
        PAGE_APPS -> "选择应用"
        PAGE_ALIAS -> "填写别名"
        else -> "搜索别名"
    }

    Scaffold(
        containerColor = MiuixTheme.colorScheme.background,
        topBar = {
            SmallTopAppBar(
                title = pageTitle,
                color = Color.Transparent,
                navigationIcon = {
                    if (page != PAGE_HOME) {
                        BackNavigationIcon {
                            page = if (page == PAGE_ALIAS) PAGE_APPS else PAGE_HOME
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        when (page) {
            PAGE_APPS -> AppListPage(
                innerPadding = innerPadding,
                appList = appList,
                query = appQuery,
                onQueryChange = { appQuery = it },
                onPick = { entry ->
                    pendingApp = entry
                    page = PAGE_ALIAS
                },
            )
            PAGE_ALIAS -> AliasInputPage(
                innerPadding = innerPadding,
                app = pendingApp,
                aliasText = aliasText,
                onAliasChange = {
                    aliasText = it
                    aliasError = null
                },
                error = aliasError,
                onSave = {
                    val target = pendingApp
                    val alias = AliasStore.sanitizeAlias(aliasText)
                    when {
                        target == null -> page = PAGE_HOME
                        alias.isEmpty() -> aliasError = "别名不能为空"
                        entries.any { it.alias == alias && it.pkg == target.pkg } ->
                            aliasError = "这条别名已经有了"
                        else -> {
                            persist(entries + AliasEntry(alias, target.pkg))
                            page = PAGE_HOME
                        }
                    }
                },
            )
            else -> HomePage(
                innerPadding = innerPadding,
                entries = entries,
                onDelete = { entry -> persist(entries - entry) },
                onAdd = { page = PAGE_APPS },
            )
        }
    }
}

@Composable
private fun HomePage(
    innerPadding: PaddingValues,
    entries: List<AliasEntry>,
    onDelete: (AliasEntry) -> Unit,
    onAdd: () -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        SmallTitle(text = "别名列表")
        Card(modifier = Modifier.fillMaxWidth()) {
            if (entries.isEmpty()) {
                Text(
                    text = "还没有别名。给应用起个别名后，在荣耀搜索里搜别名也能搜到它。",
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                entries.forEachIndexed { index, entry ->
                    if (index > 0) {
                        Spacer(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(0.5.dp)
                                .padding(horizontal = 16.dp),
                        )
                    }
                    AliasRow(
                        label = appLabel(context, entry.pkg),
                        pkg = entry.pkg,
                        alias = entry.alias,
                        onDelete = { onDelete(entry) },
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        Card(modifier = Modifier.fillMaxWidth()) {
            SuperArrow(
                title = "添加别名",
                summary = "选一个应用，给它起个别名",
                onClick = onAdd,
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        SmallTitle(text = "使用说明")
        Card(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "1. 在 LSPosed 里给本模块勾选「荣耀搜索」作用域，并强停一次荣耀搜索；\n" +
                    "2. 回这里添加别名，改完最迟 3 秒在搜索里生效；\n" +
                    "3. 别名是追加匹配：原名照常可搜，别名额外命中。",
                fontSize = 14.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(16.dp),
            )
        }
        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
private fun AliasRow(
    label: String,
    pkg: String,
    alias: String,
    onDelete: () -> Unit,
) {
    val icon = rememberAppIcon(pkg)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
            )
        } else {
            Spacer(modifier = Modifier.size(40.dp))
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, fontSize = 16.sp)
            Text(
                text = "别名：$alias",
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Text(
            text = "删除",
            fontSize = 14.sp,
            color = MiuixTheme.colorScheme.error,
            modifier = Modifier
                .clickable { onDelete() }
                .padding(8.dp),
        )
    }
}

@Composable
private fun AppListPage(
    innerPadding: PaddingValues,
    appList: List<AppEntry>?,
    query: String,
    onQueryChange: (String) -> Unit,
    onPick: (AppEntry) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        TextField(
            value = query,
            onValueChange = onQueryChange,
            label = "搜索应用",
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(12.dp))
        if (appList == null) {
            Text(
                text = "正在加载应用列表…",
                fontSize = 14.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            return@Column
        }
        val filtered = if (query.isBlank()) {
            appList
        } else {
            appList.filter {
                it.label.contains(query, ignoreCase = true) ||
                    it.pkg.contains(query, ignoreCase = true)
            }
        }
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(filtered, key = { it.pkg }) { entry ->
                AppRow(entry = entry, onClick = { onPick(entry) })
            }
        }
    }
}

@Composable
private fun AppRow(entry: AppEntry, onClick: () -> Unit) {
    val icon = rememberAppIcon(entry.pkg)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
            )
        } else {
            Spacer(modifier = Modifier.size(40.dp))
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column {
            Text(text = entry.label, fontSize = 16.sp)
            Text(
                text = entry.pkg,
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun AliasInputPage(
    innerPadding: PaddingValues,
    app: AppEntry?,
    aliasText: String,
    onAliasChange: (String) -> Unit,
    error: String?,
    onSave: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (app == null) {
            Text(
                text = "没有选中的应用，请返回重新选择。",
                fontSize = 14.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            return@Column
        }
        SmallTitle(text = "应用")
        Card(modifier = Modifier.fillMaxWidth()) {
            AppRow(entry = app, onClick = {})
        }
        Spacer(modifier = Modifier.height(16.dp))
        SmallTitle(text = "别名")
        TextField(
            value = aliasText,
            onValueChange = onAliasChange,
            label = "输入别名，如：wx",
            modifier = Modifier.fillMaxWidth(),
        )
        if (error != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = error,
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.error,
            )
        }
        Spacer(modifier = Modifier.height(24.dp))
        Button(
            onClick = onSave,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = "保存")
        }
    }
}

/** 已安装应用（有启动入口）列表，按显示名排序。 */
private fun loadApps(context: Context): List<AppEntry> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = try {
        pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
    } catch (t: Throwable) {
        emptyList()
    }
    val byPkg = LinkedHashMap<String, AppEntry>()
    for (ri in resolved) {
        val pkg = ri.activityInfo?.packageName ?: continue
        if (pkg == context.packageName) continue
        if (byPkg.containsKey(pkg)) continue
        val label = try {
            ri.loadLabel(pm).toString()
        } catch (t: Throwable) {
            pkg
        }
        byPkg[pkg] = AppEntry(pkg, label)
    }
    return byPkg.values.sortedBy { it.label.lowercase() }
}
