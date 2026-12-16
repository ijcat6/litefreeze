package com.github.litefreeze

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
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
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val iconCache = ConcurrentHashMap<String, Drawable>()

    private lateinit var statusBanner: TextView
    private lateinit var freezeScopeBtn: Button
    private lateinit var tagBarContainer: LinearLayout
    private lateinit var listView: ListView
    private lateinit var emptyView: TextView
    private lateinit var adapter: ManagedAdapter

    private var allEntries: List<AppEntry> = emptyList()
    private var displayedEntries: List<AppEntry> = emptyList()
    private var selectedTag: String = TAG_ALL

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "LiteFreeze"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        statusBanner = TextView(this).apply {
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setOnClickListener {
                if (!FreezeManager.isDeviceOwner(this@MainActivity)) {
                    val cmd = FreezeManager.activateCommand(this@MainActivity)
                    getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("dpm", cmd))
                    Toast.makeText(this@MainActivity, "已复制激活命令", Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(
            statusBanner,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        val addBtn = Button(this).apply {
            text = "+ 添加应用"
            setOnClickListener { showAddAppsDialog() }
        }
        freezeScopeBtn = Button(this).apply {
            text = "一键冻结全部"
            setOnClickListener { runFreezeCurrentScope() }
        }
        actionBar.addView(
            addBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )
        actionBar.addView(
            freezeScopeBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(
            actionBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 横向标签分类栏
        tagBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(6))
        }
        val tagScrollView = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tagBarContainer)
        }
        root.addView(
            tagScrollView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        emptyView = TextView(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(48), dp(24), dp(48))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            alpha = 0.7f
            visibility = View.GONE
        }
        root.addView(
            emptyView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        adapter = ManagedAdapter()
        listView = ListView(this).apply {
            this.adapter = this@MainActivity.adapter
            clipToPadding = false
            setOnItemClickListener { _, _, position, _ ->
                val item = displayedEntries.getOrNull(position) ?: return@setOnItemClickListener
                if (!FreezeManager.isDeviceOwner(this@MainActivity) && item.isFrozen) {
                    Toast.makeText(this@MainActivity, "尚未激活设备所有者", Toast.LENGTH_SHORT).show()
                    return@setOnItemClickListener
                }
                executor.execute {
                    val launched = FreezeManager.launchApp(this@MainActivity, item.packageName)
                    mainHandler.post {
                        if (!launched) {
                            val msg = if (item.isSystem) {
                                "「${item.label}」无桌面启动入口，可长按管理"
                            } else {
                                "无法启动「${item.label}」"
                            }
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                        refreshData()
                    }
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val item = displayedEntries.getOrNull(position) ?: return@setOnItemLongClickListener true
                showItemMenuDialog(item)
                true
            }
        }
        root.addView(
            listView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        root.setOnApplyWindowInsetsListener { _, insets ->
            val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.systemBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            listView.setPadding(0, 0, 0, bottomInset + dp(12))
            insets
        }

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refreshData()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, MENU_GLOBAL_MODE, 0, "全局默认冻结模式")
        menu.add(0, MENU_MANAGE_TAGS, 1, "管理标签")
        menu.add(0, MENU_REFRESH, 2, "刷新状态")
        menu.add(0, MENU_CLEAR_DO, 3, "安全解除设备所有者")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            MENU_GLOBAL_MODE -> {
                showGlobalModeDialog()
                true
            }
            MENU_MANAGE_TAGS -> {
                showTagManagerDialog()
                true
            }
            MENU_REFRESH -> {
                refreshData()
                true
            }
            MENU_CLEAR_DO -> {
                showClearDeviceOwnerDialog()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun updateBanner() {
        val isDo = FreezeManager.isDeviceOwner(this)
        val mode = FreezeManager.getFreezeMode(this)
        freezeScopeBtn.isEnabled = isDo
        if (isDo) {
            statusBanner.setBackgroundColor(Color.parseColor("#1B5E20"))
            statusBanner.setTextColor(Color.WHITE)
            statusBanner.text = "DO 已激活（重启永久有效） · 全局默认：${mode.shortName} · 长按应用可单独设置模式与标签"
        } else {
            statusBanner.setBackgroundColor(Color.parseColor("#B71C1C"))
            statusBanner.setTextColor(Color.WHITE)
            statusBanner.text = "未激活设备所有者（点此复制 ADB 激活命令）：\n${FreezeManager.activateCommand(this)}"
        }
    }

    private fun refreshData() {
        updateBanner()
        executor.execute {
            val loaded = FreezeManager.loadManagedEntries(this)
            mainHandler.post {
                if (isFinishing) return@post
                allEntries = loaded
                renderTagBarAndFilter()
            }
        }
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

        // 组合显示的标签列表：有应用的标签 + 自定义空标签
        val availableTags = LinkedHashSet<String>()
        availableTags.addAll(tagCounts.keys.sorted())
        availableTags.addAll(FreezeManager.getAllTags(this))

        if (selectedTag != TAG_ALL && selectedTag != TAG_UNTAGGED && !availableTags.contains(selectedTag)) {
            selectedTag = TAG_ALL
        }
        if (selectedTag == TAG_UNTAGGED && untaggedCount == 0) {
            selectedTag = TAG_ALL
        }

        tagBarContainer.removeAllViews()
        tagBarContainer.addView(buildTagChip("全部 (${allEntries.size})", TAG_ALL))
        for (tag in availableTags) {
            val count = tagCounts[tag] ?: 0
            tagBarContainer.addView(buildTagChip("$tag ($count)", tag))
        }
        if (untaggedCount > 0) {
            tagBarContainer.addView(buildTagChip("未分类 ($untaggedCount)", TAG_UNTAGGED))
        }

        displayedEntries = when (selectedTag) {
            TAG_ALL -> allEntries
            TAG_UNTAGGED -> allEntries.filter { it.tag.isEmpty() }
            else -> allEntries.filter { it.tag == selectedTag }
        }

        freezeScopeBtn.text = when (selectedTag) {
            TAG_ALL -> "一键冻结全部"
            TAG_UNTAGGED -> "冻结未分类"
            else -> "冻结「$selectedTag」"
        }

        adapter.notifyDataSetChanged()
        if (displayedEntries.isEmpty()) {
            emptyView.text = if (allEntries.isEmpty()) {
                "冷冻室为空\n\n点击上方「+ 添加应用」添加三方或系统应用\n短按条目：自动解冻并启动\n长按条目：设置独立冻结模式 / 标签 / 移出"
            } else {
                "当前标签下暂无应用\n\n长按任意受管应用即可将其归入此标签"
            }
            emptyView.visibility = View.VISIBLE
            listView.visibility = View.GONE
        } else {
            emptyView.visibility = View.GONE
            listView.visibility = View.VISIBLE
        }
    }

    private fun buildTagChip(label: String, tagValue: String): TextView {
        val isSelected = (selectedTag == tagValue)
        return TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            if (isSelected) {
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(
                    if (isSelected) Color.parseColor("#1565C0")
                    else Color.parseColor("#26888888")
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                if (selectedTag != tagValue) {
                    selectedTag = tagValue
                    renderTagBarAndFilter()
                }
            }
        }
    }

    private fun runFreezeCurrentScope() {
        if (!FreezeManager.isDeviceOwner(this)) {
            Toast.makeText(this, "请先激活设备所有者", Toast.LENGTH_SHORT).show()
            return
        }
        val targets = displayedEntries.map { it.packageName }
        if (targets.isEmpty()) {
            Toast.makeText(this, "当前分类下没有可冻结的应用", Toast.LENGTH_SHORT).show()
            return
        }
        executor.execute {
            val count = FreezeManager.freezePackages(this, targets)
            mainHandler.post {
                val msg = if (count > 0) "已冻结 $count 个应用" else "当前列表应用均已冻结"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                refreshData()
            }
        }
    }

    private fun toggleSingle(entry: AppEntry) {
        if (!FreezeManager.isDeviceOwner(this)) {
            Toast.makeText(this, "请先激活设备所有者", Toast.LENGTH_SHORT).show()
            return
        }
        executor.execute {
            val ok = if (entry.isFrozen) {
                FreezeManager.unfreeze(this, entry.packageName)
            } else {
                FreezeManager.freeze(this, entry.packageName)
            }
            mainHandler.post {
                if (!ok) {
                    Toast.makeText(this, "操作失败：${entry.label}", Toast.LENGTH_SHORT).show()
                }
                refreshData()
            }
        }
    }

    // ---------------- 长按单应用配置菜单 ----------------

    private fun showItemMenuDialog(entry: AppEntry) {
        val globalMode = FreezeManager.getFreezeMode(this)
        val modeDesc = entry.modeOverride?.let { "独立·${it.shortName}" } ?: "跟随默认（${globalMode.shortName}）"
        val tagDesc = entry.tag.ifEmpty { "未分类" }
        val toggleLabel = if (entry.isFrozen) "立即解冻" else "立即冻结"

        val actions = arrayOf(
            "冻结模式：$modeDesc",
            "标签分类：$tagDesc",
            toggleLabel,
            "移出冷冻室（自动解冻）"
        )
        AlertDialog.Builder(this)
            .setTitle(entry.label)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showPerAppModeDialog(entry)
                    1 -> showPerAppTagDialog(entry)
                    2 -> toggleSingle(entry)
                    3 -> confirmRemoveEntry(entry)
                }
            }
            .show()
    }

    private fun showPerAppModeDialog(entry: AppEntry) {
        val globalMode = FreezeManager.getFreezeMode(this)
        val options = arrayOf(
            "跟随全局默认（当前：${globalMode.shortName}）",
            "独立指定：隐藏（彻底屏蔽后台与图标）",
            "独立指定：停用（保留灰显图标，禁止运行）"
        )
        val checked = when (entry.modeOverride) {
            null -> 0
            FreezeMode.HIDE -> 1
            FreezeMode.SUSPEND -> 2
        }
        AlertDialog.Builder(this)
            .setTitle("设置「${entry.label}」冻结模式")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                val targetOverride = when (which) {
                    1 -> FreezeMode.HIDE
                    2 -> FreezeMode.SUSPEND
                    else -> null
                }
                dialog.dismiss()
                executor.execute {
                    val ok = FreezeManager.setAppModeOverride(this, entry.packageName, targetOverride)
                    mainHandler.post {
                        if (!ok) {
                            Toast.makeText(this, "切换冻结状态失败，请重试", Toast.LENGTH_SHORT).show()
                        }
                        refreshData()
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
            add("清除标签（归入未分类）")
        }
        val currentIndex = if (entry.tag.isEmpty()) -1 else tags.indexOf(entry.tag)

        AlertDialog.Builder(this)
            .setTitle("为「${entry.label}」选择标签")
            .setSingleChoiceItems(items.toTypedArray(), currentIndex) { dialog, which ->
                dialog.dismiss()
                when {
                    which < tags.size -> {
                        FreezeManager.setAppTag(this, entry.packageName, tags[which])
                        refreshData()
                    }
                    which == tags.size -> {
                        showCreateTagDialog { createdTag ->
                            FreezeManager.setAppTag(this, entry.packageName, createdTag)
                            refreshData()
                        }
                    }
                    else -> {
                        FreezeManager.setAppTag(this, entry.packageName, "")
                        refreshData()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmRemoveEntry(entry: AppEntry) {
        AlertDialog.Builder(this)
            .setTitle("移出冷冻室")
            .setMessage("将「${entry.label}」移出列表？（若处于冻结状态会自动解冻）")
            .setPositiveButton("确定") { _, _ ->
                executor.execute {
                    FreezeManager.removeManagedPackage(this, entry.packageName)
                    mainHandler.post { refreshData() }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 添加应用弹窗（第三方 / 系统 分离） ----------------

    private fun showAddAppsDialog() {
        Toast.makeText(this, "正在扫描已安装应用…", Toast.LENGTH_SHORT).show()
        executor.execute {
            val allApps = FreezeManager.loadAllInstallableApps(this)
            val userApps = allApps.filter { !it.isSystem }
            val systemApps = allApps.filter { it.isSystem }
            val managed = FreezeManager.getManagedPackages(this).toMutableSet()

            mainHandler.post {
                if (isFinishing) return@post

                var showingSystem = false
                var query = ""
                var filtered: List<AppEntry> = userApps

                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(8), dp(14), dp(4))
                }

                // 顶部双分类切换条
                val tabRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, dp(6))
                }
                val userTabBtn = TextView(this).apply {
                    text = "第三方应用 (${userApps.size})"
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                }
                val sysTabBtn = TextView(this).apply {
                    text = "系统应用 (${systemApps.size})"
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                }
                tabRow.addView(
                    userTabBtn,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(6)
                    }
                )
                tabRow.addView(
                    sysTabBtn,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )

                val sysWarningTv = TextView(this).apply {
                    text = "提示：核心底层组件已自动过滤，但仍请仅勾选确认无害的预装或冗余系统应用。"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(Color.parseColor("#E65100"))
                    setPadding(dp(4), 0, dp(4), dp(6))
                    visibility = View.GONE
                }

                val searchInput = EditText(this).apply {
                    hint = "搜索应用名或包名"
                    isSingleLine = true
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
                                setPadding(dp(4), dp(9), dp(4), dp(9))
                            }
                            val cb = CheckBox(this@MainActivity).apply {
                                isFocusable = false
                                isClickable = false
                            }
                            val textCol = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(10), 0, 0, 0)
                            }
                            val nameTv = TextView(this@MainActivity).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            }
                            val pkgTv = TextView(this@MainActivity).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                                alpha = 0.65f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            }
                            textCol.addView(nameTv)
                            textCol.addView(pkgTv)
                            row.addView(cb)
                            row.addView(
                                textCol,
                                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            )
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
                    sysWarningTv.visibility = if (showingSystem) View.VISIBLE else View.GONE

                    val source = if (showingSystem) systemApps else userApps
                    filtered = if (query.isEmpty()) {
                        source
                    } else {
                        source.filter {
                            it.label.lowercase().contains(query) ||
                                it.packageName.lowercase().contains(query)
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
                    if (managed.contains(item.packageName)) {
                        managed.remove(item.packageName)
                        executor.execute { FreezeManager.removeManagedPackage(this, item.packageName) }
                    } else {
                        managed.add(item.packageName)
                        // 若从特定标签页进入则归入该标签；系统应用默认归入“系统”标签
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
                container.addView(sysWarningTv)
                container.addView(searchInput)
                container.addView(
                    appListView,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(360))
                )

                AlertDialog.Builder(this)
                    .setTitle("添加应用到冷冻室")
                    .setView(container)
                    .setPositiveButton("完成") { _, _ -> refreshData() }
                    .setOnDismissListener { refreshData() }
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
            // 使用默认主题前景色适配浅色/深色模式
            val typed = TypedValue()
            if (theme.resolveAttribute(android.R.attr.textColorPrimary, typed, true)) {
                tv.setTextColor(getColor(typed.resourceId))
            }
        }
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(
                if (selected) Color.parseColor("#1565C0")
                else Color.parseColor("#24888888")
            )
        }
    }

    // ---------------- 全局菜单弹窗 ----------------

    private fun showGlobalModeDialog() {
        val modes = FreezeMode.entries.toTypedArray()
        val labels = modes.map { it.title }.toTypedArray()
        val current = modes.indexOf(FreezeManager.getFreezeMode(this))
        AlertDialog.Builder(this)
            .setTitle("全局默认冻结模式")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                FreezeManager.setFreezeMode(this, modes[which])
                refreshData()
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
                    .setItems(arrayOf("重命名标签", "删除标签（仅清空归类，不移出应用）")) { _, action ->
                        if (action == 0) {
                            showRenameTagDialog(target)
                        } else {
                            FreezeManager.deleteTag(this, target)
                            if (selectedTag == target) selectedTag = TAG_ALL
                            refreshData()
                        }
                    }
                    .show()
            }
            .setNeutralButton("+ 新建标签") { _, _ ->
                showCreateTagDialog { refreshData() }
            }
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun showCreateTagDialog(onCreated: (String) -> Unit) {
        val input = EditText(this).apply {
            hint = "输入标签名（如：外卖、银行、工具）"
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
                if (name.isEmpty()) {
                    Toast.makeText(this, "标签名不能为空", Toast.LENGTH_SHORT).show()
                } else {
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
            .setTitle("重命名标签「$oldTag」")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val newName = input.text.toString().trim()
                if (FreezeManager.renameTag(this, oldTag, newName)) {
                    if (selectedTag == oldTag) selectedTag = newName
                    refreshData()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showClearDeviceOwnerDialog() {
        if (!FreezeManager.isDeviceOwner(this)) {
            Toast.makeText(this, "当前未激活设备所有者，可直接卸载", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("安全解除设备所有者")
            .setMessage("此操作会先自动解冻所有已隐藏/停用的应用，然后清除 LiteFreeze 的设备所有者权限，之后可随时正常卸载本应用。确定继续吗？")
            .setPositiveButton("确认解除") { _, _ ->
                executor.execute {
                    val ok = FreezeManager.clearDeviceOwnerSafely(this)
                    mainHandler.post {
                        Toast.makeText(
                            this,
                            if (ok) "已安全解除，所有应用均已解冻" else "解除失败，请重试",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshData()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 主列表适配器 ----------------

    private inner class ManagedAdapter : BaseAdapter() {
        override fun getCount(): Int = displayedEntries.size
        override fun getItem(position: Int): AppEntry = displayedEntries[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: RowHolder
            val row: LinearLayout
            if (convertView == null) {
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                }
                val icon = ImageView(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                }
                val col = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, dp(8), 0)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val titleRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val nameTv = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val sysBadgeTv = buildSmallBadge("#E65100").apply {
                    text = "系统"
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                }
                titleRow.addView(nameTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                titleRow.addView(sysBadgeTv)

                val badgeRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, 0)
                }
                val statusBadgeTv = buildSmallBadge("#2E7D32")
                val modeBadgeTv = buildSmallBadge("#546E7A").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(5) }
                }
                val tagBadgeTv = buildSmallBadge("#00796B").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(5) }
                }
                badgeRow.addView(statusBadgeTv)
                badgeRow.addView(modeBadgeTv)
                badgeRow.addView(tagBadgeTv)

                val pkgTv = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    alpha = 0.6f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }

                col.addView(titleRow)
                col.addView(badgeRow)
                col.addView(pkgTv)

                val actionBtn = Button(this@MainActivity).apply {
                    isFocusable = false
                    isFocusableInTouchMode = false
                    minWidth = dp(64)
                    minimumWidth = dp(64)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                }

                row.addView(icon)
                row.addView(col)
                row.addView(actionBtn)

                holder = RowHolder(icon, nameTv, sysBadgeTv, statusBadgeTv, modeBadgeTv, tagBadgeTv, pkgTv, actionBtn)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as RowHolder
            }

            val item = getItem(position)
            holder.nameTv.text = item.label
            holder.pkgTv.text = item.packageName
            holder.sysBadgeTv.visibility = if (item.isSystem) View.VISIBLE else View.GONE

            holder.statusBadgeTv.text = item.statusText
            val statusColor = when {
                item.isHidden -> "#1976D2"
                item.isSuspended -> "#6A1B9A"
                else -> "#2E7D32"
            }
            (holder.statusBadgeTv.background as GradientDrawable).setColor(Color.parseColor(statusColor))

            if (item.modeOverride != null) {
                holder.modeBadgeTv.visibility = View.VISIBLE
                holder.modeBadgeTv.text = "独立·${item.modeOverride.shortName}"
            } else {
                holder.modeBadgeTv.visibility = View.GONE
            }

            if (item.tag.isNotEmpty()) {
                holder.tagBadgeTv.visibility = View.VISIBLE
                holder.tagBadgeTv.text = "#${item.tag}"
            } else {
                holder.tagBadgeTv.visibility = View.GONE
            }

            holder.icon.alpha = if (item.isFrozen) 0.45f else 1.0f
            holder.actionBtn.text = if (item.isFrozen) "解冻" else "冻结"
            holder.actionBtn.setOnClickListener { toggleSingle(item) }

            val cached = iconCache[item.packageName]
            if (cached != null) {
                holder.icon.setImageDrawable(cached)
            } else {
                holder.icon.setImageResource(R.drawable.ic_launcher)
                val targetPkg = item.packageName
                holder.icon.tag = targetPkg
                executor.execute {
                    val drawable = runCatching {
                        packageManager.getApplicationIcon(targetPkg)
                    }.getOrNull()
                    if (drawable != null) {
                        iconCache[targetPkg] = drawable
                        mainHandler.post {
                            if (holder.icon.tag == targetPkg) {
                                holder.icon.setImageDrawable(drawable)
                            }
                        }
                    }
                }
            }
            return row
        }
    }

    private fun buildSmallBadge(hexColor: String): TextView = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setPadding(dp(5), dp(1), dp(5), dp(1))
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(4).toFloat()
            setColor(Color.parseColor(hexColor))
        }
    }

    private class PickerHolder(
        val cb: CheckBox,
        val nameTv: TextView,
        val pkgTv: TextView
    )

    private class RowHolder(
        val icon: ImageView,
        val nameTv: TextView,
        val sysBadgeTv: TextView,
        val statusBadgeTv: TextView,
        val modeBadgeTv: TextView,
        val tagBadgeTv: TextView,
        val pkgTv: TextView,
        val actionBtn: Button
    )

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val MENU_GLOBAL_MODE = 1
        private const val MENU_MANAGE_TAGS = 2
        private const val MENU_REFRESH = 3
        private const val MENU_CLEAR_DO = 4

        private const val TAG_ALL = "__ALL__"
        private const val TAG_UNTAGGED = "__UNTAGGED__"
    }
}
