package com.github.litefreeze

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import android.widget.Toolbar
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val iconCache = object : LruCache<String, IconBitmaps>(MAX_ICON_CACHE_BYTES) {
        override fun sizeOf(key: String, value: IconBitmaps): Int = value.byteCount
    }
    private val loadingIcons = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val failedIcons = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val inFlightPkgs = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val isBatchFreezing = AtomicBoolean(false)
    private val refreshGen = AtomicInteger(0)

    private lateinit var headerContainer: LinearLayout
    private lateinit var toolbar: Toolbar
    private lateinit var inactiveBanner: TextView
    private lateinit var tagScrollView: HorizontalScrollView
    private lateinit var tagBarContainer: LinearLayout
    private lateinit var gridView: GridView
    private lateinit var listView: ListView
    private lateinit var emptyView: TextView
    private lateinit var fabFreeze: TextView

    private lateinit var gridAdapter: GridAppAdapter
    private lateinit var listAdapter: CompactListAdapter

    private var allEntries: List<AppEntry> = emptyList()
    private var displayedEntries: List<AppEntry> = emptyList()
    private var orderedTags: List<String> = emptyList()
    private var selectedTag: String = TAG_ALL
    private var useGridView: Boolean = true
    private var isDeviceOwnerActive: Boolean = false
    private var lastSyncedExternalVersion: Long = -1L
    private var iconSizePx: Int = 96
    private var viewToggleMenuItem: MenuItem? = null
    private var activePickerRefresh: Runnable? = null

    private val mainIconRefreshRunnable = Runnable {
        if (isUiAlive()) {
            if (useGridView) gridAdapter.notifyDataSetChanged() else listAdapter.notifyDataSetChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        useGridView = FreezeManager.isGridView(applicationContext)
        selectedTag = savedInstanceState?.getString(STATE_SELECTED_TAG) ?: TAG_ALL
        iconSizePx = dp(40).coerceIn(72, 112)

        val overlayRoot = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 自托管原生 Toolbar：彻底解决 Android 15/16 强制 Edge-to-Edge 下传统 ActionBar 遮挡内容区的问题
        val actionBarHeight = resolveActionBarSize()
        headerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        toolbar = Toolbar(this).apply {
            title = "LiteFreeze"
            minimumHeight = actionBarHeight
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                actionBarHeight
            )
        }
        val headerDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#24888888"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1)
            )
        }
        headerContainer.addView(toolbar)
        headerContainer.addView(headerDivider)
        contentCol.addView(
            headerContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        setActionBar(toolbar)

        inactiveBanner = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#B71C1C"))
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
            setOnClickListener {
                copyToClipboard("dpm", FreezeManager.activateCommand(applicationContext))
                Toast.makeText(this@MainActivity, "已复制激活命令", Toast.LENGTH_SHORT).show()
            }
        }
        contentCol.addView(
            inactiveBanner,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        tagBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(4))
        }
        tagScrollView = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(tagBarContainer)
        }
        contentCol.addView(
            tagScrollView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        emptyView = TextView(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(48), dp(24), dp(48))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            alpha = 0.65f
            visibility = View.GONE
        }
        contentCol.addView(
            emptyView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // 5 列高密度图标网格
        gridAdapter = GridAppAdapter()
        gridView = GridView(this).apply {
            numColumns = GRID_COLUMNS
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(1)
            verticalSpacing = dp(4)
            clipToPadding = false
            adapter = gridAdapter
            setOnItemClickListener { _, _, position, _ ->
                displayedEntries.getOrNull(position)?.let { onAppTapped(it) }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                displayedEntries.getOrNull(position)?.let { showItemMenuDialog(it) }
                true
            }
        }
        contentCol.addView(
            gridView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // 紧凑单行列表
        listAdapter = CompactListAdapter()
        listView = ListView(this).apply {
            clipToPadding = false
            dividerHeight = 1
            adapter = listAdapter
            visibility = View.GONE
            setOnItemClickListener { _, _, position, _ ->
                displayedEntries.getOrNull(position)?.let { onAppTapped(it) }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                displayedEntries.getOrNull(position)?.let { showItemMenuDialog(it) }
                true
            }
        }
        contentCol.addView(
            listView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        overlayRoot.addView(contentCol)

        fabFreeze = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            elevation = dp(4).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#1565C0"))
            }
            setOnClickListener { runFreezeCurrentScope() }
        }
        overlayRoot.addView(
            fabFreeze,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                rightMargin = dp(14)
                bottomMargin = dp(14)
            }
        )

        // 统一处理四边状态栏、导航栏与挖孔安全区（Android 10～16+ 全部对齐）
        overlayRoot.setOnApplyWindowInsetsListener { _, insets ->
            val bounds = extractInsets(insets)
            val leftInset = bounds[0]
            val topInset = bounds[1]
            val rightInset = bounds[2]
            val bottomInset = bounds[3]

            headerContainer.setPadding(leftInset, topInset, rightInset, 0)
            inactiveBanner.setPadding(leftInset + dp(14), dp(10), rightInset + dp(14), dp(10))
            tagBarContainer.setPadding(leftInset + dp(8), dp(6), rightInset + dp(8), dp(4))
            val listBottomPad = bottomInset + dp(70)
            gridView.setPadding(leftInset + dp(4), dp(4), rightInset + dp(4), listBottomPad)
            listView.setPadding(leftInset, 0, rightInset, listBottomPad)
            (fabFreeze.layoutParams as FrameLayout.LayoutParams).apply {
                rightMargin = rightInset + dp(14)
                bottomMargin = bottomInset + dp(14)
            }
            fabFreeze.requestLayout()
            consumeInsets(insets)
        }

        setContentView(overlayRoot)
        overlayRoot.requestApplyInsets()
    }

    @Suppress("DEPRECATION")
    private fun extractInsets(insets: WindowInsets): IntArray {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            intArrayOf(bars.left, bars.top, bars.right, bars.bottom)
        } else {
            intArrayOf(
                insets.systemWindowInsetLeft,
                insets.systemWindowInsetTop,
                insets.systemWindowInsetRight,
                insets.systemWindowInsetBottom
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun consumeInsets(insets: WindowInsets): WindowInsets =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsets.CONSUMED
        } else {
            insets.consumeSystemWindowInsets()
        }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_TAG, selectedTag)
    }

    override fun onResume() {
        super.onResume()
        refreshAllData()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && lastSyncedExternalVersion != FreezeManager.getExternalChangeVersion()) {
            refreshAllData()
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= TRIM_MEMORY_BACKGROUND -> iconCache.evictAll()
            level >= TRIM_MEMORY_UI_HIDDEN -> iconCache.trimToSize(iconCache.maxSize() / 2)
        }
    }

    override fun onDestroy() {
        activePickerRefresh = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        viewToggleMenuItem = menu.add(0, MENU_TOGGLE_VIEW, 0, if (useGridView) "列表" else "网格").apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        menu.add(0, MENU_ADD, 1, "+ 添加").apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        menu.add(0, MENU_BACKUP, 2, "导入 / 导出配置")
        menu.add(0, MENU_GLOBAL_MODE, 3, "全局默认模式")
        menu.add(0, MENU_MANAGE_TAGS, 4, "管理标签（排序）")
        menu.add(0, MENU_REFRESH, 5, "刷新状态")
        menu.add(0, MENU_CLEAR_DO, 6, "安全解除设备所有者")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            MENU_TOGGLE_VIEW -> {
                useGridView = !useGridView
                FreezeManager.setGridView(applicationContext, useGridView)
                viewToggleMenuItem?.title = if (useGridView) "列表" else "网格"
                applyViewVisibility()
                true
            }
            MENU_ADD -> {
                showAddAppsDialog()
                true
            }
            MENU_BACKUP -> {
                showConfigBackupDialog()
                true
            }
            MENU_GLOBAL_MODE -> {
                showGlobalModeDialog()
                true
            }
            MENU_MANAGE_TAGS -> {
                showTagManagerDialog()
                true
            }
            MENU_REFRESH -> {
                refreshAllData()
                true
            }
            MENU_CLEAR_DO -> {
                showClearDeviceOwnerDialog()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT_JSON -> exportConfigToUri(uri)
            REQ_IMPORT_JSON -> importConfigFromUri(uri)
        }
    }

    private fun isUiAlive(): Boolean = !isFinishing && !isDestroyed

    // ---------------- 数据刷新（全量 + 单包增量） ----------------

    private fun refreshAllData() {
        failedIcons.clear()
        val appCtx = applicationContext
        val gen = refreshGen.incrementAndGet()
        FreezeManager.ioExecutor.execute {
            val isDo = FreezeManager.isDeviceOwner(appCtx)
            val loaded = FreezeManager.loadManagedEntries(appCtx)
            val tags = FreezeManager.getAllTags(appCtx)
            val extVer = FreezeManager.getExternalChangeVersion()
            mainHandler.post {
                if (!isUiAlive() || gen != refreshGen.get()) return@post
                isDeviceOwnerActive = isDo
                allEntries = loaded
                orderedTags = tags
                lastSyncedExternalVersion = extVer
                updateHeaderAndList()
            }
        }
    }

    private fun refreshSinglePackage(pkg: String) {
        failedIcons.remove(pkg)
        val appCtx = applicationContext
        val gen = refreshGen.incrementAndGet()
        FreezeManager.ioExecutor.execute {
            val updated = FreezeManager.loadSingleEntry(appCtx, pkg)
            val tags = FreezeManager.getAllTags(appCtx)
            mainHandler.post {
                if (!isUiAlive() || gen != refreshGen.get()) return@post
                val next = allEntries.toMutableList()
                val idx = next.indexOfFirst { it.packageName == pkg }
                if (updated == null) {
                    if (idx >= 0) next.removeAt(idx)
                } else if (idx >= 0) {
                    next[idx] = updated
                } else {
                    next.add(updated)
                }
                allEntries = next.sortedWith(FreezeManager.ENTRY_COMPARATOR)
                orderedTags = tags
                FreezeManager.updateCachedUnfrozenCount(appCtx, allEntries.count { !it.isFrozen })
                updateHeaderAndList()
            }
        }
    }

    private fun updateHeaderAndList() {
        val totalUnfrozen = allEntries.count { !it.isFrozen }
        val newTitle = if (totalUnfrozen > 0) {
            "LiteFreeze · 运行 $totalUnfrozen"
        } else {
            "LiteFreeze (${allEntries.size})"
        }
        title = newTitle
        toolbar.title = newTitle

        if (isDeviceOwnerActive) {
            inactiveBanner.visibility = View.GONE
        } else {
            inactiveBanner.visibility = View.VISIBLE
            inactiveBanner.text = "未激活设备所有者（点此复制激活命令）：\n${FreezeManager.activateCommand(applicationContext)}"
        }

        renderTagBarAndFilter()
    }

    private fun computeTagCounts(): Pair<LinkedHashMap<String, Int>, Int> {
        val tagCounts = LinkedHashMap<String, Int>()
        var untaggedCount = 0
        for (entry in allEntries) {
            if (entry.tag.isEmpty()) {
                untaggedCount++
            } else {
                tagCounts[entry.tag] = (tagCounts[entry.tag] ?: 0) + 1
            }
        }
        return tagCounts to untaggedCount
    }

    private fun renderTagBarAndFilter() {
        val (tagCounts, untaggedCount) = computeTagCounts()

        val nonEmptyTags = ArrayList<String>()
        val seen = HashSet<String>()
        for (t in orderedTags) {
            if (tagCounts.containsKey(t) && seen.add(t)) {
                nonEmptyTags.add(t)
            }
        }
        tagCounts.keys.filterNot { it in seen }.sorted().forEach { nonEmptyTags.add(it) }

        if (selectedTag != TAG_ALL && selectedTag != TAG_UNTAGGED && !tagCounts.containsKey(selectedTag)) {
            selectedTag = TAG_ALL
        }
        if (selectedTag == TAG_UNTAGGED && untaggedCount == 0) {
            selectedTag = TAG_ALL
        }

        if (nonEmptyTags.isEmpty()) {
            tagScrollView.visibility = View.GONE
            selectedTag = TAG_ALL
        } else {
            tagScrollView.visibility = View.VISIBLE
            tagBarContainer.removeAllViews()
            tagBarContainer.addView(buildTagChip("全部 ${allEntries.size}", TAG_ALL))
            for (tag in nonEmptyTags) {
                tagBarContainer.addView(buildTagChip("$tag ${tagCounts[tag]}", tag))
            }
            if (untaggedCount > 0) {
                tagBarContainer.addView(buildTagChip("未分类 $untaggedCount", TAG_UNTAGGED))
            }
        }

        displayedEntries = when (selectedTag) {
            TAG_ALL -> allEntries
            TAG_UNTAGGED -> allEntries.filter { it.tag.isEmpty() }
            else -> allEntries.filter { it.tag == selectedTag }
        }

        val scopeUnfrozen = displayedEntries.count { !it.isFrozen }
        val fabBg = fabFreeze.background as GradientDrawable
        if (!isDeviceOwnerActive || displayedEntries.isEmpty()) {
            fabFreeze.visibility = View.GONE
        } else {
            fabFreeze.visibility = View.VISIBLE
            if (scopeUnfrozen > 0) {
                fabBg.setColor(Color.parseColor("#1565C0"))
                fabFreeze.alpha = 1f
                fabFreeze.text = when (selectedTag) {
                    TAG_ALL -> "一键冻结 ($scopeUnfrozen)"
                    TAG_UNTAGGED -> "冻结未分类 ($scopeUnfrozen)"
                    else -> "冻结「$selectedTag」($scopeUnfrozen)"
                }
            } else {
                fabBg.setColor(Color.parseColor("#455A64"))
                fabFreeze.alpha = 0.72f
                fabFreeze.text = "已全部冻结"
            }
        }

        gridAdapter.notifyDataSetChanged()
        listAdapter.notifyDataSetChanged()
        applyViewVisibility()
    }

    private fun applyViewVisibility() {
        if (displayedEntries.isEmpty()) {
            emptyView.text = if (allEntries.isEmpty()) {
                "冷冻室为空\n\n点右上角「+ 添加」选择应用\n短按启动 · 长按设置模式与标签"
            } else {
                "当前标签暂无应用"
            }
            emptyView.visibility = View.VISIBLE
            gridView.visibility = View.GONE
            listView.visibility = View.GONE
        } else {
            emptyView.visibility = View.GONE
            gridView.visibility = if (useGridView) View.VISIBLE else View.GONE
            listView.visibility = if (useGridView) View.GONE else View.VISIBLE
        }
    }

    private fun buildTagChip(label: String, tagValue: String): TextView {
        val isSelected = (selectedTag == tagValue)
        return TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            if (isSelected) {
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
            } else {
                setTextColor(resolvePrimaryTextColor())
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(13).toFloat()
                setColor(if (isSelected) Color.parseColor("#1565C0") else Color.parseColor("#22888888"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                if (selectedTag != tagValue) {
                    selectedTag = tagValue
                    renderTagBarAndFilter()
                }
            }
            setOnLongClickListener {
                showTagManagerDialog()
                true
            }
        }
    }

    // ---------------- 应用操作（防连点 + 原地增量更新） ----------------

    private fun onAppTapped(item: AppEntry) {
        if (!isDeviceOwnerActive && item.isFrozen) {
            Toast.makeText(this, "尚未激活设备所有者", Toast.LENGTH_SHORT).show()
            return
        }
        val pkg = item.packageName
        if (!inFlightPkgs.add(pkg)) return
        val appCtx = applicationContext

        FreezeManager.ioExecutor.execute {
            val launched = try {
                FreezeManager.launchApp(appCtx, pkg)
            } finally {
                inFlightPkgs.remove(pkg)
            }
            mainHandler.post {
                if (!isUiAlive()) return@post
                if (!launched) {
                    val msg = if (item.isSystem) "「${item.label}」无启动入口，可长按管理" else "无法启动「${item.label}」"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                refreshSinglePackage(pkg)
            }
        }
    }

    private fun runFreezeCurrentScope() {
        if (!isDeviceOwnerActive) {
            Toast.makeText(this, "请先激活设备所有者", Toast.LENGTH_SHORT).show()
            return
        }
        val targets = displayedEntries.filter { !it.isFrozen }.map { it.packageName }
        if (targets.isEmpty()) {
            Toast.makeText(this, "当前视图应用均已冻结", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isBatchFreezing.compareAndSet(false, true)) return

        val appCtx = applicationContext
        val gen = refreshGen.incrementAndGet()
        FreezeManager.ioExecutor.execute {
            val res = try {
                FreezeManager.freezePackages(appCtx, targets)
            } finally {
                isBatchFreezing.set(false)
            }
            mainHandler.post {
                if (!isUiAlive() || gen != refreshGen.get()) return@post
                val updated = ArrayList<AppEntry>(allEntries.size)
                for (entry in allEntries) {
                    if (entry.packageName in res.prunedDead) continue
                    val appliedMode = res.newlyFrozenModes[entry.packageName]
                    updated.add(
                        when (appliedMode) {
                            FreezeMode.HIDE -> entry.copy(isHidden = true, isSuspended = false)
                            FreezeMode.SUSPEND -> entry.copy(isHidden = false, isSuspended = true)
                            null -> entry
                        }
                    )
                }
                allEntries = updated.sortedWith(FreezeManager.ENTRY_COMPARATOR)
                FreezeManager.updateCachedUnfrozenCount(appCtx, allEntries.count { !it.isFrozen })
                updateHeaderAndList()
                Toast.makeText(
                    this,
                    if (res.frozenCount > 0) "已冻结 ${res.frozenCount} 个应用" else "操作未生效",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun toggleSingle(entry: AppEntry) {
        if (!isDeviceOwnerActive) {
            Toast.makeText(this, "请先激活设备所有者", Toast.LENGTH_SHORT).show()
            return
        }
        val pkg = entry.packageName
        if (!inFlightPkgs.add(pkg)) return
        val appCtx = applicationContext

        FreezeManager.ioExecutor.execute {
            val ok = try {
                if (entry.isFrozen) FreezeManager.unfreeze(appCtx, pkg) else FreezeManager.freeze(appCtx, pkg)
            } finally {
                inFlightPkgs.remove(pkg)
            }
            mainHandler.post {
                if (!isUiAlive()) return@post
                if (!ok) Toast.makeText(this, "操作失败：${entry.label}", Toast.LENGTH_SHORT).show()
                refreshSinglePackage(pkg)
            }
        }
    }

    // ---------------- JSON 导入 / 导出 ----------------

    private fun showConfigBackupDialog() {
        val options = arrayOf(
            "导出配置到 JSON 文件",
            "从 JSON 文件导入配置",
            "复制配置 JSON 到剪贴板",
            "从剪贴板导入配置 JSON"
        )
        AlertDialog.Builder(this)
            .setTitle("导入 / 导出配置")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> launchExportFilePicker()
                    1 -> launchImportFilePicker()
                    2 -> exportConfigToClipboard()
                    3 -> importConfigFromClipboard()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun launchExportFilePicker() {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "litefreeze-$stamp.json")
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_EXPORT_JSON)
        }.onFailure {
            Toast.makeText(this, "无法打开文件保存器，可改用剪贴板导出", Toast.LENGTH_LONG).show()
        }
    }

    private fun launchImportFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_IMPORT_JSON)
        }.onFailure {
            Toast.makeText(this, "无法打开文件选择器，可改用剪贴板导入", Toast.LENGTH_LONG).show()
        }
    }

    private fun exportConfigToUri(uri: Uri) {
        val appCtx = applicationContext
        FreezeManager.ioExecutor.execute {
            val result = runCatching {
                val json = FreezeManager.exportConfigJson(appCtx)
                val resolver = appCtx.contentResolver
                val out = resolver.openOutputStream(uri, "wt")
                    ?: resolver.openOutputStream(uri)
                    ?: throw IllegalStateException("无法写入目标文件")
                out.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                FreezeManager.getManagedPackages(appCtx).size
            }
            mainHandler.post {
                if (!isUiAlive()) return@post
                result.onSuccess { count ->
                    Toast.makeText(this, "导出成功（$count 个应用）", Toast.LENGTH_SHORT).show()
                }.onFailure { e ->
                    Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun importConfigFromUri(uri: Uri) {
        val appCtx = applicationContext
        FreezeManager.ioExecutor.execute {
            val parsed = runCatching {
                val bytes = appCtx.contentResolver.openInputStream(uri)?.use { stream ->
                    val data = stream.readBytes()
                    if (data.size > MAX_CONFIG_BYTES) {
                        throw IllegalArgumentException("文件超过 2 MB，非有效配置文件")
                    }
                    data
                } ?: throw IllegalStateException("无法读取所选文件")
                FreezeManager.parseConfigJson(String(bytes, Charsets.UTF_8)).getOrThrow()
            }
            mainHandler.post {
                if (!isUiAlive()) return@post
                parsed.onSuccess { showImportConfirmDialog(it) }
                    .onFailure { e -> Toast.makeText(this, "解析失败：${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun exportConfigToClipboard() {
        val appCtx = applicationContext
        FreezeManager.ioExecutor.execute {
            val json = FreezeManager.exportConfigJson(appCtx)
            val count = FreezeManager.getManagedPackages(appCtx).size
            mainHandler.post {
                if (!isUiAlive()) return@post
                copyToClipboard("litefreeze-config", json)
                Toast.makeText(this, "已复制配置 JSON（$count 个应用）", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun importConfigFromClipboard() {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        val raw = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        } else {
            ""
        }
        if (raw.isBlank()) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
            return
        }
        FreezeManager.ioExecutor.execute {
            val parsed = FreezeManager.parseConfigJson(raw)
            mainHandler.post {
                if (!isUiAlive()) return@post
                parsed.onSuccess { showImportConfirmDialog(it) }
                    .onFailure { e -> Toast.makeText(this, "剪贴板 JSON 无效：${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun showImportConfirmDialog(config: ParsedConfig) {
        val modeInfo = config.globalMode?.shortName ?: "保持现状"
        val summary = buildString {
            append("识别到 ${config.apps.size} 个应用、${config.tags.size} 个分组标签")
            if (config.modeOverrideCount > 0) {
                append("、${config.modeOverrideCount} 个独立模式")
            }
            append("\n默认冻结模式：$modeInfo")
            append("\n\n• 合并导入：保留现有列表，追加或更新导入项")
            append("\n• 覆盖导入：以配置为准，移出项自动安全解冻")
        }
        AlertDialog.Builder(this)
            .setTitle("确认导入配置")
            .setMessage(summary)
            .setPositiveButton("合并导入") { _, _ -> executeConfigImport(config, replaceAll = false) }
            .setNeutralButton("覆盖导入") { _, _ -> executeConfigImport(config, replaceAll = true) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun executeConfigImport(config: ParsedConfig, replaceAll: Boolean) {
        val appCtx = applicationContext
        FreezeManager.ioExecutor.execute {
            val res = FreezeManager.importConfig(appCtx, config, replaceAll)
            mainHandler.post {
                if (!isUiAlive()) return@post
                if (replaceAll) {
                    useGridView = FreezeManager.isGridView(appCtx)
                    viewToggleMenuItem?.title = if (useGridView) "列表" else "网格"
                }
                val parts = ArrayList<String>()
                if (res.added > 0) parts.add("新增 ${res.added}")
                if (res.updated > 0) parts.add("更新 ${res.updated}")
                if (res.removed > 0) parts.add("移出 ${res.removed}")
                if (res.skippedMissing > 0) parts.add("未安装跳过 ${res.skippedMissing}")
                if (res.skippedProtected > 0) parts.add("受保护跳过 ${res.skippedProtected}")
                val msg = if (parts.isEmpty()) "导入完成，无变更" else "导入完成：${parts.joinToString("，")}"
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refreshAllData()
            }
        }
    }

    // ---------------- 长按菜单 ----------------

    private fun showItemMenuDialog(entry: AppEntry) {
        val globalMode = FreezeManager.getFreezeMode(applicationContext)
        val modeDesc = entry.modeOverride?.let { "独立·${it.shortName}" } ?: "跟随默认(${globalMode.shortName})"
        val tagDesc = entry.tag.ifEmpty { "未分类" }
        val typeDesc = if (entry.isSystem) "系统" else "三方"

        val actions = arrayOf(
            if (entry.isFrozen) "立即解冻" else "立即冻结",
            "冻结模式：$modeDesc",
            "标签分类：$tagDesc",
            "移出冷冻室（自动解冻）"
        )
        AlertDialog.Builder(this)
            .setTitle("${entry.label}（${entry.statusText}·$typeDesc）")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> toggleSingle(entry)
                    1 -> showPerAppModeDialog(entry)
                    2 -> showPerAppTagDialog(entry)
                    3 -> confirmRemoveEntry(entry)
                }
            }
            .setNeutralButton("复制包名") { _, _ ->
                copyToClipboard("pkg", entry.packageName)
                Toast.makeText(this, entry.packageName, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showPerAppModeDialog(entry: AppEntry) {
        val globalMode = FreezeManager.getFreezeMode(applicationContext)
        val options = arrayOf(
            "跟随全局默认（${globalMode.shortName}）",
            "独立指定：隐藏（最彻底，隐藏图标）",
            "独立指定：停用（保桌面图标，禁止运行）"
        )
        val checked = when (entry.modeOverride) {
            null -> 0
            FreezeMode.HIDE -> 1
            FreezeMode.SUSPEND -> 2
        }
        AlertDialog.Builder(this)
            .setTitle("「${entry.label}」冻结模式")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                val target = when (which) {
                    1 -> FreezeMode.HIDE
                    2 -> FreezeMode.SUSPEND
                    else -> null
                }
                dialog.dismiss()
                val appCtx = applicationContext
                FreezeManager.ioExecutor.execute {
                    val ok = FreezeManager.setAppModeOverride(appCtx, entry.packageName, target)
                    mainHandler.post {
                        if (!isUiAlive()) return@post
                        if (!ok) Toast.makeText(this, "模式切换失败", Toast.LENGTH_SHORT).show()
                        refreshSinglePackage(entry.packageName)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPerAppTagDialog(entry: AppEntry) {
        val appCtx = applicationContext
        FreezeManager.ioExecutor.execute {
            val tags = FreezeManager.getAllTags(appCtx)
            mainHandler.post {
                if (!isUiAlive()) return@post
                val items = ArrayList<String>(tags.size + 2).apply {
                    addAll(tags)
                    add("+ 新建标签…")
                    add("清除标签")
                }
                val currentIndex = if (entry.tag.isEmpty()) -1 else tags.indexOf(entry.tag)

                AlertDialog.Builder(this)
                    .setTitle("为「${entry.label}」设置标签")
                    .setSingleChoiceItems(items.toTypedArray(), currentIndex) { dialog, which ->
                        dialog.dismiss()
                        when {
                            which < tags.size -> updateAppTagAsync(entry.packageName, tags[which])
                            which == tags.size -> showCreateTagDialog { created ->
                                updateAppTagAsync(entry.packageName, created)
                            }
                            else -> updateAppTagAsync(entry.packageName, "")
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun updateAppTagAsync(pkg: String, tag: String) {
        val appCtx = applicationContext
        FreezeManager.ioExecutor.execute {
            FreezeManager.setAppTag(appCtx, pkg, tag)
            mainHandler.post {
                if (isUiAlive()) refreshSinglePackage(pkg)
            }
        }
    }

    private fun confirmRemoveEntry(entry: AppEntry) {
        AlertDialog.Builder(this)
            .setTitle("移出冷冻室")
            .setMessage("移出「${entry.label}」并自动解冻？")
            .setPositiveButton("确定") { _, _ ->
                val appCtx = applicationContext
                FreezeManager.ioExecutor.execute {
                    FreezeManager.removeManagedPackage(appCtx, entry.packageName)
                    mainHandler.post {
                        if (!isUiAlive()) return@post
                        allEntries = allEntries.filterNot { it.packageName == entry.packageName }
                        FreezeManager.updateCachedUnfrozenCount(appCtx, allEntries.count { !it.isFrozen })
                        updateHeaderAndList()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 添加应用弹窗（图标仅进内存不写盘） ----------------

    private fun showAddAppsDialog() {
        Toast.makeText(this, "正在扫描应用…", Toast.LENGTH_SHORT).show()
        val appCtx = applicationContext
        FreezeManager.ioExecutor.execute {
            val initialManaged = FreezeManager.getManagedPackages(appCtx)
            val allApps = FreezeManager.loadPickerApps(appCtx)
            val comparator = compareByDescending<PickerApp> { it.packageName in initialManaged }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
            val userApps = allApps.filter { !it.isSystem }.sortedWith(comparator)
            val systemApps = allApps.filter { it.isSystem }.sortedWith(comparator)
            val launchableSystemCount = systemApps.count { it.isLaunchable }
            val appByPkg = allApps.associateBy { it.packageName }

            mainHandler.post {
                if (!isUiAlive()) return@post

                val draftSelected = initialManaged.toMutableSet()
                var showingSystem = false
                var onlyLaunchableSystem = true
                var onlySelected = false
                var query = ""
                var filtered: List<PickerApp> = userApps

                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(2))
                }

                val tabRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, dp(6))
                }
                val userTabBtn = TextView(this).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                }
                val sysTabBtn = TextView(this).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                }
                tabRow.addView(
                    userTabBtn,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
                )
                tabRow.addView(sysTabBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                val filterRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, dp(4))
                }
                val searchInput = EditText(this).apply {
                    hint = "搜索应用名或包名"
                    isSingleLine = true
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                }
                val filterChip = TextView(this).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setPadding(dp(9), dp(5), dp(9), dp(5))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                }
                filterRow.addView(searchInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                filterRow.addView(filterChip)

                val appListView = ListView(this).apply { dividerHeight = 1 }
                lateinit var pickerAdapter: BaseAdapter
                var dialogRef: AlertDialog? = null

                val pickerIconRefresh = Runnable {
                    if (isUiAlive() && dialogRef?.isShowing == true) {
                        pickerAdapter.notifyDataSetChanged()
                    }
                }

                pickerAdapter = object : BaseAdapter() {
                    override fun getCount(): Int = filtered.size
                    override fun getItem(position: Int): PickerApp = filtered[position]
                    override fun getItemId(position: Int): Long = position.toLong()

                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val holder: PickerHolder
                        val row: LinearLayout
                        if (convertView == null) {
                            row = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(dp(2), dp(6), dp(2), dp(6))
                            }
                            val icon = ImageView(this@MainActivity).apply {
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
                            }
                            val textCol = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(8), 0, dp(6), 0)
                            }
                            val nameTv = TextView(this@MainActivity).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            }
                            val pkgTv = TextView(this@MainActivity).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                                alpha = 0.6f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            }
                            textCol.addView(nameTv)
                            textCol.addView(pkgTv)
                            val cb = CheckBox(this@MainActivity).apply {
                                isFocusable = false
                                isClickable = false
                            }
                            row.addView(icon)
                            row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                            row.addView(cb)
                            holder = PickerHolder(icon, nameTv, pkgTv, cb)
                            row.tag = holder
                        } else {
                            row = convertView as LinearLayout
                            holder = row.tag as PickerHolder
                        }

                        val item = getItem(position)
                        bindIcon(holder.icon, item.packageName, frozen = false, persistToDisk = false)
                        holder.nameTv.text = item.label
                        holder.pkgTv.text = item.packageName
                        holder.cb.isChecked = item.packageName in draftSelected
                        return row
                    }
                }

                val freezeNowCheck = CheckBox(this).apply {
                    text = "新增应用保存后立即冻结"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    isChecked = isDeviceOwnerActive
                    visibility = if (isDeviceOwnerActive) View.VISIBLE else View.GONE
                }

                fun updatePickerState() {
                    val userSelectedCount = userApps.count { it.packageName in draftSelected }
                    val sysSelectedCount = systemApps.count { it.packageName in draftSelected }
                    userTabBtn.text = "第三方 $userSelectedCount/${userApps.size}"
                    sysTabBtn.text = "系统 $sysSelectedCount/${systemApps.size}"
                    stylePickerTab(userTabBtn, !showingSystem)
                    stylePickerTab(sysTabBtn, showingSystem)

                    if (showingSystem) {
                        filterChip.text = if (onlyLaunchableSystem) "仅带图标($launchableSystemCount)" else "全部系统"
                        styleToggleChip(filterChip, onlyLaunchableSystem)
                    } else {
                        filterChip.text = "仅看已选"
                        styleToggleChip(filterChip, onlySelected)
                    }

                    val source = if (showingSystem) systemApps else userApps
                    filtered = source.filter { app ->
                        val passMode = if (showingSystem) {
                            !onlyLaunchableSystem || app.isLaunchable || app.packageName in draftSelected
                        } else {
                            !onlySelected || app.packageName in draftSelected
                        }
                        if (!passMode) return@filter false
                        if (query.isEmpty()) true
                        else app.label.contains(query, ignoreCase = true) || app.packageName.contains(query, ignoreCase = true)
                    }

                    dialogRef?.setTitle("添加应用（已选 ${draftSelected.size}）")
                    pickerAdapter.notifyDataSetChanged()
                }

                userTabBtn.setOnClickListener {
                    if (showingSystem) {
                        showingSystem = false
                        updatePickerState()
                        appListView.setSelection(0)
                    }
                }
                sysTabBtn.setOnClickListener {
                    if (!showingSystem) {
                        showingSystem = true
                        updatePickerState()
                        appListView.setSelection(0)
                    }
                }
                filterChip.setOnClickListener {
                    if (showingSystem) {
                        onlyLaunchableSystem = !onlyLaunchableSystem
                    } else {
                        onlySelected = !onlySelected
                    }
                    updatePickerState()
                    appListView.setSelection(0)
                }

                appListView.adapter = pickerAdapter
                appListView.setOnItemClickListener { _, _, position, _ ->
                    val item = filtered.getOrNull(position) ?: return@setOnItemClickListener
                    if (!draftSelected.remove(item.packageName)) {
                        draftSelected.add(item.packageName)
                    }
                    updatePickerState()
                }

                searchInput.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        query = s?.toString()?.trim().orEmpty()
                        updatePickerState()
                    }
                })

                val listHeight = (resources.displayMetrics.heightPixels * 0.42f).toInt().coerceIn(dp(200), dp(380))
                container.addView(tabRow)
                container.addView(filterRow)
                container.addView(appListView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, listHeight))
                container.addView(freezeNowCheck)

                val dialog = AlertDialog.Builder(this)
                    .setTitle("添加应用（已选 ${draftSelected.size}）")
                    .setView(container)
                    .setPositiveButton("保存") { _, _ ->
                        val toAdd = draftSelected
                            .filterNot { it in initialManaged }
                            .mapNotNull { appByPkg[it] }
                        val toRemove = initialManaged.filterNot { it in draftSelected }
                        if (toAdd.isEmpty() && toRemove.isEmpty()) return@setPositiveButton

                        val activeTag = if (selectedTag != TAG_ALL && selectedTag != TAG_UNTAGGED) selectedTag else null
                        val shouldFreeze = isDeviceOwnerActive && freezeNowCheck.isChecked

                        FreezeManager.ioExecutor.execute {
                            val res = FreezeManager.applyManagedEdits(
                                context = appCtx,
                                toAdd = toAdd,
                                toRemove = toRemove,
                                activeTagScope = activeTag,
                                freezeAdded = shouldFreeze
                            )
                            mainHandler.post {
                                if (!isUiAlive()) return@post
                                val msgParts = ArrayList<String>()
                                if (res.added > 0) msgParts.add("新增 ${res.added}")
                                if (res.frozen > 0) msgParts.add("已冻结 ${res.frozen}")
                                if (res.removed > 0) msgParts.add("移出 ${res.removed}")
                                if (msgParts.isNotEmpty()) {
                                    Toast.makeText(this, msgParts.joinToString("，"), Toast.LENGTH_SHORT).show()
                                }
                                refreshAllData()
                            }
                        }
                    }
                    .setNegativeButton("取消", null)
                    .setOnDismissListener {
                        mainHandler.removeCallbacks(pickerIconRefresh)
                        if (activePickerRefresh === pickerIconRefresh) {
                            activePickerRefresh = null
                        }
                    }
                    .create()

                dialogRef = dialog
                activePickerRefresh = pickerIconRefresh
                updatePickerState()
                dialog.show()
            }
        }
    }

    private fun stylePickerTab(tv: TextView, selected: Boolean) {
        if (selected) {
            tv.setTypeface(null, Typeface.BOLD)
            tv.setTextColor(Color.WHITE)
        } else {
            tv.setTypeface(null, Typeface.NORMAL)
            tv.setTextColor(resolvePrimaryTextColor())
        }
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(if (selected) Color.parseColor("#1565C0") else Color.parseColor("#22888888"))
        }
    }

    private fun styleToggleChip(tv: TextView, active: Boolean) {
        tv.setTextColor(if (active) Color.WHITE else resolvePrimaryTextColor())
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(if (active) Color.parseColor("#00796B") else Color.parseColor("#22888888"))
        }
    }

    // ---------------- 全局设置与标签手动排序管理 ----------------

    private fun showGlobalModeDialog() {
        val appCtx = applicationContext
        val modes = FreezeMode.entries.toTypedArray()
        val labels = modes.map { it.title }.toTypedArray()
        val current = modes.indexOf(FreezeManager.getFreezeMode(appCtx))
        AlertDialog.Builder(this)
            .setTitle("全局默认冻结模式")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                FreezeManager.setFreezeMode(appCtx, modes[which])
                Toast.makeText(this, "全局默认已切换为：${modes[which].shortName}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showTagManagerDialog() {
        val appCtx = applicationContext
        FreezeManager.ioExecutor.execute {
            val tags = FreezeManager.getAllTags(appCtx)
            mainHandler.post {
                if (!isUiAlive()) return@post
                val (tagCounts, _) = computeTagCounts()
                val workingTags = tags.toMutableList()
                var orderDirty = false

                if (workingTags.isEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("管理标签")
                        .setMessage("暂无自定义标签，点击左下角新建。")
                        .setNeutralButton("+ 新建标签") { _, _ ->
                            showCreateTagDialog {
                                refreshAllData()
                                showTagManagerDialog()
                            }
                        }
                        .setPositiveButton("关闭", null)
                        .show()
                    return@post
                }

                val hintTv = TextView(this).apply {
                    text = "点右侧 ↑ / ↓ 调整顺序，点标签名可置顶、重命名或删除"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    alpha = 0.65f
                    setPadding(dp(16), dp(8), dp(16), dp(4))
                }
                val lv = ListView(this).apply { dividerHeight = 1 }
                lateinit var tagAdapter: BaseAdapter
                var managerDialog: AlertDialog? = null

                fun persistDraftOrderIfDirty(after: (() -> Unit)? = null) {
                    if (!orderDirty) {
                        after?.invoke()
                        return
                    }
                    val snapshot = workingTags.toList()
                    orderDirty = false
                    FreezeManager.ioExecutor.execute {
                        val saved = FreezeManager.setTagOrder(appCtx, snapshot)
                        mainHandler.post {
                            if (!isUiAlive()) return@post
                            orderedTags = saved
                            renderTagBarAndFilter()
                            after?.invoke()
                        }
                    }
                }

                fun openTagActions(position: Int) {
                    val target = workingTags.getOrNull(position) ?: return
                    val actions = ArrayList<String>()
                    val codes = ArrayList<Int>()
                    if (position > 0) {
                        actions.add("移到最前（置顶）")
                        codes.add(0)
                    }
                    if (position < workingTags.lastIndex) {
                        actions.add("移到最后（置底）")
                        codes.add(1)
                    }
                    actions.add("重命名标签")
                    codes.add(2)
                    actions.add("删除标签（仅清除归类）")
                    codes.add(3)

                    AlertDialog.Builder(this)
                        .setTitle("标签「$target」")
                        .setItems(actions.toTypedArray()) { _, which ->
                            when (codes[which]) {
                                0 -> {
                                    workingTags.removeAt(position)
                                    workingTags.add(0, target)
                                    orderDirty = true
                                    tagAdapter.notifyDataSetChanged()
                                }
                                1 -> {
                                    workingTags.removeAt(position)
                                    workingTags.add(target)
                                    orderDirty = true
                                    tagAdapter.notifyDataSetChanged()
                                }
                                2 -> {
                                    persistDraftOrderIfDirty {
                                        managerDialog?.dismiss()
                                        showRenameTagDialog(target) {
                                            showTagManagerDialog()
                                        }
                                    }
                                }
                                3 -> {
                                    persistDraftOrderIfDirty {
                                        managerDialog?.dismiss()
                                        FreezeManager.ioExecutor.execute {
                                            FreezeManager.deleteTag(appCtx, target)
                                            mainHandler.post {
                                                if (!isUiAlive()) return@post
                                                if (selectedTag == target) selectedTag = TAG_ALL
                                                refreshAllData()
                                                showTagManagerDialog()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }

                tagAdapter = object : BaseAdapter() {
                    override fun getCount(): Int = workingTags.size
                    override fun getItem(position: Int): String = workingTags[position]
                    override fun getItemId(position: Int): Long = position.toLong()

                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val holder: TagOrderHolder
                        val row: LinearLayout
                        if (convertView == null) {
                            row = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(dp(12), dp(6), dp(8), dp(6))
                            }
                            val indexTv = TextView(this@MainActivity).apply {
                                width = dp(24)
                                gravity = Gravity.CENTER
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                                alpha = 0.55f
                            }
                            val nameCol = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(6), dp(4), dp(8), dp(4))
                            }
                            val nameTv = TextView(this@MainActivity).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            }
                            val countTv = TextView(this@MainActivity).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                                alpha = 0.6f
                            }
                            nameCol.addView(nameTv)
                            nameCol.addView(countTv)

                            val upBtn = TextView(this@MainActivity).apply {
                                text = "↑"
                                gravity = Gravity.CENTER
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                                setTypeface(null, Typeface.BOLD)
                                setPadding(dp(12), dp(8), dp(12), dp(8))
                            }
                            val downBtn = TextView(this@MainActivity).apply {
                                text = "↓"
                                gravity = Gravity.CENTER
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                                setTypeface(null, Typeface.BOLD)
                                setPadding(dp(12), dp(8), dp(12), dp(8))
                            }

                            row.addView(indexTv)
                            row.addView(nameCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                            row.addView(upBtn)
                            row.addView(downBtn)

                            holder = TagOrderHolder(indexTv, nameCol, nameTv, countTv, upBtn, downBtn)
                            row.tag = holder
                        } else {
                            row = convertView as LinearLayout
                            holder = row.tag as TagOrderHolder
                        }

                        val tag = getItem(position)
                        val count = tagCounts[tag] ?: 0
                        holder.indexTv.text = (position + 1).toString()
                        holder.nameTv.text = tag
                        holder.countTv.text = if (count > 0) "$count 个应用" else "空标签"
                        holder.nameCol.setOnClickListener { openTagActions(position) }

                        val canUp = position > 0
                        val canDown = position < workingTags.lastIndex
                        holder.upBtn.isEnabled = canUp
                        holder.upBtn.alpha = if (canUp) 1f else 0.25f
                        holder.upBtn.setOnClickListener {
                            if (position > 0) {
                                val prev = workingTags[position - 1]
                                workingTags[position - 1] = workingTags[position]
                                workingTags[position] = prev
                                orderDirty = true
                                tagAdapter.notifyDataSetChanged()
                            }
                        }

                        holder.downBtn.isEnabled = canDown
                        holder.downBtn.alpha = if (canDown) 1f else 0.25f
                        holder.downBtn.setOnClickListener {
                            if (position < workingTags.lastIndex) {
                                val next = workingTags[position + 1]
                                workingTags[position + 1] = workingTags[position]
                                workingTags[position] = next
                                orderDirty = true
                                tagAdapter.notifyDataSetChanged()
                            }
                        }
                        return row
                    }
                }

                lv.adapter = tagAdapter
                val listHeight = (resources.displayMetrics.heightPixels * 0.42f).toInt().coerceIn(dp(180), dp(380))
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(hintTv)
                    addView(lv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, listHeight))
                }

                managerDialog = AlertDialog.Builder(this)
                    .setTitle("管理标签与排序")
                    .setView(container)
                    .setPositiveButton("保存") { _, _ -> persistDraftOrderIfDirty() }
                    .setNeutralButton("+ 新建") { _, _ ->
                        persistDraftOrderIfDirty {
                            showCreateTagDialog {
                                refreshAllData()
                                showTagManagerDialog()
                            }
                        }
                    }
                    .setNegativeButton("取消", null)
                    .create()
                managerDialog?.show()
            }
        }
    }

    private fun showCreateTagDialog(onCreated: (String) -> Unit) {
        val input = EditText(this).apply {
            hint = "输入标签名"
            isSingleLine = true
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle("新建标签")
            .setView(box)
            .setPositiveButton("创建") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                val appCtx = applicationContext
                FreezeManager.ioExecutor.execute {
                    FreezeManager.addCustomTag(appCtx, name)
                    mainHandler.post {
                        if (isUiAlive()) onCreated(name)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showRenameTagDialog(oldTag: String, onDone: (() -> Unit)? = null) {
        val input = EditText(this).apply {
            setText(oldTag)
            setSelection(oldTag.length)
            isSingleLine = true
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle("重命名「$oldTag」")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isEmpty() || newName == oldTag) {
                    onDone?.invoke()
                    return@setPositiveButton
                }
                val appCtx = applicationContext
                FreezeManager.ioExecutor.execute {
                    val renamed = FreezeManager.renameTag(appCtx, oldTag, newName)
                    mainHandler.post {
                        if (!isUiAlive()) return@post
                        if (renamed) {
                            if (selectedTag == oldTag) selectedTag = newName
                            refreshAllData()
                        }
                        onDone?.invoke()
                    }
                }
            }
            .setNegativeButton("取消") { _, _ -> onDone?.invoke() }
            .show()
    }

    private fun showClearDeviceOwnerDialog() {
        if (!isDeviceOwnerActive) {
            Toast.makeText(this, "当前未激活设备所有者，可直接卸载", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("安全解除设备所有者")
            .setMessage("此操作会先自动解冻所有应用，再清除设备所有者权限，之后可正常卸载本应用。确定继续？")
            .setPositiveButton("确认解除") { _, _ ->
                val appCtx = applicationContext
                FreezeManager.ioExecutor.execute {
                    val ok = FreezeManager.clearDeviceOwnerSafely(appCtx)
                    mainHandler.post {
                        if (!isUiAlive()) return@post
                        Toast.makeText(this, if (ok) "已安全解除，所有应用已解冻" else "解除失败", Toast.LENGTH_LONG).show()
                        refreshAllData()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 图标绑定（不可变双位图 + 仅受管落盘） ----------------

    private fun bindIcon(iconView: ImageView, pkg: String, frozen: Boolean, persistToDisk: Boolean) {
        val tagKey = "$pkg|$frozen"
        iconView.colorFilter = null
        iconView.tag = tagKey

        val cached = iconCache.get(pkg)
        if (cached != null) {
            iconView.setImageBitmap(if (frozen) cached.gray else cached.color)
            iconView.alpha = if (frozen) 0.65f else 1.0f
            return
        }

        iconView.setImageResource(R.drawable.ic_launcher)
        iconView.alpha = if (frozen) 0.45f else 0.7f
        if (pkg in failedIcons) return

        if (loadingIcons.add(pkg)) {
            val appCtx = applicationContext
            val targetPx = iconSizePx
            FreezeManager.ioExecutor.execute {
                val bitmaps = try {
                    FreezeManager.loadAppIconBitmaps(appCtx, pkg, targetPx, persistToDisk)
                } finally {
                    loadingIcons.remove(pkg)
                }
                mainHandler.post {
                    if (!isUiAlive()) return@post
                    if (bitmaps != null) {
                        iconCache.put(pkg, bitmaps)
                        if (iconView.tag == tagKey) {
                            iconView.setImageBitmap(if (frozen) bitmaps.gray else bitmaps.color)
                            iconView.alpha = if (frozen) 0.65f else 1.0f
                        }
                        scheduleIconRefresh()
                    } else {
                        failedIcons.add(pkg)
                    }
                }
            }
        }
    }

    private fun scheduleIconRefresh() {
        mainHandler.removeCallbacks(mainIconRefreshRunnable)
        mainHandler.postDelayed(mainIconRefreshRunnable, 50L)
        activePickerRefresh?.let { pickerCb ->
            mainHandler.removeCallbacks(pickerCb)
            mainHandler.postDelayed(pickerCb, 50L)
        }
    }

    // ---------------- 适配器 1：5 列高密度图标网格 ----------------

    private inner class GridAppAdapter : BaseAdapter() {
        override fun getCount(): Int = displayedEntries.size
        override fun getItem(position: Int): AppEntry = displayedEntries[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: GridHolder
            val cell: LinearLayout
            if (convertView == null) {
                cell = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(2), dp(6), dp(2), dp(5))
                }

                val iconBox = FrameLayout(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                }
                val icon = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER)
                }
                val activeDot = View(this@MainActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(8), dp(8), Gravity.TOP or Gravity.END)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#2E7D32"))
                        setStroke(dp(1), Color.WHITE)
                    }
                }
                val modeChip = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f)
                    setTextColor(Color.WHITE)
                    setPadding(dp(3), 0, dp(3), 0)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(4).toFloat()
                        setColor(Color.parseColor("#CC455A64"))
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.END
                    )
                }
                iconBox.addView(icon)
                iconBox.addView(activeDot)
                iconBox.addView(modeChip)

                val nameTv = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(1), dp(3), dp(1), 0)
                }

                cell.addView(iconBox)
                cell.addView(
                    nameTv,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                )

                holder = GridHolder(icon, activeDot, modeChip, nameTv)
                cell.tag = holder
            } else {
                cell = convertView as LinearLayout
                holder = cell.tag as GridHolder
            }

            val item = getItem(position)
            bindIcon(holder.icon, item.packageName, item.isFrozen, persistToDisk = true)
            holder.activeDot.visibility = if (item.isFrozen) View.GONE else View.VISIBLE

            if (item.modeOverride != null) {
                holder.modeChip.visibility = View.VISIBLE
                holder.modeChip.text = if (item.modeOverride == FreezeMode.HIDE) "隐" else "停"
            } else {
                holder.modeChip.visibility = View.GONE
            }

            holder.nameTv.text = item.label
            holder.nameTv.alpha = if (item.isFrozen) 0.65f else 1.0f
            holder.nameTv.setTypeface(null, if (item.isFrozen) Typeface.NORMAL else Typeface.BOLD)
            return cell
        }
    }

    // ---------------- 适配器 2：紧凑单行列表 ----------------

    private inner class CompactListAdapter : BaseAdapter() {
        override fun getCount(): Int = displayedEntries.size
        override fun getItem(position: Int): AppEntry = displayedEntries[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: ListHolder
            val row: LinearLayout
            if (convertView == null) {
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                }
                val icon = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                }
                val nameTv = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(10), 0, dp(6), 0)
                }
                val modeTv = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setTextColor(Color.WHITE)
                    setPadding(dp(5), dp(1), dp(5), dp(1))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(4).toFloat()
                        setColor(Color.parseColor("#607D8B"))
                    }
                }
                val actionPill = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(Color.WHITE)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    background = GradientDrawable().apply { cornerRadius = dp(12).toFloat() }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(8) }
                }

                row.addView(icon)
                row.addView(nameTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(modeTv)
                row.addView(actionPill)

                holder = ListHolder(icon, nameTv, modeTv, actionPill)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as ListHolder
            }

            val item = getItem(position)
            bindIcon(holder.icon, item.packageName, item.isFrozen, persistToDisk = true)
            holder.nameTv.text = item.label
            holder.nameTv.alpha = if (item.isFrozen) 0.65f else 1.0f
            holder.nameTv.setTypeface(null, if (item.isFrozen) Typeface.NORMAL else Typeface.BOLD)

            if (item.modeOverride != null) {
                holder.modeTv.visibility = View.VISIBLE
                holder.modeTv.text = item.modeOverride.shortName
            } else {
                holder.modeTv.visibility = View.GONE
            }

            val pillBg = holder.actionPill.background as GradientDrawable
            if (item.isFrozen) {
                holder.actionPill.text = "解冻"
                pillBg.setColor(Color.parseColor("#546E7A"))
            } else {
                holder.actionPill.text = "冻结"
                pillBg.setColor(Color.parseColor("#1565C0"))
            }
            holder.actionPill.setOnClickListener { toggleSingle(item) }
            return row
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun resolveActionBarSize(): Int {
        val typed = TypedValue()
        return if (theme.resolveAttribute(android.R.attr.actionBarSize, typed, true)) {
            TypedValue.complexToDimensionPixelSize(typed.data, resources.displayMetrics)
        } else {
            dp(52)
        }
    }

    private fun resolvePrimaryTextColor(): Int {
        val typed = TypedValue()
        return if (theme.resolveAttribute(android.R.attr.textColorPrimary, typed, true)) {
            if (typed.resourceId != 0) getColor(typed.resourceId) else typed.data
        } else {
            Color.GRAY
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private class PickerHolder(
        val icon: ImageView,
        val nameTv: TextView,
        val pkgTv: TextView,
        val cb: CheckBox
    )

    private class GridHolder(
        val icon: ImageView,
        val activeDot: View,
        val modeChip: TextView,
        val nameTv: TextView
    )

    private class ListHolder(
        val icon: ImageView,
        val nameTv: TextView,
        val modeTv: TextView,
        val actionPill: TextView
    )

    private class TagOrderHolder(
        val indexTv: TextView,
        val nameCol: LinearLayout,
        val nameTv: TextView,
        val countTv: TextView,
        val upBtn: TextView,
        val downBtn: TextView
    )

    companion object {
        private const val GRID_COLUMNS = 5
        private const val MAX_ICON_CACHE_BYTES = 5 * 1024 * 1024
        private const val MAX_CONFIG_BYTES = 2 * 1024 * 1024

        private const val MENU_TOGGLE_VIEW = 1
        private const val MENU_ADD = 2
        private const val MENU_BACKUP = 3
        private const val MENU_GLOBAL_MODE = 4
        private const val MENU_MANAGE_TAGS = 5
        private const val MENU_REFRESH = 6
        private const val MENU_CLEAR_DO = 7

        private const val REQ_EXPORT_JSON = 1001
        private const val REQ_IMPORT_JSON = 1002

        private const val STATE_SELECTED_TAG = "selected_tag"
        private const val TAG_ALL = "__ALL__"
        private const val TAG_UNTAGGED = "__UNTAGGED__"
    }
}
