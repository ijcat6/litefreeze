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
    private lateinit var freezeAllBtn: Button
    private lateinit var listView: ListView
    private lateinit var emptyView: TextView
    private lateinit var adapter: ManagedAdapter

    private var entries: List<AppEntry> = emptyList()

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
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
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
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val addBtn = Button(this).apply {
            text = "+ 添加应用"
            setOnClickListener { showAddAppsDialog() }
        }
        freezeAllBtn = Button(this).apply {
            text = "一键冻结全部"
            setOnClickListener { runFreezeAll() }
        }

        actionBar.addView(addBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        actionBar.addView(freezeAllBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(
            actionBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        emptyView = TextView(this).apply {
            text = "冷冻室为空\n\n点击上方「+ 添加应用」选择低频第三方应用\n短按条目：自动解冻并启动\n长按条目：移出冷冻室并解冻"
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
                val item = entries.getOrNull(position) ?: return@setOnItemClickListener
                if (!FreezeManager.isDeviceOwner(this@MainActivity) && item.isFrozen) {
                    Toast.makeText(this@MainActivity, "尚未激活设备所有者", Toast.LENGTH_SHORT).show()
                    return@setOnItemClickListener
                }
                executor.execute {
                    val launched = FreezeManager.launchApp(this@MainActivity, item.packageName)
                    mainHandler.post {
                        if (!launched) {
                            Toast.makeText(this@MainActivity, "无法启动 ${item.label}", Toast.LENGTH_SHORT).show()
                        }
                        refreshData()
                    }
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val item = entries.getOrNull(position) ?: return@setOnItemLongClickListener true
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("移出冷冻室")
                    .setMessage("将「${item.label}」移出列表？（若处于冻结状态会自动解冻）")
                    .setPositiveButton("确定") { _, _ ->
                        executor.execute {
                            FreezeManager.removeManagedPackage(this@MainActivity, item.packageName)
                            mainHandler.post { refreshData() }
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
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

        // 适配 Android 15 底部手势导航栏内边距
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
        menu.add(0, MENU_MODE, 0, "切换冻结模式")
        menu.add(0, MENU_REFRESH, 1, "刷新状态")
        menu.add(0, MENU_CLEAR_DO, 2, "安全解除设备所有者")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            MENU_MODE -> {
                showModeDialog()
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
        freezeAllBtn.isEnabled = isDo
        if (isDo) {
            statusBanner.setBackgroundColor(Color.parseColor("#1B5E20"))
            statusBanner.setTextColor(Color.WHITE)
            statusBanner.text = "设备所有者已激活（重启永久有效） · 当前模式：${mode.title}"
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
                entries = loaded
                adapter.notifyDataSetChanged()
                emptyView.visibility = if (loaded.isEmpty()) View.VISIBLE else View.GONE
                listView.visibility = if (loaded.isEmpty()) View.GONE else View.VISIBLE
            }
        }
    }

    private fun runFreezeAll() {
        if (!FreezeManager.isDeviceOwner(this)) {
            Toast.makeText(this, "请先激活设备所有者", Toast.LENGTH_SHORT).show()
            return
        }
        executor.execute {
            val count = FreezeManager.freezeAllManaged(this)
            mainHandler.post {
                val msg = if (count > 0) "已冻结 $count 个应用" else "所有受管应用均已冻结"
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

    private fun showAddAppsDialog() {
        Toast.makeText(this, "正在扫描已安装应用…", Toast.LENGTH_SHORT).show()
        executor.execute {
            val allApps = FreezeManager.loadUserApps(this)
            val managed = FreezeManager.getManagedPackages(this).toMutableSet()
            mainHandler.post {
                if (isFinishing) return@post

                var filtered = allApps
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(8), dp(16), dp(8))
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
                        val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(4), dp(10), dp(4), dp(10))

                            val cb = CheckBox(this@MainActivity).apply {
                                isFocusable = false
                                isClickable = false
                            }
                            val textCol = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(10), 0, 0, 0)
                            }
                            val nameTv = TextView(this@MainActivity).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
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
                            addView(cb)
                            addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                            tag = Triple(cb, nameTv, pkgTv)
                        }

                        @Suppress("UNCHECKED_CAST")
                        val (cb, nameTv, pkgTv) = row.tag as Triple<CheckBox, TextView, TextView>
                        val item = getItem(position)
                        cb.isChecked = managed.contains(item.packageName)
                        nameTv.text = item.label
                        pkgTv.text = item.packageName
                        return row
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
                        FreezeManager.addManagedPackage(this, item.packageName)
                    }
                    pickerAdapter.notifyDataSetChanged()
                }

                searchInput.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        val q = s?.toString()?.trim()?.lowercase().orEmpty()
                        filtered = if (q.isEmpty()) {
                            allApps
                        } else {
                            allApps.filter {
                                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
                            }
                        }
                        pickerAdapter.notifyDataSetChanged()
                    }
                })

                container.addView(searchInput)
                container.addView(
                    appListView,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(380))
                )

                AlertDialog.Builder(this)
                    .setTitle("选择要管理的第三方应用 (${allApps.size})")
                    .setView(container)
                    .setPositiveButton("完成") { _, _ -> refreshData() }
                    .setOnDismissListener { refreshData() }
                    .show()
            }
        }
    }

    private fun showModeDialog() {
        val modes = FreezeMode.entries.toTypedArray()
        val labels = modes.map { it.title }.toTypedArray()
        val current = modes.indexOf(FreezeManager.getFreezeMode(this))
        AlertDialog.Builder(this)
            .setTitle("选择冻结模式")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                FreezeManager.setFreezeMode(this, modes[which])
                updateBanner()
                dialog.dismiss()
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

    private inner class ManagedAdapter : BaseAdapter() {
        override fun getCount(): Int = entries.size
        override fun getItem(position: Int): AppEntry = entries[position]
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
                val nameTv = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val subRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val badgeTv = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(dp(6), dp(1), dp(6), dp(1))
                    setTextColor(Color.WHITE)
                }
                val pkgTv = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    alpha = 0.65f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(6), 0, 0, 0)
                }
                subRow.addView(badgeTv)
                subRow.addView(pkgTv)
                col.addView(nameTv)
                col.addView(subRow)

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

                holder = RowHolder(icon, nameTv, badgeTv, pkgTv, actionBtn)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as RowHolder
            }

            val item = getItem(position)
            holder.nameTv.text = item.label
            holder.pkgTv.text = item.packageName
            holder.badgeTv.text = item.statusText
            holder.badgeTv.background = GradientDrawable().apply {
                cornerRadius = dp(4).toFloat()
                setColor(Color.parseColor(if (item.isFrozen) "#1976D2" else "#2E7D32"))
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

    private class RowHolder(
        val icon: ImageView,
        val nameTv: TextView,
        val badgeTv: TextView,
        val pkgTv: TextView,
        val actionBtn: Button
    )

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val MENU_MODE = 1
        private const val MENU_REFRESH = 2
        private const val MENU_CLEAR_DO = 3
    }
}
