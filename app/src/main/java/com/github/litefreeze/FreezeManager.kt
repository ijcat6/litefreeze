package com.github.litefreeze

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

enum class FreezeMode(val title: String) {
    HIDE("隐藏（彻底屏蔽后台与图标）"),
    SUSPEND("停用（保留灰显图标，禁止运行）")
}

data class AppEntry(
    val packageName: String,
    val label: String,
    val isHidden: Boolean,
    val isSuspended: Boolean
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
    private const val PREF_NAME = "lite_freeze_prefs"
    private const val KEY_MANAGED = "managed_packages"
    private const val KEY_MODE = "freeze_mode"

    fun admin(context: Context): ComponentName =
        ComponentName(context.applicationContext, AdminReceiver::class.java)

    fun activateCommand(context: Context): String =
        "adb shell dpm set-device-owner ${context.packageName}/${AdminReceiver::class.java.name}"

    private fun dpm(context: Context): DevicePolicyManager =
        context.applicationContext.getSystemService(DevicePolicyManager::class.java)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun isDeviceOwner(context: Context): Boolean =
        dpm(context).isDeviceOwnerApp(context.packageName)

    fun getFreezeMode(context: Context): FreezeMode {
        val name = prefs(context).getString(KEY_MODE, FreezeMode.HIDE.name)
        return runCatching { FreezeMode.valueOf(name ?: FreezeMode.HIDE.name) }
            .getOrDefault(FreezeMode.HIDE)
    }

    fun setFreezeMode(context: Context, mode: FreezeMode) {
        prefs(context).edit().putString(KEY_MODE, mode.name).apply()
    }

    fun getManagedPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_MANAGED, emptySet())?.toSet() ?: emptySet()

    fun addManagedPackage(context: Context, pkg: String) {
        if (pkg == context.packageName) return
        val next = getManagedPackages(context).toMutableSet()
        if (next.add(pkg)) {
            prefs(context).edit().putStringSet(KEY_MANAGED, next).apply()
        }
    }

    fun removeManagedPackage(context: Context, pkg: String) {
        // 移出前自动解冻，避免产生孤立隐藏应用
        if (isDeviceOwner(context)) {
            unfreeze(context, pkg)
        }
        val next = getManagedPackages(context).toMutableSet()
        if (next.remove(pkg)) {
            prefs(context).edit().putStringSet(KEY_MANAGED, next).apply()
        }
    }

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

    fun freeze(context: Context, pkg: String): Boolean {
        if (!isDeviceOwner(context) || pkg == context.packageName) return false
        val mgr = dpm(context)
        val comp = admin(context)
        return when (getFreezeMode(context)) {
            FreezeMode.HIDE -> runCatching { mgr.setApplicationHidden(comp, pkg, true) }.getOrDefault(false)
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
            ok = runCatching { mgr.setPackagesSuspended(comp, arrayOf(pkg), false).isEmpty() }.getOrDefault(false) && ok
        }
        return ok
    }

    fun freezeAllManaged(context: Context): Int {
        if (!isDeviceOwner(context)) return 0
        var count = 0
        for (pkg in getManagedPackages(context)) {
            if (!isFrozen(context, pkg) && freeze(context, pkg)) {
                count++
            }
        }
        return count
    }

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

            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            result.add(AppEntry(pkg, label, hidden, suspended))
        }
        // 未冻结的排在前面，方便一眼看到哪些用完还没冻
        return result.sortedWith(compareBy<AppEntry> { it.isFrozen }.thenBy { it.label.lowercase() })
    }

    @Suppress("DEPRECATION")
    fun loadUserApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val all = pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        val result = ArrayList<AppEntry>()
        for (info in all) {
            val pkg = info.packageName
            if (pkg == selfPkg) continue
            // 仅显示第三方用户应用，防止误冻结系统关键组件
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystem) continue

            val hidden = isHidden(context, pkg)
            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (!installed && !hidden) continue

            val suspended = isSuspended(context, pkg)
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            result.add(AppEntry(pkg, label, hidden, suspended))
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
