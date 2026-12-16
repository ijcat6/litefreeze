package com.github.litefreeze

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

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

    fun effectiveMode(globalMode: FreezeMode): FreezeMode = modeOverride ?: globalMode
}

object FreezeManager {
    private const val PREF_MAIN = "lite_freeze_prefs"
    private const val PREF_MODES = "lite_freeze_app_modes"
    private const val PREF_TAGS = "lite_freeze_app_tags"

    private const val KEY_MANAGED = "managed_packages"
    private const val KEY_MODE = "freeze_mode"
    private const val KEY_CUSTOM_TAGS = "custom_tags"

    private val DEFAULT_TAGS = listOf("低频", "购物", "社交", "系统")

    // 硬保护列表：禁止冻结极易导致非 Root 设备失控或无法救机的核心系统组件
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

    fun isDeviceOwner(context: Context): Boolean =
        dpm(context).isDeviceOwnerApp(context.packageName)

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

    /**
     * 设置单个应用的独立冻结模式（null 表示跟随全局默认）。
     * 若该应用当前已处于冻结状态且生效模式发生变化，自动无缝切换冻结状态。
     */
    fun setAppModeOverride(context: Context, pkg: String, mode: FreezeMode?): Boolean {
        val editor = modePrefs(context).edit()
        if (mode == null) {
            editor.remove(pkg)
        } else {
            editor.putString(pkg, mode.name)
        }
        editor.apply()

        if (!isDeviceOwner(context)) return true
        val targetMode = mode ?: getFreezeMode(context)
        val hidden = isHidden(context, pkg)
        val suspended = isSuspended(context, pkg)
        if (!hidden && !suspended) return true

        val alreadyMatches = (targetMode == FreezeMode.HIDE && hidden && !suspended) ||
            (targetMode == FreezeMode.SUSPEND && suspended && !hidden)
        if (alreadyMatches) return true

        unfreeze(context, pkg)
        return freezeWithMode(context, pkg, targetMode)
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
        val managed = getManagedPackages(context)
        val tPrefs = tagPrefs(context)
        for (pkg in managed) {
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
            if (value == oldTag) {
                editor.putString(pkg, newTag)
            }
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
            if (value == tag) {
                editor.remove(pkg)
            }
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

    fun getManagedPackages(context: Context): Set<String> =
        mainPrefs(context).getStringSet(KEY_MANAGED, emptySet())?.toSet() ?: emptySet()

    fun addManagedPackage(context: Context, pkg: String, defaultTag: String? = null) {
        if (isProtectedPackage(context, pkg)) return
        val next = getManagedPackages(context).toMutableSet()
        if (next.add(pkg)) {
            mainPrefs(context).edit().putStringSet(KEY_MANAGED, next).apply()
        }
        if (!defaultTag.isNullOrBlank() && getAppTag(context, pkg).isEmpty()) {
            setAppTag(context, pkg, defaultTag)
        }
    }

    fun removeManagedPackage(context: Context, pkg: String) {
        if (isDeviceOwner(context)) {
            unfreeze(context, pkg)
        }
        val next = getManagedPackages(context).toMutableSet()
        if (next.remove(pkg)) {
            mainPrefs(context).edit().putStringSet(KEY_MANAGED, next).apply()
        }
        modePrefs(context).edit().remove(pkg).apply()
        tagPrefs(context).edit().remove(pkg).apply()
    }

    // ---------------- 冻结 / 解冻执行 ----------------

    fun isHidden(context: Context, pkg: String): Boolean {
        if (!isDeviceOwner(context)) return false
        return runCatching { dpm(context).isApplicationHidden(admin(context), pkg) }.getOrDefault(false)
    }

    fun isSuspended(context: Context, pkg: String): Boolean {
        if (!isDeviceOwner(context)) return false
        return runCatching { dpm(context).isPackageSuspended(admin(context), pkg) }.getOrDefault(false)
    }

    fun isFrozen(context: Context, pkg: String): Boolean =
        isHidden(context, pkg) || isSuspended(context, pkg)

    fun freeze(context: Context, pkg: String): Boolean =
        freezeWithMode(context, pkg, getEffectiveMode(context, pkg))

    private fun freezeWithMode(context: Context, pkg: String, mode: FreezeMode): Boolean {
        if (!isDeviceOwner(context) || isProtectedPackage(context, pkg)) return false
        val mgr = dpm(context)
        val comp = admin(context)
        return when (mode) {
            FreezeMode.HIDE -> runCatching {
                mgr.setApplicationHidden(comp, pkg, true)
            }.getOrDefault(false)
            FreezeMode.SUSPEND -> runCatching {
                mgr.setPackagesSuspended(comp, arrayOf(pkg), true).isEmpty()
            }.getOrDefault(false)
        }
    }

    fun unfreeze(context: Context, pkg: String): Boolean {
        if (!isDeviceOwner(context)) return false
        val mgr = dpm(context)
        val comp = admin(context)
        var ok = true
        if (isHidden(context, pkg)) {
            ok = runCatching { mgr.setApplicationHidden(comp, pkg, false) }.getOrDefault(false) && ok
        }
        if (isSuspended(context, pkg)) {
            ok = runCatching {
                mgr.setPackagesSuspended(comp, arrayOf(pkg), false).isEmpty()
            }.getOrDefault(false) && ok
        }
        return ok
    }

    fun freezePackages(context: Context, packages: Collection<String>): Int {
        if (!isDeviceOwner(context)) return 0
        var count = 0
        for (pkg in packages) {
            if (!isProtectedPackage(context, pkg) && !isFrozen(context, pkg) && freeze(context, pkg)) {
                count++
            }
        }
        return count
    }

    fun freezeAllManaged(context: Context): Int =
        freezePackages(context, getManagedPackages(context))

    fun countUnfrozenManaged(context: Context): Int {
        if (!isDeviceOwner(context)) return 0
        return getManagedPackages(context).count { !isFrozen(context, it) }
    }

    fun launchApp(context: Context, pkg: String): Boolean {
        if (isFrozen(context, pkg)) {
            unfreeze(context, pkg)
        }
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    // ---------------- 应用扫描 ----------------

    @Suppress("DEPRECATION")
    fun loadManagedEntries(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val managed = getManagedPackages(context)
        val result = ArrayList<AppEntry>(managed.size)
        for (pkg in managed) {
            val info = runCatching {
                pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }.getOrNull() ?: continue

            val hidden = isHidden(context, pkg)
            val suspended = isSuspended(context, pkg)
            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (!installed && !hidden) continue

            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            result.add(
                AppEntry(
                    packageName = pkg,
                    label = label,
                    isSystem = isSystem,
                    isHidden = hidden,
                    isSuspended = suspended,
                    tag = getAppTag(context, pkg),
                    modeOverride = getAppModeOverride(context, pkg)
                )
            )
        }
        return result.sortedWith(compareBy<AppEntry> { it.isFrozen }.thenBy { it.label.lowercase() })
    }

    @Suppress("DEPRECATION")
    fun loadAllInstallableApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val all = pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        val result = ArrayList<AppEntry>(all.size)
        for (info in all) {
            val pkg = info.packageName
            if (isProtectedPackage(context, pkg)) continue

            val hidden = isHidden(context, pkg)
            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (!installed && !hidden) continue

            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val suspended = isSuspended(context, pkg)
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            result.add(
                AppEntry(
                    packageName = pkg,
                    label = label,
                    isSystem = isSystem,
                    isHidden = hidden,
                    isSuspended = suspended,
                    tag = getAppTag(context, pkg),
                    modeOverride = getAppModeOverride(context, pkg)
                )
            )
        }
        return result.sortedBy { it.label.lowercase() }
    }

    @Suppress("DEPRECATION")
    fun clearDeviceOwnerSafely(context: Context): Boolean {
        if (!isDeviceOwner(context)) return true
        val pm = context.packageManager
        val allPkgs = mutableSetOf<String>()
        allPkgs.addAll(getManagedPackages(context))
        runCatching {
            pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
                .mapTo(allPkgs) { it.packageName }
        }
        for (pkg in allPkgs) {
            if (isFrozen(context, pkg)) {
                unfreeze(context, pkg)
            }
        }
        return runCatching {
            dpm(context).clearDeviceOwnerApp(context.packageName)
            !isDeviceOwner(context)
        }.getOrDefault(false)
    }
}
