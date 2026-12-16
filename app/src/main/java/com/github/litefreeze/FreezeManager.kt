package com.github.litefreeze

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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

    private val DEFAULT_TAGS = listOf("低频", "购物", "社交", "系统")

    // 硬保护列表：禁止冻结核心系统组件，防止非 Root 设备失控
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

    // 共享单线程执行器：空闲 10 秒后自动销毁线程，确保后台零线程常驻
    val ioExecutor: ExecutorService = ThreadPoolExecutor(
        1, 1, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    @Volatile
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
        if (prefs.getBoolean(KEY_CACHED_IS_DO, !active) != active) {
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
        return runCatching { FreezeMode.valueOf(name ?: FreezeMode.HIDE.name) }
            .getOrDefault(FreezeMode.HIDE)
    }

    fun setFreezeMode(context: Context, mode: FreezeMode) {
        mainPrefs(context).edit().putString(KEY_MODE, mode.name).apply()
    }

    fun getAppModeOverride(context: Context, pkg: String): FreezeMode? {
        val name = modePrefs(context).getString(pkg, null) ?: return null
        return runCatching { FreezeMode.valueOf(name) }.getOrNull()
    }

    fun getEffectiveMode(context: Context, pkg: String): FreezeMode =
        getAppModeOverride(context, pkg) ?: getFreezeMode(context)

    fun setAppModeOverride(context: Context, pkg: String, mode: FreezeMode?): Boolean {
        val editor = modePrefs(context).edit()
        if (mode == null) editor.remove(pkg) else editor.putString(pkg, mode.name)
        editor.apply()

        val mgr = dpm(context)
        if (!mgr.isDeviceOwnerApp(context.packageName)) return true
        val comp = admin(context)
        val targetMode = mode ?: getFreezeMode(context)

        val hidden = runCatching { mgr.isApplicationHidden(comp, pkg) }.getOrDefault(false)
        val suspended = if (hidden) false else runCatching { mgr.isPackageSuspended(comp, pkg) }.getOrDefault(false)
        if (!hidden && !suspended) return true

        val alreadyMatches = (targetMode == FreezeMode.HIDE && hidden) ||
            (targetMode == FreezeMode.SUSPEND && suspended)
        if (alreadyMatches) return true

        unfreezeInternal(mgr, comp, pkg, hidden, suspended)
        return freezeWithMode(mgr, comp, pkg, targetMode)
    }

    // ---------------- 标签管理 ----------------

    fun getAllTags(context: Context): List<String> {
        val result = LinkedHashSet<String>()
        val saved = mainPrefs(context).getStringSet(KEY_CUSTOM_TAGS, null)
        if (saved == null) {
            result.addAll(DEFAULT_TAGS)
        } else {
            result.addAll(saved.filter { it.isNotBlank() })
        }
        val tPrefs = tagPrefs(context)
        for (pkg in getManagedPackages(context)) {
            val t = tPrefs.getString(pkg, null)?.trim().orEmpty()
            if (t.isNotEmpty()) result.add(t)
        }
        return result.toList().sorted()
    }

    fun addCustomTag(context: Context, rawTag: String): Boolean {
        val tag = rawTag.trim()
        if (tag.isEmpty()) return false
        val current = getAllTags(context).toMutableSet()
        current.add(tag)
        mainPrefs(context).edit().putStringSet(KEY_CUSTOM_TAGS, current).apply()
        return true
    }

    fun renameTag(context: Context, oldTag: String, rawNewTag: String): Boolean {
        val newTag = rawNewTag.trim()
        if (newTag.isEmpty() || newTag == oldTag) return false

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
        return true
    }

    fun deleteTag(context: Context, tag: String) {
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

    fun getAppTag(context: Context, pkg: String): String =
        tagPrefs(context).getString(pkg, null)?.trim().orEmpty()

    fun setAppTag(context: Context, pkg: String, rawTag: String) {
        val tag = rawTag.trim()
        if (tag.isEmpty()) {
            tagPrefs(context).edit().remove(pkg).apply()
        } else {
            addCustomTag(context, tag)
            tagPrefs(context).edit().putString(pkg, tag).apply()
        }
    }

    // ---------------- 受管列表管理 ----------------

    fun getManagedPackages(context: Context): Set<String> {
        managedCache?.let { return it }
        val loaded = mainPrefs(context).getStringSet(KEY_MANAGED, emptySet())?.toSet() ?: emptySet()
        managedCache = loaded
        return loaded
    }

    fun addManagedPackage(context: Context, pkg: String, defaultTag: String? = null) {
        if (isProtectedPackage(context, pkg)) return
        val next = getManagedPackages(context).toMutableSet()
        if (next.add(pkg)) {
            managedCache = next
            mainPrefs(context).edit().putStringSet(KEY_MANAGED, next).apply()
        }
        if (!defaultTag.isNullOrBlank() && getAppTag(context, pkg).isEmpty()) {
            setAppTag(context, pkg, defaultTag)
        }
    }

    fun removeManagedPackage(context: Context, pkg: String) {
        val mgr = dpm(context)
        if (mgr.isDeviceOwnerApp(context.packageName)) {
            val comp = admin(context)
            unfreezeInternal(mgr, comp, pkg, checkHidden = true, checkSuspended = true)
        }
        val next = getManagedPackages(context).toMutableSet()
        if (next.remove(pkg)) {
            managedCache = next
            mainPrefs(context).edit().putStringSet(KEY_MANAGED, next).apply()
        }
        modePrefs(context).edit().remove(pkg).apply()
        tagPrefs(context).edit().remove(pkg).apply()
    }

    // ---------------- 冻结 / 解冻核心（最小 IPC） ----------------

    private fun freezeWithMode(
        mgr: DevicePolicyManager,
        comp: ComponentName,
        pkg: String,
        mode: FreezeMode
    ): Boolean {
        return when (mode) {
            FreezeMode.HIDE -> runCatching {
                mgr.setApplicationHidden(comp, pkg, true)
            }.getOrDefault(false)
            FreezeMode.SUSPEND -> runCatching {
                mgr.setPackagesSuspended(comp, arrayOf(pkg), true).isEmpty()
            }.getOrDefault(false)
        }
    }

    private fun unfreezeInternal(
        mgr: DevicePolicyManager,
        comp: ComponentName,
        pkg: String,
        checkHidden: Boolean,
        checkSuspended: Boolean
    ): Boolean {
        var ok = true
        if (checkHidden && runCatching { mgr.isApplicationHidden(comp, pkg) }.getOrDefault(false)) {
            ok = runCatching { mgr.setApplicationHidden(comp, pkg, false) }.getOrDefault(false) && ok
        }
        if (checkSuspended && runCatching { mgr.isPackageSuspended(comp, pkg) }.getOrDefault(false)) {
            ok = runCatching {
                mgr.setPackagesSuspended(comp, arrayOf(pkg), false).isEmpty()
            }.getOrDefault(false) && ok
        }
        return ok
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

    /**
     * 批量冻结：一次性校验 DO 权限；对停用模式目标合并为单次数组 IPC，降低系统唤醒开销。
     */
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
            val hidden = runCatching { mgr.isApplicationHidden(comp, pkg) }.getOrDefault(false)
            if (hidden) continue
            val suspended = runCatching { mgr.isPackageSuspended(comp, pkg) }.getOrDefault(false)
            if (suspended) continue

            val mode = (overrides[pkg] as? String)
                ?.let { runCatching { FreezeMode.valueOf(it) }.getOrNull() }
                ?: globalMode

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
        // 全部冻结完后刷新精确剩余数（通常是 0）
        val remaining = countUnfrozenFast(context, managed)
        updateCachedUnfrozenCount(context, remaining)
        return count
    }

    private fun countUnfrozenFast(context: Context, managed: Set<String>): Int {
        val mgr = dpm(context)
        if (!mgr.isDeviceOwnerApp(context.packageName)) return 0
        val comp = admin(context)
        var unfrozen = 0
        for (pkg in managed) {
            val hidden = runCatching { mgr.isApplicationHidden(comp, pkg) }.getOrDefault(false)
            if (hidden) continue
            val suspended = runCatching { mgr.isPackageSuspended(comp, pkg) }.getOrDefault(false)
            if (!suspended) unfrozen++
        }
        return unfrozen
    }

    fun launchApp(context: Context, pkg: String): Boolean {
        val mgr = dpm(context)
        if (mgr.isDeviceOwnerApp(context.packageName)) {
            val comp = admin(context)
            val wasHidden = runCatching { mgr.isApplicationHidden(comp, pkg) }.getOrDefault(false)
            val wasSuspended = if (wasHidden) false else runCatching { mgr.isPackageSuspended(comp, pkg) }.getOrDefault(false)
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

    // ---------------- 应用扫描（单包增量 + 全量） ----------------

    @Suppress("DEPRECATION")
    fun loadSingleEntry(context: Context, pkg: String): AppEntry? {
        val pm = context.packageManager
        val info = runCatching {
            pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        }.getOrNull() ?: return null

        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        val comp = admin(context)
        val hidden = if (isDo) runCatching { mgr.isApplicationHidden(comp, pkg) }.getOrDefault(false) else false
        val suspended = if (isDo && !hidden) runCatching { mgr.isPackageSuspended(comp, pkg) }.getOrDefault(false) else false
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
        mainPrefs(context).edit().putBoolean(KEY_CACHED_IS_DO, isDo).apply()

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

            val hidden = if (isDo) runCatching { mgr.isApplicationHidden(comp, pkg) }.getOrDefault(false) else false
            // 已隐藏的应用无需再发第二次 Binder IPC 查询 suspended 状态
            val suspended = if (isDo && !hidden) {
                runCatching { mgr.isPackageSuspended(comp, pkg) }.getOrDefault(false)
            } else {
                false
            }
            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (!installed && !hidden) continue

            if (!hidden && !suspended) unfrozenCount++

            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            val tag = (allTags[pkg] as? String)?.trim().orEmpty()
            val modeOverride = (allModes[pkg] as? String)
                ?.let { runCatching { FreezeMode.valueOf(it) }.getOrNull() }

            result.add(AppEntry(pkg, label, isSystem, hidden, suspended, tag, modeOverride))
        }

        updateCachedUnfrozenCount(context, unfrozenCount)
        return result.sortedWith(compareBy<AppEntry> { it.isFrozen }.thenBy { it.label.lowercase() })
    }

    @Suppress("DEPRECATION")
    fun loadAllInstallableApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val all = pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        val comp = admin(context)

        val result = ArrayList<AppEntry>(all.size)
        for (info in all) {
            val pkg = info.packageName
            if (isProtectedPackage(context, pkg)) continue

            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            // 已安装的应用在选包列表中无需查询 DPM 状态，大幅提速并省电
            val hidden = if (!installed && isDo) {
                runCatching { mgr.isApplicationHidden(comp, pkg) }.getOrDefault(false)
            } else {
                false
            }
            if (!installed && !hidden) continue

            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            result.add(AppEntry(pkg, label, isSystem, hidden, false, "", null))
        }
        return result.sortedBy { it.label.lowercase() }
    }

    @Suppress("DEPRECATION")
    fun clearDeviceOwnerSafely(context: Context): Boolean {
        val mgr = dpm(context)
        if (!mgr.isDeviceOwnerApp(context.packageName)) return true
        val comp = admin(context)
        val pm = context.packageManager

        val allPkgs = mutableSetOf<String>()
        allPkgs.addAll(getManagedPackages(context))
        runCatching {
            pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
                .mapTo(allPkgs) { it.packageName }
        }
        for (pkg in allPkgs) {
            unfreezeInternal(mgr, comp, pkg, checkHidden = true, checkSuspended = true)
        }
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
