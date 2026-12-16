package com.github.litefreeze

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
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
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val iconCache = LruCache<String, Drawable>(80)
    private val loadingIcons = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val frozenColorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })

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
    private var selectedTag: String = TAG_ALL
    private var useGridView: Boolean = true
    private var isDeviceOwnerActive: Boolean = false
    private var viewToggleMenuItem: MenuItem? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        useGridView = FreezeManager.isGridView(this)
        title = "LiteFreeze"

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

        // 仅在未激活 DO 时展示红色提示，激活后完全隐藏省空间
        inactiveBanner = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#B71C1C"))
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
            setOnClickListener {
                val cmd = FreezeManager.activateCommand(this@MainActivity)
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("dpm", cmd))
                Toast.makeText(this@MainActivity, "已复制激活命令", Toast.LENGTH_SHORT).show()
            }
        }
        contentCol.addView(
            inactiveBanner,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 紧凑型横向标签条（无分类标签时自动隐藏）
        tagBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(4))
        }
        tagScrollView = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(tagBarContainer)
        }
        contentCol.addView(
            tagScrollView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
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

        // 4 列高密度图标网格（默认）
        gridAdapter = GridAppAdapter()
        gridView = GridView(this).apply {
            numColumns = 4
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(2)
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

        // 紧凑单行列表（可选切换）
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

        // 右下角单手悬浮冻结胶囊（不占顶部空间）
        fabFreeze = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(18), dp(11), dp(18), dp(11))
            elevation = dp(4).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#1565C0"))
            }
            setOnClickListener { runFreezeCurrentScope() }
        }
        val fabLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        ).apply {
            rightMargin = dp(16)
            bottomMargin = dp(16)
        }
        overlayRoot.addView(fabFreeze, fabLp)

        // 适配全面屏手势导航栏内边距
        overlayRoot.setOnApplyWindowInsetsListener { _, insets ->
            val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.systemBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            val listBottomPad = bottomInset + dp(72)
            gridView.setPadding(dp(6), dp(6), dp(6), listBottomPad)
            listView.setPadding(0, 0, 0, listBottomPad)
            (fabFreeze.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottomInset + dp(16)
            fabFreeze.requestLayout()
            insets
        }

        setContentView(overlayRoot)
    }

    override fun onResume() {
        super.onResume()
        refreshAllData()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        viewToggleMenuItem = menu.add(0, MENU_TOGGLE_VIEW, 0, if (useGridView) "列表" else "网格").apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        menu.add(0, MENU_ADD, 1, "+ 添加").apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        menu.add(0, MENU_GLOBAL_MODE, 2, "全局默认模式")
        menu.add(0, MENU_MANAGE_TAGS, 3, "管理标签")
        menu.add(0, MENU_REFRESH, 4, "刷新状态")
        menu.add(0, MENU_CLEAR_DO, 5, "安全解除设备所有者")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            MENU_TOGGLE_VIEW -> {
                useGridView = !useGridView
                FreezeManager.setGridView(this, useGridView)
                viewToggleMenuItem?.title = if (useGridView) "列表" else "网格"
                applyViewVisibility()
                true
            }
            MENU_ADD -> {
                showAddAppsDialog()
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

    // ---------------- 数据刷新（全量 + 单包增量） ----------------

    private fun refreshAllData() {
        FreezeManager.ioExecutor.execute {
            val isDo = FreezeManager.isDeviceOwner(this)
            val loaded = FreezeManager.loadManagedEntries(this)
            mainHandler.post {
                if (isFinishing) return@post
                isDeviceOwnerActive = isDo
                allEntries = loaded
                updateHeaderAndList()
            }
        }
    }

    /**
     * 单包增量刷新：避免点击单个应用后重扫整个列表带来的多余 Binder IPC
     */
    private fun refreshSinglePackage(pkg: String) {
        FreezeManager.ioExecutor.execute {
            val updated = FreezeManager.loadSingleEntry(this, pkg)
            mainHandler.post {
                if (isFinishing) return@post
                val next = allEntries.toMutableList()
                val idx = next.indexOfFirst { it.packageName == pkg }
                if (updated == null) {
                    if (idx >= 0) next.removeAt(idx)
                } else if (idx >= 0) {
                    next[idx] = updated
                } else {
                    next.add(updated)
                }
                allEntries = next.sortedWith(compareBy<AppEntry> { it.isFrozen }.thenBy { it.label.lowercase() })
                FreezeManager.updateCachedUnfrozenCount(this, allEntries.count { !it.isFrozen })
                updateHeaderAndList()
            }
        }
    }

    private fun updateHeaderAndList() {
        val totalUnfrozen = allEntries.count { !it.isFrozen }
        title = if (totalUnfrozen > 0) {
            "LiteFreeze · 运行 $totalUnfrozen"
        } else {
            "LiteFreeze (${allEntries.size})"
        }

        if (isDeviceOwnerActive) {
            inactiveBanner.visibility = View.GONE
        } else {
            inactiveBanner.visibility = View.VISIBLE
            inactiveBanner.text = "未激活设备所有者（点此复制激活命令）：\n${FreezeManager.activateCommand(this)}"
        }

        renderTagBarAndFilter()
    }

    private fun renderTagBarAndFilter() {
        val tagCounts = LinkedHashMap<String, Int>()
        var untaggedCount = 0
        for (entry in allEntries) {
            if (entry.tag.isEmpty()) {
                untaggedCount++
            } else {
                tagCounts[entry.tag] = (tagCounts[entry.tag] ?: 0) + 1
            }
        }

        val nonEmptyTags = tagCounts.keys.sorted()
        if (selectedTag != TAG_ALL && selectedTag != TAG_UNTAGGED && !tagCounts.containsKey(selectedTag)) {
            selectedTag = TAG_ALL
        }
        if (selectedTag == TAG_UNTAGGED && untaggedCount == 0) {
            selectedTag = TAG_ALL
        }

        // 仅当存在分类标签时才展示标签栏，避免浪费顶部高度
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(11), dp(4), dp(11), dp(4))
            if (isSelected) {
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
            } else {
                setTextColor(resolvePrimaryTextColor())
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(
                    if (isSelected) Color.parseColor("#1565C0")
                    else Color.parseColor("#22888888")
                )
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
        }
    }

    // ---------------- 操作交互 ----------------

    private fun onAppTapped(item: AppEntry) {
        if (!isDeviceOwnerActive && item.isFrozen) {
            Toast.makeText(this, "尚未激活设备所有者", Toast.LENGTH_SHORT).show()
            return
        }
        FreezeManager.ioExecutor.execute {
            val launched = FreezeManager.launchApp(this, item.packageName)
            mainHandler.post {
                if (!launched) {
                    val msg = if (item.isSystem) "「${item.label}」无启动入口，可长按管理" else "无法启动「${item.label}」"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                refreshSinglePackage(item.packageName)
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
        FreezeManager.ioExecutor.execute {
            val count = FreezeManager.freezePackages(this, targets)
            val reloaded = FreezeManager.loadManagedEntries(this)
            mainHandler.post {
                if (isFinishing) return@post
                allEntries = reloaded
                updateHeaderAndList()
                Toast.makeText(this, if (count > 0) "已冻结 $count 个应用" else "操作未生效", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toggleSingle(entry: AppEntry) {
        if (!isDeviceOwnerActive) {
            Toast.makeText(this, "请先激活设备所有者", Toast.LENGTH_SHORT).show()
            return
        }
        FreezeManager.ioExecutor.execute {
            val ok = if (entry.isFrozen) {
                FreezeManager.unfreeze(this, entry.packageName)
            } else {
                FreezeManager.freeze(this, entry.packageName)
            }
            mainHandler.post {
                if (!ok) {
                    Toast.makeText(this, "操作失败：${entry.label}", Toast.LENGTH_SHORT).show()
                }
                refreshSinglePackage(entry.packageName)
            }
        }
    }

    // ---------------- 长按菜单 ----------------

    private fun showItemMenuDialog(entry: AppEntry) {
        val globalMode = FreezeManager.getFreezeMode(this)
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
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("pkg", entry.packageName))
                Toast.makeText(this, entry.packageName, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showPerAppModeDialog(entry: AppEntry) {
        val globalMode = FreezeManager.getFreezeMode(this)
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
                FreezeManager.ioExecutor.execute {
                    val ok = FreezeManager.setAppModeOverride(this, entry.packageName, target)
                    mainHandler.post {
                        if (!ok) Toast.makeText(this, "模式切换失败", Toast.LENGTH_SHORT).show()
                        refreshSinglePackage(entry.packageName)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPerAppTagDialog(entry: AppEntry) {
        val tags = FreezeManager.getAllTags(this)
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
                    which < tags.size -> {
                        FreezeManager.setAppTag(this, entry.packageName, tags[which])
                        refreshSinglePackage(entry.packageName)
                    }
                    which == tags.size -> {
                        showCreateTagDialog { createdTag ->
                            FreezeManager.setAppTag(this, entry.packageName, createdTag)
                            refreshSinglePackage(entry.packageName)
                        }
                    }
                    else -> {
                        FreezeManager.setAppTag(this, entry.packageName, "")
                        refreshSinglePackage(entry.packageName)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmRemoveEntry(entry: AppEntry) {
        AlertDialog.Builder(this)
            .setTitle("移出冷冻室")
            .setMessage("移出「${entry.label}」并自动解冻？")
            .setPositiveButton("确定") { _, _ ->
                FreezeManager.ioExecutor.execute {
                    FreezeManager.removeManagedPackage(this, entry.packageName)
                    mainHandler.post {
                        allEntries = allEntries.filterNot { it.packageName == entry.packageName }
                        FreezeManager.updateCachedUnfrozenCount(this, allEntries.count { !it.isFrozen })
                        updateHeaderAndList()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 添加应用弹窗（第三方 / 系统 分离） ----------------

    private fun showAddAppsDialog() {
        Toast.makeText(this, "正在加载应用…", Toast.LENGTH_SHORT).show()
        FreezeManager.ioExecutor.execute {
            val allApps = FreezeManager.loadAllInstallableApps(this)
            val userApps = allApps.filter { !it.isSystem }
            val systemApps = allApps.filter { it.isSystem }
            val managed = FreezeManager.getManagedPackages(this).toMutableSet()

            mainHandler.post {
                if (isFinishing) return@post

                var showingSystem = false
                var query = ""
                var filtered: List<AppEntry> = userApps
                var changed = false

                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(4))
                }

                val tabRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, dp(6))
                }
                val userTabBtn = TextView(this).apply {
                    text = "第三方 (${userApps.size})"
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                }
                val sysTabBtn = TextView(this).apply {
                    text = "系统 (${systemApps.size})"
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                }
                tabRow.addView(
                    userTabBtn,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
                )
                tabRow.addView(sysTabBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                val searchInput = EditText(this).apply {
                    hint = "搜索应用名或包名"
                    isSingleLine = true
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                }
                val appListView = ListView(this)

                val pickerAdapter = object : BaseAdapter() {
                    override fun getCount(): Int = filtered.size
                    override fun getItem(position: Int): AppEntry = filtered[position]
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
                            val cb = CheckBox(this@MainActivity).apply {
                                isFocusable = false
                                isClickable = false
                            }
                            val textCol = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(6), 0, 0, 0)
                            }
                            val nameTv = TextView(this@MainActivity).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            }
                            val pkgTv = TextView(this@MainActivity).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                                alpha = 0.6f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            }
                            textCol.addView(nameTv)
                            textCol.addView(pkgTv)
                            row.addView(cb)
                            row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                            holder = PickerHolder(cb, nameTv, pkgTv)
                            row.tag = holder
                        } else {
                            row = convertView as LinearLayout
                            holder = row.tag as PickerHolder
                        }

                        val item = getItem(position)
                        holder.cb.isChecked = managed.contains(item.packageName)
                        holder.nameTv.text = item.label
                        holder.pkgTv.text = item.packageName
                        return row
                    }
                }

                fun updatePickerState() {
                    stylePickerTab(userTabBtn, !showingSystem)
                    stylePickerTab(sysTabBtn, showingSystem)
                    val source = if (showingSystem) systemApps else userApps
                    filtered = if (query.isEmpty()) {
                        source
                    } else {
                        source.filter {
                            it.label.lowercase().contains(query) || it.packageName.lowercase().contains(query)
                        }
                    }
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

                appListView.adapter = pickerAdapter
                appListView.setOnItemClickListener { _, _, position, _ ->
                    val item = filtered.getOrNull(position) ?: return@setOnItemClickListener
                    changed = true
                    if (managed.contains(item.packageName)) {
                        managed.remove(item.packageName)
                        FreezeManager.ioExecutor.execute {
                            FreezeManager.removeManagedPackage(this, item.packageName)
                        }
                    } else {
                        managed.add(item.packageName)
                        val defaultTag = when {
                            item.isSystem -> "系统"
                            selectedTag != TAG_ALL && selectedTag != TAG_UNTAGGED -> selectedTag
                            else -> null
                        }
                        FreezeManager.addManagedPackage(this, item.packageName, defaultTag)
                    }
                    pickerAdapter.notifyDataSetChanged()
                }

                searchInput.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        query = s?.toString()?.trim()?.lowercase().orEmpty()
                        updatePickerState()
                    }
                })

                updatePickerState()
                container.addView(tabRow)
                container.addView(searchInput)
                container.addView(appListView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(400)))

                AlertDialog.Builder(this)
                    .setTitle("添加应用")
                    .setView(container)
                    .setPositiveButton("完成", null)
                    .setOnDismissListener { if (changed) refreshAllData() }
                    .show()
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
            setColor(
                if (selected) Color.parseColor("#1565C0")
                else Color.parseColor("#22888888")
            )
        }
    }

    // ---------------- 全局设置弹窗 ----------------

    private fun showGlobalModeDialog() {
        val modes = FreezeMode.entries.toTypedArray()
        val labels = modes.map { it.title }.toTypedArray()
        val current = modes.indexOf(FreezeManager.getFreezeMode(this))
        AlertDialog.Builder(this)
            .setTitle("全局默认冻结模式")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                FreezeManager.setFreezeMode(this, modes[which])
                Toast.makeText(this, "全局默认已切换为：${modes[which].shortName}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showTagManagerDialog() {
        val tags = FreezeManager.getAllTags(this)
        AlertDialog.Builder(this)
            .setTitle("管理标签（点击重命名或删除）")
            .setItems(tags.toTypedArray()) { _, which ->
                val target = tags[which]
                AlertDialog.Builder(this)
                    .setTitle("标签「$target」")
                    .setItems(arrayOf("重命名标签", "删除标签（仅清除归类）")) { _, action ->
                        if (action == 0) {
                            showRenameTagDialog(target)
                        } else {
                            FreezeManager.deleteTag(this, target)
                            if (selectedTag == target) selectedTag = TAG_ALL
                            refreshAllData()
                        }
                    }
                    .show()
            }
            .setNeutralButton("+ 新建标签") { _, _ -> showCreateTagDialog { refreshAllData() } }
            .setPositiveButton("关闭", null)
            .show()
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
                if (name.isNotEmpty()) {
                    FreezeManager.addCustomTag(this, name)
                    onCreated(name)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showRenameTagDialog(oldTag: String) {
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
                if (FreezeManager.renameTag(this, oldTag, newName)) {
                    if (selectedTag == oldTag) selectedTag = newName
                    refreshAllData()
                }
            }
            .setNegativeButton("取消", null)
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
                FreezeManager.ioExecutor.execute {
                    val ok = FreezeManager.clearDeviceOwnerSafely(this)
                    mainHandler.post {
                        Toast.makeText(this, if (ok) "已安全解除，所有应用已解冻" else "解除失败", Toast.LENGTH_LONG).show()
                        refreshAllData()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 图标异步加载（有界缓存 + 去重） ----------------

    private fun bindIcon(iconView: ImageView, pkg: String, frozen: Boolean) {
        iconView.colorFilter = if (frozen) frozenColorFilter else null
        iconView.alpha = if (frozen) 0.55f else 1.0f
        iconView.tag = pkg

        val cached = iconCache.get(pkg)
        if (cached != null) {
            iconView.setImageDrawable(cached)
            return
        }

        iconView.setImageResource(R.drawable.ic_launcher)
        if (loadingIcons.add(pkg)) {
            FreezeManager.ioExecutor.execute {
                val drawable = runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
                if (drawable != null) {
                    iconCache.put(pkg, drawable)
                }
                loadingIcons.remove(pkg)
                if (drawable != null) {
                    mainHandler.post {
                        if (iconView.tag == pkg) {
                            iconView.setImageDrawable(drawable)
                        } else {
                            // 视图复用期间已滚动，轻量刷新当前可见项
                            if (useGridView) gridAdapter.notifyDataSetChanged() else listAdapter.notifyDataSetChanged()
                        }
                    }
                }
            }
        }
    }

    // ---------------- 适配器 1：4 列高密度图标网格 ----------------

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
                    setPadding(dp(4), dp(7), dp(4), dp(7))
                }

                val iconBox = FrameLayout(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                }
                val icon = ImageView(this@MainActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER)
                }
                // 仅运行中显示右上角小绿点
                val activeDot = View(this@MainActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(9), dp(9), Gravity.TOP or Gravity.END)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#2E7D32"))
                        setStroke(dp(1), Color.WHITE)
                    }
                }
                // 仅单独指定了冻结模式时显示右下角微标
                val modeChip = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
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
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(2), dp(3), dp(2), 0)
                }

                cell.addView(iconBox)
                cell.addView(
                    nameTv,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )

                holder = GridHolder(icon, activeDot, modeChip, nameTv)
                cell.tag = holder
            } else {
                cell = convertView as LinearLayout
                holder = cell.tag as GridHolder
            }

            val item = getItem(position)
            bindIcon(holder.icon, item.packageName, item.isFrozen)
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
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                    }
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
            bindIcon(holder.icon, item.packageName, item.isFrozen)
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

    private class PickerHolder(
        val cb: CheckBox,
        val nameTv: TextView,
        val pkgTv: TextView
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

    companion object {
        private const val MENU_TOGGLE_VIEW = 1
        private const val MENU_ADD = 2
        private const val MENU_GLOBAL_MODE = 3
        private const val MENU_MANAGE_TAGS = 4
        private const val MENU_REFRESH = 5
        private const val MENU_CLEAR_DO = 6

        private const val TAG_ALL = "__ALL__"
        private const val TAG_UNTAGGED = "__UNTAGGED__"
    }
}
