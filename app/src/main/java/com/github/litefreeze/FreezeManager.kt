package com.github.litefreeze

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

enum class FreezeMode(val title: String, val shortName: String) {
    HIDE("隐藏（彻底屏蔽后台与图标）", "隐藏"),
    SUSPEND("停用（保留灰显图标，禁止运行）", "停用")
}

data class AppEntry(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val isHidden: Boolean,
    val isSuspended: Boolean,
    val tag: String,
    val modeOverride: FreezeMode?
) {
    val isFrozen: Boolean get() = isHidden || isSuspended

    val statusText: String
        get() = when {
            isHidden -> "已隐藏"
            isSuspended -> "已停用"
            else -> "运行中"
        }
}

data class PickerApp(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val isLaunchable: Boolean
)

data class ConfigAppItem(
    val packageName: String,
    val tag: String,
    val mode: FreezeMode?
)

data class ParsedConfig(
    val globalMode: FreezeMode?,
    val useGridView: Boolean?,
    val tags: List<String>,
    val apps: List<ConfigAppItem>
)

data class BatchEditResult(
    val added: Int,
    val removed: Int,
    val frozen: Int
)

data class ImportResult(
    val added: Int,
    val updated: Int,
    val removed: Int,
    val skippedMissing: Int,
    val skippedProtected: Int
)

object FreezeManager {
    private const val PREF_MAIN = "lite_freeze_prefs"
    private const val PREF_MODES = "lite_freeze_app_modes"
    private const val PREF_TAGS = "lite_freeze_app_tags"

    private const val KEY_MANAGED = "managed_packages"
    private const val KEY_MODE = "freeze_mode"
    private const val KEY_CUSTOM_TAGS = "custom_tags"
    private const val KEY_GRID_VIEW = "use_grid_view"
    private const val KEY_CACHED_UNFROZEN = "cached_unfrozen_count"
    private const val KEY_CACHED_IS_DO = "cached_is_device_owner"

    private const val CONFIG_SCHEMA_VERSION = 1
    private val DEFAULT_TAGS = listOf("低频", "购物", "社交", "系统")

    // 硬保护列表：禁止冻结极易导致非 Root 设备失控的核心组件
    private val CORE_PROTECTED_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.providers.settings",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller"
    )

    // 共享单线程执行器：空闲 10 秒后自动回收线程，确保后台零常驻开销
    val ioExecutor: ExecutorService = ThreadPoolExecutor(
        1, 1, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val stateLock = Any()
    private var managedCache: Set<String>? = null

    fun admin(context: Context): ComponentName =
        ComponentName(context.applicationContext, AdminReceiver::class.java)

    fun activateCommand(context: Context): String =
        "adb shell dpm set-device-owner ${context.packageName}/${AdminReceiver::class.java.name}"

    private fun dpm(context: Context): DevicePolicyManager =
        context.applicationContext.getSystemService(DevicePolicyManager::class.java)

    private fun mainPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_MAIN, Context.MODE_PRIVATE)

    private fun modePrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_MODES, Context.MODE_PRIVATE)

    private fun tagPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_TAGS, Context.MODE_PRIVATE)

    fun isProtectedPackage(context: Context, pkg: String): Boolean =
        pkg == context.packageName || CORE_PROTECTED_PACKAGES.contains(pkg)

    fun isDeviceOwner(context: Context): Boolean {
        val active = dpm(context).isDeviceOwnerApp(context.packageName)
        val prefs = mainPrefs(context)
        if (!prefs.contains(KEY_CACHED_IS_DO) || prefs.getBoolean(KEY_CACHED_IS_DO, !active) != active) {
            prefs.edit().putBoolean(KEY_CACHED_IS_DO, active).apply()
        }
        return active
    }

    fun getCachedIsDeviceOwner(context: Context): Boolean {
        val prefs = mainPrefs(context)
        return if (prefs.contains(KEY_CACHED_IS_DO)) {
            prefs.getBoolean(KEY_CACHED_IS_DO, false)
        } else {
            isDeviceOwner(context)
        }
    }

    fun getCachedUnfrozenCount(context: Context): Int =
        mainPrefs(context).getInt(KEY_CACHED_UNFROZEN, -1)

    fun updateCachedUnfrozenCount(context: Context, count: Int) {
        val safe = count.coerceAtLeast(0)
        val prefs = mainPrefs(context)
        if (prefs.getInt(KEY_CACHED_UNFROZEN, -1) != safe) {
            prefs.edit().putInt(KEY_CACHED_UNFROZEN, safe).apply()
        }
    }

    fun isGridView(context: Context): Boolean =
        mainPrefs(context).getBoolean(KEY_GRID_VIEW, true)

    fun setGridView(context: Context, grid: Boolean) {
        mainPrefs(context).edit().putBoolean(KEY_GRID_VIEW, grid).apply()
    }

    // ---------------- 全局与单应用冻结模式 ----------------

    fun getFreezeMode(context: Context): FreezeMode {
        val name = mainPrefs(context).getString(KEY_MODE, FreezeMode.HIDE.name)
        return parseMode(name) ?: FreezeMode.HIDE
    }

    fun setFreezeMode(context: Context, mode: FreezeMode) {
        mainPrefs(context).edit().putString(KEY_MODE, mode.name).apply()
    }

    fun getAppModeOverride(context: Context, pkg: String): FreezeMode? =
        parseMode(modePrefs(context).getString(pkg, null))

    fun getEffectiveMode(context: Context, pkg: String): FreezeMode =
        getAppModeOverride(context, pkg) ?: getFreezeMode(context)

    fun setAppModeOverride(context: Context, pkg: String, mode: FreezeMode?): Boolean {
        synchronized(stateLock) {
            val editor = modePrefs(context).edit()
            if (mode == null) editor.remove(pkg) else editor.putString(pkg, mode.name)
            editor.apply()
        }

        val mgr = dpm(context)
        if (!mgr.isDeviceOwnerApp(context.packageName)) return true
        val comp = admin(context)
        val targetMode = mode ?: getFreezeMode(context)

        val hidden = isHiddenSafe(mgr, comp, pkg)
        val suspended = if (hidden) false else isSuspendedSafe(mgr, comp, pkg)
        if (!hidden && !suspended) return true

        val alreadyMatches = (targetMode == FreezeMode.HIDE && hidden) ||
            (targetMode == FreezeMode.SUSPEND && suspended)
        if (alreadyMatches) return true

        unfreezeInternal(mgr, comp, pkg, hidden, suspended)
        return freezeWithMode(mgr, comp, pkg, targetMode)
    }

    private fun parseMode(name: String?): FreezeMode? {
        if (name.isNullOrBlank()) return null
        return FreezeMode.entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
    }

    // ---------------- 标签管理 ----------------

    fun getAllTags(context: Context): List<String> = synchronized(stateLock) {
        val result = LinkedHashSet<String>()
        val saved = mainPrefs(context).getStringSet(KEY_CUSTOM_TAGS, null)
        if (saved == null) {
            result.addAll(DEFAULT_TAGS)
        } else {
            saved.map { it.trim() }.filter { it.isNotEmpty() }.forEach { result.add(it) }
        }
        val tPrefs = tagPrefs(context)
        for (pkg in getManagedPackagesLocked(context)) {
            val t = tPrefs.getString(pkg, null)?.trim().orEmpty()
            if (t.isNotEmpty()) result.add(t)
        }
        result.toList().sorted()
    }

    fun addCustomTag(context: Context, rawTag: String): Boolean {
        val tag = rawTag.trim()
        if (tag.isEmpty()) return false
        synchronized(stateLock) {
            val current = getAllTags(context).toMutableSet()
            if (current.add(tag)) {
                mainPrefs(context).edit().putStringSet(KEY_CUSTOM_TAGS, current).apply()
            }
        }
        return true
    }

    fun renameTag(context: Context, oldTag: String, rawNewTag: String): Boolean {
        val newTag = rawNewTag.trim()
        if (newTag.isEmpty() || newTag == oldTag) return false
        synchronized(stateLock) {
            val tags = getAllTags(context).toMutableSet()
            tags.remove(oldTag)
            tags.add(newTag)
            mainPrefs(context).edit().putStringSet(KEY_CUSTOM_TAGS, tags).apply()

            val tPrefs = tagPrefs(context)
            val editor = tPrefs.edit()
            for ((pkg, value) in tPrefs.all) {
                if (value == oldTag) editor.putString(pkg, newTag)
            }
            editor.apply()
        }
        return true
    }

    fun deleteTag(context: Context, tag: String) {
        synchronized(stateLock) {
            val tags = getAllTags(context).toMutableSet()
            tags.remove(tag)
            mainPrefs(context).edit().putStringSet(KEY_CUSTOM_TAGS, tags).apply()

            val tPrefs = tagPrefs(context)
            val editor = tPrefs.edit()
            for ((pkg, value) in tPrefs.all) {
                if (value == tag) editor.remove(pkg)
            }
            editor.apply()
        }
    }

    fun getAppTag(context: Context, pkg: String): String =
        tagPrefs(context).getString(pkg, null)?.trim().orEmpty()

    fun setAppTag(context: Context, pkg: String, rawTag: String) {
        val tag = rawTag.trim()
        synchronized(stateLock) {
            if (tag.isEmpty()) {
                tagPrefs(context).edit().remove(pkg).apply()
            } else {
                addCustomTag(context, tag)
                tagPrefs(context).edit().putString(pkg, tag).apply()
            }
        }
    }

    // ---------------- 受管列表（线程安全 + 批量原子提交） ----------------

    fun getManagedPackages(context: Context): Set<String> = synchronized(stateLock) {
        getManagedPackagesLocked(context)
    }

    private fun getManagedPackagesLocked(context: Context): Set<String> {
        managedCache?.let { return it }
        val loaded = mainPrefs(context).getStringSet(KEY_MANAGED, emptySet())?.toSet() ?: emptySet()
        managedCache = loaded
        return loaded
    }

    fun removeManagedPackage(context: Context, pkg: String) {
        val mgr = dpm(context)
        if (mgr.isDeviceOwnerApp(context.packageName)) {
            unfreezeInternal(mgr, admin(context), pkg, checkHidden = true, checkSuspended = true)
        }
        synchronized(stateLock) {
            val next = getManagedPackagesLocked(context).toMutableSet()
            if (next.remove(pkg)) {
                managedCache = next
                mainPrefs(context).edit().putStringSet(KEY_MANAGED, next).apply()
            }
            modePrefs(context).edit().remove(pkg).apply()
            tagPrefs(context).edit().remove(pkg).apply()
        }
    }

    /**
     * 批量保存“添加应用”弹窗的勾选变更：单次落盘 + 批量解冻移出项 + 可选立即冻结新增项。
     */
    fun applyManagedEdits(
        context: Context,
        toAdd: Collection<PickerApp>,
        toRemove: Collection<String>,
        defaultTagForUserApps: String?,
        freezeAdded: Boolean
    ): BatchEditResult {
        val validAdd = toAdd.filter { !isProtectedPackage(context, it.packageName) }
        val removeList = toRemove.toList()

        // 1. 移出前批量安全解冻
        if (removeList.isNotEmpty()) {
            val mgr = dpm(context)
            if (mgr.isDeviceOwnerApp(context.packageName)) {
                unfreezePackagesInternal(mgr, admin(context), removeList)
            }
        }

        // 2. 一次性更新本地存储与缓存
        val addedPkgs = ArrayList<String>(validAdd.size)
        var removedCount = 0
        synchronized(stateLock) {
            val nextManaged = getManagedPackagesLocked(context).toMutableSet()
            val tPrefs = tagPrefs(context)
            val tagEditor = tPrefs.edit()
            val modeEditor = modePrefs(context).edit()
            val tagsToEnsure = LinkedHashSet<String>()

            for (pkg in removeList) {
                if (nextManaged.remove(pkg)) removedCount++
                tagEditor.remove(pkg)
                modeEditor.remove(pkg)
            }

            for (app in validAdd) {
                if (nextManaged.add(app.packageName)) {
                    addedPkgs.add(app.packageName)
                }
                val existingTag = tPrefs.getString(app.packageName, null)?.trim().orEmpty()
                if (existingTag.isEmpty()) {
                    val autoTag = when {
                        app.isSystem -> "系统"
                        !defaultTagForUserApps.isNullOrBlank() -> defaultTagForUserApps.trim()
                        else -> ""
                    }
                    if (autoTag.isNotEmpty()) {
                        tagEditor.putString(app.packageName, autoTag)
                        tagsToEnsure.add(autoTag)
                    }
                }
            }

            managedCache = nextManaged
            val mainEditor = mainPrefs(context).edit().putStringSet(KEY_MANAGED, nextManaged)
            if (tagsToEnsure.isNotEmpty()) {
                val allTags = getAllTags(context).toMutableSet()
                allTags.addAll(tagsToEnsure)
                mainEditor.putStringSet(KEY_CUSTOM_TAGS, allTags)
            }
            mainEditor.apply()
            tagEditor.apply()
            modeEditor.apply()
        }

        // 3. 若勾选了“保存后立即冻结”，一次性批量冻结新增项
        val frozenCount = if (freezeAdded && addedPkgs.isNotEmpty()) {
            freezePackages(context, addedPkgs)
        } else {
            0
        }

        return BatchEditResult(addedPkgs.size, removedCount, frozenCount)
    }

    // ---------------- JSON 配置导入 / 导出 ----------------

    fun exportConfigJson(context: Context): String {
        val snapshot = synchronized(stateLock) {
            val managed = getManagedPackagesLocked(context).sorted()
            val tags = getAllTags(context)
            val allTags = tagPrefs(context).all
            val allModes = modePrefs(context).all
            val globalMode = getFreezeMode(context)
            val grid = isGridView(context)
            Triple(Triple(globalMode, grid, tags), managed, Pair(allTags, allModes))
        }

        val (meta, managed, maps) = snapshot
        val (globalMode, grid, tags) = meta
        val (allTags, allModes) = maps

        val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val root = JSONObject().apply {
            put("version", CONFIG_SCHEMA_VERSION)
            put("exportedAt", formatter.format(Date()))
            put("globalMode", globalMode.name)
            put("useGridView", grid)
            put("tags", JSONArray().apply { tags.forEach { put(it) } })
            put("apps", JSONArray().apply {
                for (pkg in managed) {
                    val item = JSONObject().put("packageName", pkg)
                    val t = (allTags[pkg] as? String)?.trim().orEmpty()
                    if (t.isNotEmpty()) item.put("tag", t)
                    val m = parseMode(allModes[pkg] as? String)
                    if (m != null) item.put("mode", m.name)
                    put(item)
                }
            })
        }
        return root.toString(2)
    }

    fun parseConfigJson(rawJson: String): Result<ParsedConfig> = runCatching {
        val cleaned = rawJson.trimStart('\uFEFF').trim()
        if (cleaned.isEmpty()) throw IllegalArgumentException("配置内容为空")

        val root = JSONObject(cleaned)
        if (!root.has("apps")) {
            throw IllegalArgumentException("无效配置：缺少 apps 字段")
        }

        val globalMode = if (root.has("globalMode")) parseMode(root.optString("globalMode")) else null
        val useGridView = if (root.has("useGridView")) root.optBoolean("useGridView") else null

        val tags = LinkedHashSet<String>()
        root.optJSONArray("tags")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.optString(i).trim()
                if (t.isNotEmpty()) tags.add(t)
            }
        }

        val appsArray = root.getJSONArray("apps")
        val dedup = LinkedHashMap<String, ConfigAppItem>()
        for (i in 0 until appsArray.length()) {
            val elem = appsArray.opt(i) ?: continue
            val item = when (elem) {
                is JSONObject -> {
                    val pkg = elem.optString("packageName").trim()
                    if (pkg.isEmpty()) continue
                    val tag = elem.optString("tag").trim()
                    val mode = parseMode(elem.optString("mode"))
                    if (tag.isNotEmpty()) tags.add(tag)
                    ConfigAppItem(pkg, tag, mode)
                }
                is String -> {
                    val pkg = elem.trim()
                    if (pkg.isEmpty()) continue
                    ConfigAppItem(pkg, "", null)
                }
                else -> continue
            }
            dedup[item.packageName] = item
        }

        ParsedConfig(
            globalMode = globalMode,
            useGridView = useGridView,
            tags = tags.toList().sorted(),
            apps = dedup.values.toList()
        )
    }

    @Suppress("DEPRECATION")
    fun importConfig(context: Context, config: ParsedConfig, replaceAll: Boolean): ImportResult {
        val pm = context.packageManager
        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        val comp = admin(context)

        // 一次扫描获取当前设备所有有效包（含已隐藏包）
        val presentPackages = HashSet<String>()
        for (info in pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)) {
            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (installed || (isDo && isHiddenSafe(mgr, comp, info.packageName))) {
                presentPackages.add(info.packageName)
            }
        }

        var skippedProtected = 0
        var skippedMissing = 0
        val validItems = ArrayList<ConfigAppItem>(config.apps.size)
        for (item in config.apps) {
            when {
                isProtectedPackage(context, item.packageName) -> skippedProtected++
                !presentPackages.contains(item.packageName) -> skippedMissing++
                else -> validItems.add(item)
            }
        }

        val validPkgSet = validItems.mapTo(HashSet()) { it.packageName }
        val toRemove = if (replaceAll) {
            getManagedPackages(context).filterNot { it in validPkgSet }
        } else {
            emptyList()
        }

        // 覆盖模式下，被移出的应用先自动安全解冻
        if (isDo && toRemove.isNotEmpty()) {
            unfreezePackagesInternal(mgr, comp, toRemove)
        }

        var added = 0
        var updated = 0

        synchronized(stateLock) {
            val currentManaged = getManagedPackagesLocked(context)
            val nextManaged = if (replaceAll) LinkedHashSet() else LinkedHashSet(currentManaged)
            val mainEditor = mainPrefs(context).edit()
            val tagEditor = tagPrefs(context).edit()
            val modeEditor = modePrefs(context).edit()

            if (replaceAll) {
                for (pkg in toRemove) {
                    tagEditor.remove(pkg)
                    modeEditor.remove(pkg)
                }
                config.globalMode?.let { mainEditor.putString(KEY_MODE, it.name) }
                config.useGridView?.let { mainEditor.putBoolean(KEY_GRID_VIEW, it) }
            }

            val nextTags = if (replaceAll) {
                LinkedHashSet(config.tags)
            } else {
                LinkedHashSet(getAllTags(context)).apply { addAll(config.tags) }
            }

            for (item in validItems) {
                if (item.packageName in currentManaged) {
                    updated++
                } else {
                    added++
                }
                nextManaged.add(item.packageName)

                if (item.tag.isNotEmpty()) {
                    tagEditor.putString(item.packageName, item.tag)
                    nextTags.add(item.tag)
                } else if (replaceAll) {
                    tagEditor.remove(item.packageName)
                }

                if (item.mode != null) {
                    modeEditor.putString(item.packageName, item.mode.name)
                } else if (replaceAll) {
                    modeEditor.remove(item.packageName)
                }
            }

            managedCache = nextManaged
            mainEditor.putStringSet(KEY_MANAGED, nextManaged)
            mainEditor.putStringSet(KEY_CUSTOM_TAGS, nextTags)
            mainEditor.apply()
            tagEditor.apply()
            modeEditor.apply()
        }

        if (isDo) {
            updateCachedUnfrozenCount(context, countUnfrozenFast(context, getManagedPackages(context)))
        }

        return ImportResult(
            added = added,
            updated = updated,
            removed = toRemove.size,
            skippedMissing = skippedMissing,
            skippedProtected = skippedProtected
        )
    }

    // ---------------- 冻结 / 解冻核心（最小 IPC） ----------------

    private fun isHiddenSafe(mgr: DevicePolicyManager, comp: ComponentName, pkg: String): Boolean =
        runCatching { mgr.isApplicationHidden(comp, pkg) }.getOrDefault(false)

    private fun isSuspendedSafe(mgr: DevicePolicyManager, comp: ComponentName, pkg: String): Boolean =
        runCatching { mgr.isPackageSuspended(comp, pkg) }.getOrDefault(false)

    private fun freezeWithMode(
        mgr: DevicePolicyManager,
        comp: ComponentName,
        pkg: String,
        mode: FreezeMode
    ): Boolean = when (mode) {
        FreezeMode.HIDE -> runCatching { mgr.setApplicationHidden(comp, pkg, true) }.getOrDefault(false)
        FreezeMode.SUSPEND -> runCatching {
            mgr.setPackagesSuspended(comp, arrayOf(pkg), true).isEmpty()
        }.getOrDefault(false)
    }

    private fun unfreezeInternal(
        mgr: DevicePolicyManager,
        comp: ComponentName,
        pkg: String,
        checkHidden: Boolean,
        checkSuspended: Boolean
    ): Boolean {
        var ok = true
        if (checkHidden && isHiddenSafe(mgr, comp, pkg)) {
            ok = runCatching { mgr.setApplicationHidden(comp, pkg, false) }.getOrDefault(false) && ok
        }
        if (checkSuspended && isSuspendedSafe(mgr, comp, pkg)) {
            ok = runCatching { mgr.setPackagesSuspended(comp, arrayOf(pkg), false).isEmpty() }.getOrDefault(false) && ok
        }
        return ok
    }

    private fun unfreezePackagesInternal(
        mgr: DevicePolicyManager,
        comp: ComponentName,
        packages: Collection<String>
    ) {
        val suspendedBatch = ArrayList<String>()
        for (pkg in packages) {
            if (isHiddenSafe(mgr, comp, pkg)) {
                runCatching { mgr.setApplicationHidden(comp, pkg, false) }
            }
            if (isSuspendedSafe(mgr, comp, pkg)) {
                suspendedBatch.add(pkg)
            }
        }
        if (suspendedBatch.isNotEmpty()) {
            runCatching { mgr.setPackagesSuspended(comp, suspendedBatch.toTypedArray(), false) }
        }
    }

    fun freeze(context: Context, pkg: String): Boolean {
        if (isProtectedPackage(context, pkg)) return false
        val mgr = dpm(context)
        if (!mgr.isDeviceOwnerApp(context.packageName)) return false
        return freezeWithMode(mgr, admin(context), pkg, getEffectiveMode(context, pkg))
    }

    fun unfreeze(context: Context, pkg: String): Boolean {
        val mgr = dpm(context)
        if (!mgr.isDeviceOwnerApp(context.packageName)) return false
        return unfreezeInternal(mgr, admin(context), pkg, checkHidden = true, checkSuspended = true)
    }

    fun freezePackages(context: Context, packages: Collection<String>): Int {
        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        mainPrefs(context).edit().putBoolean(KEY_CACHED_IS_DO, isDo).apply()
        if (!isDo) return 0

        val comp = admin(context)
        val globalMode = getFreezeMode(context)
        val overrides = modePrefs(context).all

        val suspendBatch = ArrayList<String>()
        var frozenCount = 0

        for (pkg in packages) {
            if (isProtectedPackage(context, pkg)) continue
            if (isHiddenSafe(mgr, comp, pkg) || isSuspendedSafe(mgr, comp, pkg)) continue

            val mode = parseMode(overrides[pkg] as? String) ?: globalMode
            if (mode == FreezeMode.HIDE) {
                if (runCatching { mgr.setApplicationHidden(comp, pkg, true) }.getOrDefault(false)) {
                    frozenCount++
                }
            } else {
                suspendBatch.add(pkg)
            }
        }

        if (suspendBatch.isNotEmpty()) {
            val failed = runCatching {
                mgr.setPackagesSuspended(comp, suspendBatch.toTypedArray(), true).toSet()
            }.getOrElse { suspendBatch.toSet() }
            frozenCount += suspendBatch.count { it !in failed }
        }
        return frozenCount
    }

    fun freezeAllManaged(context: Context): Int {
        val managed = getManagedPackages(context)
        val count = freezePackages(context, managed)
        updateCachedUnfrozenCount(context, countUnfrozenFast(context, managed))
        return count
    }

    private fun countUnfrozenFast(context: Context, managed: Set<String>): Int {
        val mgr = dpm(context)
        if (!mgr.isDeviceOwnerApp(context.packageName)) return 0
        val comp = admin(context)
        var unfrozen = 0
        for (pkg in managed) {
            if (!isHiddenSafe(mgr, comp, pkg) && !isSuspendedSafe(mgr, comp, pkg)) {
                unfrozen++
            }
        }
        return unfrozen
    }

    fun launchApp(context: Context, pkg: String): Boolean {
        val mgr = dpm(context)
        if (mgr.isDeviceOwnerApp(context.packageName)) {
            val comp = admin(context)
            val wasHidden = isHiddenSafe(mgr, comp, pkg)
            val wasSuspended = if (wasHidden) false else isSuspendedSafe(mgr, comp, pkg)
            if (wasHidden || wasSuspended) {
                unfreezeInternal(mgr, comp, pkg, wasHidden, wasSuspended)
                val cached = getCachedUnfrozenCount(context)
                if (cached >= 0) updateCachedUnfrozenCount(context, cached + 1)
            }
        }
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    // ---------------- 应用扫描（单包增量 / 主列表 / 添加选择器） ----------------

    @Suppress("DEPRECATION")
    fun loadSingleEntry(context: Context, pkg: String): AppEntry? {
        val pm = context.packageManager
        val info = runCatching {
            pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        }.getOrNull() ?: return null

        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        val comp = admin(context)
        val hidden = if (isDo) isHiddenSafe(mgr, comp, pkg) else false
        val suspended = if (isDo && !hidden) isSuspendedSafe(mgr, comp, pkg) else false
        val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
        if (!installed && !hidden) return null

        val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
        return AppEntry(
            packageName = pkg,
            label = label,
            isSystem = isSystem,
            isHidden = hidden,
            isSuspended = suspended,
            tag = getAppTag(context, pkg),
            modeOverride = getAppModeOverride(context, pkg)
        )
    }

    @Suppress("DEPRECATION")
    fun loadManagedEntries(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        val prefs = mainPrefs(context)
        if (!prefs.contains(KEY_CACHED_IS_DO) || prefs.getBoolean(KEY_CACHED_IS_DO, !isDo) != isDo) {
            prefs.edit().putBoolean(KEY_CACHED_IS_DO, isDo).apply()
        }

        val comp = admin(context)
        val managed = getManagedPackages(context)
        val allModes = modePrefs(context).all
        val allTags = tagPrefs(context).all

        val result = ArrayList<AppEntry>(managed.size)
        var unfrozenCount = 0

        for (pkg in managed) {
            val info = runCatching {
                pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }.getOrNull() ?: continue

            val hidden = if (isDo) isHiddenSafe(mgr, comp, pkg) else false
            val suspended = if (isDo && !hidden) isSuspendedSafe(mgr, comp, pkg) else false
            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (!installed && !hidden) continue

            if (!hidden && !suspended) unfrozenCount++

            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            val tag = (allTags[pkg] as? String)?.trim().orEmpty()
            val modeOverride = parseMode(allModes[pkg] as? String)

            result.add(AppEntry(pkg, label, isSystem, hidden, suspended, tag, modeOverride))
        }

        updateCachedUnfrozenCount(context, unfrozenCount)
        return result.sortedWith(compareBy<AppEntry> { it.isFrozen }.thenBy { it.label.lowercase() })
    }

    /**
     * 为“添加应用”弹窗扫描应用：单次查询带桌面图标的包集合，避免逐个查询 LaunchIntent 耗时耗电。
     */
    @Suppress("DEPRECATION")
    fun loadPickerApps(context: Context): List<PickerApp> {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchablePkgs = runCatching {
            pm.queryIntentActivities(
                launcherIntent,
                PackageManager.MATCH_ALL or PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
            ).mapTo(HashSet()) { it.activityInfo.packageName }
        }.getOrElse { HashSet() }

        val all = pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        val comp = admin(context)

        val result = ArrayList<PickerApp>(all.size)
        for (info in all) {
            val pkg = info.packageName
            if (isProtectedPackage(context, pkg)) continue

            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            val hidden = if (!installed && isDo) isHiddenSafe(mgr, comp, pkg) else false
            if (!installed && !hidden) continue

            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            result.add(
                PickerApp(
                    packageName = pkg,
                    label = label,
                    isSystem = isSystem,
                    isLaunchable = hidden || pkg in launchablePkgs
                )
            )
        }
        return result
    }

    @Suppress("DEPRECATION")
    fun clearDeviceOwnerSafely(context: Context): Boolean {
        val mgr = dpm(context)
        if (!mgr.isDeviceOwnerApp(context.packageName)) return true
        val comp = admin(context)
        val pm = context.packageManager

        val allPkgs = LinkedHashSet<String>()
        allPkgs.addAll(getManagedPackages(context))
        runCatching {
            pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
                .mapTo(allPkgs) { it.packageName }
        }
        unfreezePackagesInternal(mgr, comp, allPkgs)

        val cleared = runCatching {
            mgr.clearDeviceOwnerApp(context.packageName)
            !mgr.isDeviceOwnerApp(context.packageName)
        }.getOrDefault(false)

        if (cleared) {
            mainPrefs(context).edit()
                .putBoolean(KEY_CACHED_IS_DO, false)
                .putInt(KEY_CACHED_UNFROZEN, 0)
                .apply()
        }
        return cleared
    }
}
