package com.github.litefreeze

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class FreezeMode(val title: String, val shortName: String) {
    HIDE("隐藏（彻底屏蔽后台与图标）", "隐藏"),
    SUSPEND("停用（保留灰显图标，禁止运行）", "停用")
}

data class IconBitmaps(val color: Bitmap, val gray: Bitmap) {
    val byteCount: Int get() = color.allocationByteCount + gray.allocationByteCount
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
) {
    val modeOverrideCount: Int get() = apps.count { it.mode != null }
}

data class BatchEditResult(
    val added: Int,
    val removed: Int,
    val frozen: Int
)

data class FreezeBatchResult(
    val newlyFrozenModes: Map<String, FreezeMode>,
    val prunedDead: Set<String>,
    val remainingUnfrozen: Int
) {
    val frozenCount: Int get() = newlyFrozenModes.size
}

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
    private const val KEY_TAG_ORDER = "tag_order_json"
    private const val KEY_GRID_VIEW = "use_grid_view"
    private const val KEY_CACHED_UNFROZEN = "cached_unfrozen_count"
    private const val KEY_CACHED_IS_DO = "cached_is_device_owner"

    private const val CONFIG_VERSION = 2
    private const val DEFAULT_ICON_PX = 112
    private const val ICON_EXT = ".webp"
    private val DEFAULT_TAGS = listOf("低频", "购物", "社交", "系统")

    private val GRAY_FILTER = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
    private val UNSAFE_FILENAME_REGEX = Regex("[^a-zA-Z0-9._-]")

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

    val ENTRY_COMPARATOR: Comparator<AppEntry> =
        compareBy<AppEntry> { it.isFrozen }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }

    // 共享单线程执行器：空闲 10 秒自动回收核心线程，确保后台零常驻线程
    val ioExecutor: ExecutorService = ThreadPoolExecutor(
        1, 1, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val stateLock = Any()
    private val externalChangeVersion = AtomicLong(0L)
    private val iconsPrunedThisProcess = AtomicBoolean(false)
    private var managedCache: Set<String>? = null

    fun getExternalChangeVersion(): Long = externalChangeVersion.get()

    fun notifyExternalStateChanged() {
        externalChangeVersion.incrementAndGet()
    }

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
        pkg.isBlank() || pkg == context.packageName || CORE_PROTECTED_PACKAGES.contains(pkg)

    fun isDeviceOwner(context: Context): Boolean {
        val active = dpm(context).isDeviceOwnerApp(context.packageName)
        updateCachedIsDo(context, active)
        return active
    }

    private fun updateCachedIsDo(context: Context, active: Boolean) {
        val prefs = mainPrefs(context)
        if (!prefs.contains(KEY_CACHED_IS_DO) || prefs.getBoolean(KEY_CACHED_IS_DO, !active) != active) {
            prefs.edit().putBoolean(KEY_CACHED_IS_DO, active).apply()
        }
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

    private fun invalidateCachedUnfrozenCount(context: Context) {
        val prefs = mainPrefs(context)
        if (prefs.getInt(KEY_CACHED_UNFROZEN, -1) != -1) {
            prefs.edit().putInt(KEY_CACHED_UNFROZEN, -1).apply()
        }
    }

    fun isGridView(context: Context): Boolean =
        mainPrefs(context).getBoolean(KEY_GRID_VIEW, true)

    fun setGridView(context: Context, grid: Boolean) {
        mainPrefs(context).edit().putBoolean(KEY_GRID_VIEW, grid).apply()
    }

    // ---------------- 图标双位图 + 仅受管 WebP 磁盘缓存 ----------------

    private fun iconCacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, "icons")

    private fun iconFileName(pkg: String): String =
        "${pkg.replace(UNSAFE_FILENAME_REGEX, "_")}$ICON_EXT"

    private fun iconCacheFile(context: Context, pkg: String): File =
        File(iconCacheDir(context), iconFileName(pkg))

    private fun deleteIconCacheFile(context: Context, pkg: String) {
        runCatching {
            val file = iconCacheFile(context, pkg)
            if (file.exists()) file.delete()
        }
    }

    private fun clearAllDiskIcons(context: Context) {
        runCatching {
            iconCacheDir(context).listFiles()?.forEach { it.delete() }
        }
    }

    private fun pruneOrphanDiskIconsOnce(context: Context, managed: Set<String>) {
        if (!iconsPrunedThisProcess.compareAndSet(false, true)) return
        runCatching {
            val dir = iconCacheDir(context)
            val files = dir.listFiles() ?: return
            val validNames = managed.mapTo(HashSet(managed.size)) { iconFileName(it) }
            for (f in files) {
                if (f.name !in validNames) {
                    f.delete()
                }
            }
        }
    }

    private fun decodeDiskBitmap(file: File): Bitmap? {
        if (!file.exists()) return null
        val bmp = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
        if (bmp == null) {
            runCatching { file.delete() }
        }
        return bmp
    }

    private fun saveIconToDisk(file: File, bmp: Bitmap) {
        runCatching {
            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            FileOutputStream(tmp).use { out ->
                bmp.compress(format, 85, out)
            }
            if (!tmp.renameTo(file)) {
                tmp.delete()
            }
        }
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val copy = drawable.constantState?.newDrawable()?.mutate() ?: drawable.mutate()
        val iw = copy.intrinsicWidth
        val ih = copy.intrinsicHeight
        if (iw > 0 && ih > 0 && iw != ih) {
            val scale = sizePx.toFloat() / maxOf(iw, ih)
            val w = (iw * scale).toInt().coerceAtLeast(1)
            val h = (ih * scale).toInt().coerceAtLeast(1)
            val left = (sizePx - w) / 2
            val top = (sizePx - h) / 2
            copy.setBounds(left, top, left + w, top + h)
        } else {
            copy.setBounds(0, 0, sizePx, sizePx)
        }
        copy.draw(canvas)
        return bmp
    }

    private fun toGrayscale(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = GRAY_FILTER
        }
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    /**
     * 加载不可变彩色 + 灰度双位图：
     * - persistToDisk=true 仅用于受管应用及隐藏前落盘，避免弹窗浏览污染存储空间
     * - 隐藏态优先命中本地 WebP 缓存，正常态随 APK 更新自动刷新
     */
    @Suppress("DEPRECATION")
    fun loadAppIconBitmaps(
        context: Context,
        pkg: String,
        sizePx: Int = DEFAULT_ICON_PX,
        persistToDisk: Boolean = true
    ): IconBitmaps? {
        val safeSize = sizePx.coerceIn(72, 144)
        val pm = context.applicationContext.packageManager
        val cacheFile = iconCacheFile(context, pkg)

        val info = runCatching {
            pm.getApplicationInfo(
                pkg,
                PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS
            )
        }.getOrNull()

        if (info == null) {
            val diskBmp = decodeDiskBitmap(cacheFile) ?: return null
            return IconBitmaps(diskBmp, toGrayscale(diskBmp))
        }

        val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
        if (!installed) {
            decodeDiskBitmap(cacheFile)?.let { return IconBitmaps(it, toGrayscale(it)) }
        } else if (cacheFile.exists()) {
            val apkModified = runCatching {
                info.sourceDir?.let { File(it).lastModified() } ?: 0L
            }.getOrDefault(0L)
            if (apkModified <= 0L || cacheFile.lastModified() >= apkModified) {
                decodeDiskBitmap(cacheFile)?.let { return IconBitmaps(it, toGrayscale(it)) }
            }
        }

        val loaded = runCatching { info.loadIcon(pm) }.getOrNull()
            ?: runCatching { pm.getApplicationIcon(info) }.getOrNull()
            ?: runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
            ?: runCatching {
                val intent = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(pkg)
                pm.queryIntentActivities(
                    intent,
                    PackageManager.MATCH_ALL or
                        PackageManager.MATCH_DISABLED_COMPONENTS or
                        PackageManager.MATCH_UNINSTALLED_PACKAGES
                ).firstOrNull()?.loadIcon(pm)
            }.getOrNull()

        if (loaded == null) {
            val diskBmp = decodeDiskBitmap(cacheFile) ?: return null
            return IconBitmaps(diskBmp, toGrayscale(diskBmp))
        }

        val defaultState = runCatching { pm.defaultActivityIcon.constantState }.getOrNull()
        val isFallbackRobot = defaultState != null &&
            loaded.constantState == defaultState &&
            info.icon != 0

        if (isFallbackRobot && cacheFile.exists()) {
            decodeDiskBitmap(cacheFile)?.let { return IconBitmaps(it, toGrayscale(it)) }
        }

        val colorBmp = runCatching { drawableToBitmap(loaded, safeSize) }.getOrNull() ?: return null
        if (persistToDisk && !isFallbackRobot) {
            saveIconToDisk(cacheFile, colorBmp)
        }
        return IconBitmaps(colorBmp, toGrayscale(colorBmp))
    }

    private fun ensureIconCachedBeforeHide(context: Context, pkg: String) {
        if (!iconCacheFile(context, pkg).exists()) {
            loadAppIconBitmaps(context, pkg, DEFAULT_ICON_PX, persistToDisk = true)
        }
    }

    // ---------------- 全局与单应用冻结模式 ----------------

    fun getFreezeMode(context: Context): FreezeMode =
        parseMode(mainPrefs(context).getString(KEY_MODE, FreezeMode.HIDE.name)) ?: FreezeMode.HIDE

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

        unfreezeKnown(mgr, comp, pkg, isHidden = hidden, isSuspended = suspended)
        if (targetMode == FreezeMode.HIDE) {
            ensureIconCachedBeforeHide(context, pkg)
        }
        return freezeWithMode(mgr, comp, pkg, targetMode)
    }

    private fun parseMode(name: String?): FreezeMode? {
        if (name.isNullOrBlank()) return null
        return FreezeMode.entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
    }

    // ---------------- 有序标签管理 ----------------

    private fun loadTagOrderLocked(context: Context): MutableList<String> {
        val prefs = mainPrefs(context)
        val raw = prefs.getString(KEY_TAG_ORDER, null)
        val list = ArrayList<String>()
        val seen = HashSet<String>()

        if (raw != null) {
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim()
                    if (t.isNotEmpty() && seen.add(t)) list.add(t)
                }
            }
        } else {
            val legacy = prefs.getStringSet(KEY_CUSTOM_TAGS, null)
            if (legacy != null) {
                legacy.map { it.trim() }.filter { it.isNotEmpty() }.sorted().forEach {
                    if (seen.add(it)) list.add(it)
                }
            } else {
                DEFAULT_TAGS.forEach { if (seen.add(it)) list.add(it) }
            }
        }
        return list
    }

    private fun saveTagOrderLocked(editor: SharedPreferences.Editor, tags: List<String>) {
        val dedup = LinkedHashSet<String>()
        for (t in tags) {
            val trimmed = t.trim()
            if (trimmed.isNotEmpty()) dedup.add(trimmed)
        }
        val arr = JSONArray()
        dedup.forEach { arr.put(it) }
        editor.putString(KEY_TAG_ORDER, arr.toString())
        editor.remove(KEY_CUSTOM_TAGS)
    }

    fun getAllTags(context: Context): List<String> = synchronized(stateLock) {
        getAllTagsLocked(context)
    }

    private fun getAllTagsLocked(context: Context): List<String> {
        val list = loadTagOrderLocked(context)
        val seen = list.toHashSet()
        val extras = ArrayList<String>()
        val tPrefs = tagPrefs(context)
        for (pkg in getManagedPackagesLocked(context)) {
            val t = tPrefs.getString(pkg, null)?.trim().orEmpty()
            if (t.isNotEmpty() && seen.add(t)) extras.add(t)
        }
        if (extras.isNotEmpty()) {
            extras.sort()
            list.addAll(extras)
        }
        return list
    }

    fun setTagOrder(context: Context, orderedTags: List<String>): List<String> = synchronized(stateLock) {
        val current = getAllTagsLocked(context)
        val currentSet = current.toHashSet()
        val next = LinkedHashSet<String>()
        for (t in orderedTags) {
            val trimmed = t.trim()
            if (trimmed.isNotEmpty() && trimmed in currentSet) next.add(trimmed)
        }
        current.forEach { next.add(it) }
        val finalOrder = next.toList()
        val editor = mainPrefs(context).edit()
        saveTagOrderLocked(editor, finalOrder)
        editor.apply()
        finalOrder
    }

    fun addCustomTag(context: Context, rawTag: String): Boolean {
        val tag = rawTag.trim()
        if (tag.isEmpty()) return false
        synchronized(stateLock) {
            val current = getAllTagsLocked(context).toMutableList()
            if (!current.contains(tag)) {
                current.add(tag)
                val editor = mainPrefs(context).edit()
                saveTagOrderLocked(editor, current)
                editor.apply()
            }
        }
        return true
    }

    fun renameTag(context: Context, oldTag: String, rawNewTag: String): Boolean {
        val newTag = rawNewTag.trim()
        if (newTag.isEmpty() || newTag == oldTag) return false
        synchronized(stateLock) {
            val tags = getAllTagsLocked(context).toMutableList()
            val oldIdx = tags.indexOf(oldTag)
            val existingNewIdx = tags.indexOf(newTag)
            if (existingNewIdx >= 0) {
                if (oldIdx >= 0) tags.removeAt(oldIdx)
            } else if (oldIdx >= 0) {
                tags[oldIdx] = newTag
            } else {
                tags.add(newTag)
            }
            val mainEditor = mainPrefs(context).edit()
            saveTagOrderLocked(mainEditor, tags)
            mainEditor.apply()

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
            val tags = getAllTagsLocked(context).filterNot { it == tag }
            val mainEditor = mainPrefs(context).edit()
            saveTagOrderLocked(mainEditor, tags)
            mainEditor.apply()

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
                val tags = getAllTagsLocked(context).toMutableList()
                if (!tags.contains(tag)) {
                    tags.add(tag)
                    val mainEditor = mainPrefs(context).edit()
                    saveTagOrderLocked(mainEditor, tags)
                    mainEditor.apply()
                }
                tagPrefs(context).edit().putString(pkg, tag).apply()
            }
        }
    }

    // ---------------- 受管列表管理 ----------------

    fun getManagedPackages(context: Context): Set<String> = synchronized(stateLock) {
        getManagedPackagesLocked(context)
    }

    private fun getManagedPackagesLocked(context: Context): Set<String> {
        managedCache?.let { return it }
        val loaded = mainPrefs(context).getStringSet(KEY_MANAGED, emptySet())?.toSet() ?: emptySet()
        managedCache = loaded
        return loaded
    }

    private fun saveManagedLocked(editor: SharedPreferences.Editor, next: Set<String>) {
        val immutable = next.toSet()
        managedCache = immutable
        editor.putStringSet(KEY_MANAGED, HashSet(immutable))
    }

    private fun pruneDeadPackages(context: Context, deadPkgs: Collection<String>) {
        if (deadPkgs.isEmpty()) return
        synchronized(stateLock) {
            val next = getManagedPackagesLocked(context).toMutableSet()
            val tagEditor = tagPrefs(context).edit()
            val modeEditor = modePrefs(context).edit()
            var changed = false
            for (pkg in deadPkgs) {
                if (next.remove(pkg)) changed = true
                tagEditor.remove(pkg)
                modeEditor.remove(pkg)
            }
            if (changed) {
                val mainEditor = mainPrefs(context).edit()
                saveManagedLocked(mainEditor, next)
                mainEditor.apply()
                tagEditor.apply()
                modeEditor.apply()
            }
        }
        deadPkgs.forEach { deleteIconCacheFile(context, it) }
    }

    fun removeManagedPackage(context: Context, pkg: String) {
        val mgr = dpm(context)
        if (mgr.isDeviceOwnerApp(context.packageName)) {
            unfreezeChecked(mgr, admin(context), pkg)
        }
        synchronized(stateLock) {
            val next = getManagedPackagesLocked(context).toMutableSet()
            if (next.remove(pkg)) {
                val mainEditor = mainPrefs(context).edit()
                saveManagedLocked(mainEditor, next)
                mainEditor.apply()
            }
            modePrefs(context).edit().remove(pkg).apply()
            tagPrefs(context).edit().remove(pkg).apply()
        }
        deleteIconCacheFile(context, pkg)
    }

    fun applyManagedEdits(
        context: Context,
        toAdd: Collection<PickerApp>,
        toRemove: Collection<String>,
        activeTagScope: String?,
        freezeAdded: Boolean
    ): BatchEditResult {
        val validAdd = toAdd.filter { !isProtectedPackage(context, it.packageName) }
        val removeList = toRemove.toList()

        if (removeList.isNotEmpty()) {
            val mgr = dpm(context)
            if (mgr.isDeviceOwnerApp(context.packageName)) {
                unfreezePackagesInternal(mgr, admin(context), removeList)
            }
            removeList.forEach { deleteIconCacheFile(context, it) }
        }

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
                        !activeTagScope.isNullOrBlank() -> activeTagScope.trim()
                        app.isSystem -> "系统"
                        else -> ""
                    }
                    if (autoTag.isNotEmpty()) {
                        tagEditor.putString(app.packageName, autoTag)
                        tagsToEnsure.add(autoTag)
                    }
                }
            }

            val mainEditor = mainPrefs(context).edit()
            saveManagedLocked(mainEditor, nextManaged)
            if (tagsToEnsure.isNotEmpty()) {
                val allTags = getAllTagsLocked(context).toMutableList()
                for (t in tagsToEnsure) {
                    if (!allTags.contains(t)) allTags.add(t)
                }
                saveTagOrderLocked(mainEditor, allTags)
            }
            mainEditor.apply()
            tagEditor.apply()
            modeEditor.apply()
        }

        val frozenCount = if (freezeAdded && addedPkgs.isNotEmpty()) {
            freezePackages(context, addedPkgs).frozenCount
        } else {
            0
        }
        if (addedPkgs.isNotEmpty() || removedCount > 0) {
            invalidateCachedUnfrozenCount(context)
        }
        return BatchEditResult(addedPkgs.size, removedCount, frozenCount)
    }

    // ---------------- JSON 配置导出 / 导入（纯 v2 分组格式，保留标签顺序） ----------------

    private data class ExportSnapshot(
        val globalMode: FreezeMode,
        val useGridView: Boolean,
        val tags: List<String>,
        val managed: List<String>,
        val appTags: Map<String, String>,
        val appModes: Map<String, FreezeMode>
    )

    fun exportConfigJson(context: Context): String {
        val snap = synchronized(stateLock) {
            val managed = getManagedPackagesLocked(context).sorted()
            val managedSet = managed.toHashSet()
            val tags = getAllTagsLocked(context)

            val cleanTags = HashMap<String, String>(managed.size)
            for ((pkg, value) in tagPrefs(context).all) {
                if (pkg in managedSet) {
                    val t = (value as? String)?.trim().orEmpty()
                    if (t.isNotEmpty()) cleanTags[pkg] = t
                }
            }

            val rawModes = modePrefs(context).all
            val cleanModes = LinkedHashMap<String, FreezeMode>()
            for (pkg in managed) {
                parseMode(rawModes[pkg] as? String)?.let { cleanModes[pkg] = it }
            }

            ExportSnapshot(
                globalMode = getFreezeMode(context),
                useGridView = isGridView(context),
                tags = tags,
                managed = managed,
                appTags = cleanTags,
                appModes = cleanModes
            )
        }

        val grouped = LinkedHashMap<String, MutableList<String>>()
        for (tag in snap.tags) {
            grouped[tag] = ArrayList()
        }
        val untagged = ArrayList<String>()
        for (pkg in snap.managed) {
            val tag = snap.appTags[pkg].orEmpty()
            if (tag.isEmpty()) {
                untagged.add(pkg)
            } else {
                grouped.getOrPut(tag) { ArrayList() }.add(pkg)
            }
        }

        val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val groupsObj = JSONObject()
        for ((tag, pkgs) in grouped) {
            groupsObj.put(tag, JSONArray().apply {
                pkgs.sorted().forEach { put(it) }
            })
        }

        val root = JSONObject().apply {
            put("version", CONFIG_VERSION)
            put("exportedAt", formatter.format(Date()))
            put("globalMode", snap.globalMode.name)
            put("useGridView", snap.useGridView)
            put("groups", groupsObj)
            if (untagged.isNotEmpty()) {
                put("untagged", JSONArray().apply { untagged.sorted().forEach { put(it) } })
            }
            if (snap.appModes.isNotEmpty()) {
                val modesObj = JSONObject()
                for (pkg in snap.appModes.keys.sorted()) {
                    modesObj.put(pkg, snap.appModes.getValue(pkg).name)
                }
                put("modeOverrides", modesObj)
            }
        }
        return root.toString(2)
    }

    fun parseConfigJson(rawJson: String): Result<ParsedConfig> = runCatching {
        val cleaned = rawJson.trimStart('\uFEFF').trim()
        if (cleaned.isEmpty()) throw IllegalArgumentException("配置内容为空")

        val root = JSONObject(cleaned)
        val version = root.optInt("version", -1)
        if (version != CONFIG_VERSION || !root.has("groups")) {
            throw IllegalArgumentException("不支持的配置格式（需 v$CONFIG_VERSION 分组配置）")
        }

        val globalMode = if (root.has("globalMode")) parseMode(root.optString("globalMode")) else null
        val useGridView = if (root.has("useGridView")) root.optBoolean("useGridView") else null

        val overrideMap = HashMap<String, FreezeMode>()
        root.optJSONObject("modeOverrides")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val pkg = keys.next().trim()
                val mode = parseMode(obj.optString(pkg))
                if (pkg.isNotEmpty() && mode != null) overrideMap[pkg] = mode
            }
        }

        val tags = LinkedHashSet<String>()
        val dedup = LinkedHashMap<String, ConfigAppItem>()

        val groupsObj = root.getJSONObject("groups")
        val groupKeys = groupsObj.keys()
        while (groupKeys.hasNext()) {
            val rawKey = groupKeys.next()
            val tag = rawKey.trim()
            if (tag.isEmpty()) continue
            tags.add(tag)

            val arr = groupsObj.optJSONArray(rawKey) ?: continue
            for (i in 0 until arr.length()) {
                val pkg = arr.optString(i).trim()
                if (pkg.isNotEmpty()) {
                    dedup[pkg] = ConfigAppItem(pkg, tag, overrideMap[pkg])
                }
            }
        }

        root.optJSONArray("untagged")?.let { arr ->
            for (i in 0 until arr.length()) {
                val pkg = arr.optString(i).trim()
                if (pkg.isNotEmpty() && !dedup.containsKey(pkg)) {
                    dedup[pkg] = ConfigAppItem(pkg, "", overrideMap[pkg])
                }
            }
        }

        ParsedConfig(
            globalMode = globalMode,
            useGridView = useGridView,
            tags = tags.toList(),
            apps = dedup.values.toList()
        )
    }

    @Suppress("DEPRECATION")
    fun importConfig(context: Context, config: ParsedConfig, replaceAll: Boolean): ImportResult {
        val pm = context.applicationContext.packageManager
        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        val comp = admin(context)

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

        if (isDo && toRemove.isNotEmpty()) {
            unfreezePackagesInternal(mgr, comp, toRemove)
            toRemove.forEach { deleteIconCacheFile(context, it) }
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
                tagEditor.clear()
                modeEditor.clear()
                config.globalMode?.let { mainEditor.putString(KEY_MODE, it.name) }
                config.useGridView?.let { mainEditor.putBoolean(KEY_GRID_VIEW, it) }
            }

            val nextTags = if (replaceAll) {
                LinkedHashSet(config.tags)
            } else {
                LinkedHashSet(getAllTagsLocked(context)).apply { addAll(config.tags) }
            }

            for (item in validItems) {
                if (item.packageName in currentManaged) updated++ else added++
                nextManaged.add(item.packageName)

                if (item.tag.isNotEmpty()) {
                    tagEditor.putString(item.packageName, item.tag)
                    nextTags.add(item.tag)
                }
                if (item.mode != null) {
                    modeEditor.putString(item.packageName, item.mode.name)
                }
            }

            saveManagedLocked(mainEditor, nextManaged)
            saveTagOrderLocked(mainEditor, nextTags.toList())
            mainEditor.apply()
            tagEditor.apply()
            modeEditor.apply()
        }

        iconsPrunedThisProcess.set(false)
        invalidateCachedUnfrozenCount(context)

        return ImportResult(
            added = added,
            updated = updated,
            removed = toRemove.size,
            skippedMissing = skippedMissing,
            skippedProtected = skippedProtected
        )
    }

    // ---------------- 单次探活 + 最小 IPC 冻结/解冻核心 ----------------

    private enum class LivePkgState { ABSENT, ACTIVE, HIDDEN, SUSPENDED }

    @Suppress("DEPRECATION")
    private fun inspectPackageState(
        pm: PackageManager,
        mgr: DevicePolicyManager,
        comp: ComponentName,
        pkg: String
    ): LivePkgState {
        val info = runCatching {
            pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        }.getOrNull() ?: return LivePkgState.ABSENT

        val hidden = isHiddenSafe(mgr, comp, pkg)
        if (hidden) return LivePkgState.HIDDEN

        val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
        if (!installed) return LivePkgState.ABSENT

        return if (isSuspendedSafe(mgr, comp, pkg)) LivePkgState.SUSPENDED else LivePkgState.ACTIVE
    }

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

    private fun unfreezeKnown(
        mgr: DevicePolicyManager,
        comp: ComponentName,
        pkg: String,
        isHidden: Boolean,
        isSuspended: Boolean
    ): Boolean {
        var ok = true
        if (isHidden) {
            ok = runCatching { mgr.setApplicationHidden(comp, pkg, false) }.getOrDefault(false) && ok
        }
        if (isSuspended) {
            ok = runCatching { mgr.setPackagesSuspended(comp, arrayOf(pkg), false).isEmpty() }.getOrDefault(false) && ok
        }
        return ok
    }

    private fun unfreezeChecked(mgr: DevicePolicyManager, comp: ComponentName, pkg: String): Boolean {
        val hidden = isHiddenSafe(mgr, comp, pkg)
        val suspended = if (hidden) false else isSuspendedSafe(mgr, comp, pkg)
        return unfreezeKnown(mgr, comp, pkg, hidden, suspended)
    }

    private fun unfreezePackagesInternal(
        mgr: DevicePolicyManager,
        comp: ComponentName,
        packages: Collection<String>
    ) {
        val suspendedBatch = ArrayList<String>()
        for (pkg in packages) {
            val hidden = isHiddenSafe(mgr, comp, pkg)
            if (hidden) {
                runCatching { mgr.setApplicationHidden(comp, pkg, false) }
            } else if (isSuspendedSafe(mgr, comp, pkg)) {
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
        val mode = getEffectiveMode(context, pkg)
        if (mode == FreezeMode.HIDE) {
            ensureIconCachedBeforeHide(context, pkg)
        }
        return freezeWithMode(mgr, admin(context), pkg, mode)
    }

    fun unfreeze(context: Context, pkg: String): Boolean {
        val mgr = dpm(context)
        if (!mgr.isDeviceOwnerApp(context.packageName)) return false
        return unfreezeChecked(mgr, admin(context), pkg)
    }

    fun freezePackages(context: Context, packages: Collection<String>): FreezeBatchResult {
        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        updateCachedIsDo(context, isDo)
        if (!isDo || packages.isEmpty()) {
            return FreezeBatchResult(emptyMap(), emptySet(), 0)
        }

        val pm = context.applicationContext.packageManager
        val comp = admin(context)
        val globalMode = getFreezeMode(context)
        val overrides = modePrefs(context).all

        val newlyFrozen = LinkedHashMap<String, FreezeMode>()
        val suspendBatch = ArrayList<String>()
        val deadPkgs = LinkedHashSet<String>()
        var remainingUnfrozen = 0

        for (pkg in packages) {
            if (isProtectedPackage(context, pkg)) continue
            when (inspectPackageState(pm, mgr, comp, pkg)) {
                LivePkgState.ABSENT -> deadPkgs.add(pkg)
                LivePkgState.HIDDEN, LivePkgState.SUSPENDED -> continue
                LivePkgState.ACTIVE -> {
                    val mode = parseMode(overrides[pkg] as? String) ?: globalMode
                    if (mode == FreezeMode.HIDE) {
                        ensureIconCachedBeforeHide(context, pkg)
                        if (runCatching { mgr.setApplicationHidden(comp, pkg, true) }.getOrDefault(false)) {
                            newlyFrozen[pkg] = FreezeMode.HIDE
                        } else {
                            remainingUnfrozen++
                        }
                    } else {
                        suspendBatch.add(pkg)
                    }
                }
            }
        }

        if (suspendBatch.isNotEmpty()) {
            val failed = runCatching {
                mgr.setPackagesSuspended(comp, suspendBatch.toTypedArray(), true).toSet()
            }.getOrElse { suspendBatch.toSet() }
            for (pkg in suspendBatch) {
                if (pkg in failed) {
                    remainingUnfrozen++
                } else {
                    newlyFrozen[pkg] = FreezeMode.SUSPEND
                }
            }
        }

        if (deadPkgs.isNotEmpty()) {
            pruneDeadPackages(context, deadPkgs)
        }
        return FreezeBatchResult(newlyFrozen, deadPkgs, remainingUnfrozen)
    }

    fun freezeAllManaged(context: Context): Int {
        val res = freezePackages(context, getManagedPackages(context))
        updateCachedUnfrozenCount(context, res.remainingUnfrozen)
        if (res.frozenCount > 0 || res.prunedDead.isNotEmpty()) {
            notifyExternalStateChanged()
        }
        return res.frozenCount
    }

    fun launchApp(context: Context, pkg: String): Boolean {
        val appCtx = context.applicationContext
        val mgr = dpm(appCtx)
        var wasHidden = false
        if (mgr.isDeviceOwnerApp(appCtx.packageName)) {
            val comp = admin(appCtx)
            wasHidden = isHiddenSafe(mgr, comp, pkg)
            val wasSuspended = if (wasHidden) false else isSuspendedSafe(mgr, comp, pkg)
            if (wasHidden || wasSuspended) {
                unfreezeKnown(mgr, comp, pkg, isHidden = wasHidden, isSuspended = wasSuspended)
                val cached = getCachedUnfrozenCount(appCtx)
                if (cached >= 0) updateCachedUnfrozenCount(appCtx, cached + 1)
            }
        }

        val pm = appCtx.packageManager
        var intent = pm.getLaunchIntentForPackage(pkg)
        if (intent == null && wasHidden) {
            repeat(3) {
                runCatching { Thread.sleep(100L) }
                intent = pm.getLaunchIntentForPackage(pkg)
                if (intent != null) return@repeat
            }
        }
        val launchIntent = intent ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            appCtx.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    // ---------------- 应用扫描 ----------------

    @Suppress("DEPRECATION")
    fun loadSingleEntry(context: Context, pkg: String): AppEntry? {
        val pm = context.applicationContext.packageManager
        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        val comp = admin(context)

        val info = runCatching {
            pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        }.getOrNull()
        if (info == null) {
            if (isDo) pruneDeadPackages(context, listOf(pkg))
            return null
        }

        val hidden = if (isDo) isHiddenSafe(mgr, comp, pkg) else false
        val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
        if (!installed && !hidden) {
            if (isDo) pruneDeadPackages(context, listOf(pkg))
            return null
        }
        val suspended = if (isDo && !hidden) isSuspendedSafe(mgr, comp, pkg) else false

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
        val pm = context.applicationContext.packageManager
        val mgr = dpm(context)
        val isDo = mgr.isDeviceOwnerApp(context.packageName)
        updateCachedIsDo(context, isDo)

        val comp = admin(context)
        val managed = getManagedPackages(context)
        val allModes = modePrefs(context).all
        val allTags = tagPrefs(context).all

        val result = ArrayList<AppEntry>(managed.size)
        val deadPkgs = ArrayList<String>()
        var unfrozenCount = 0

        for (pkg in managed) {
            val info = runCatching {
                pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }.getOrNull()
            if (info == null) {
                if (isDo) deadPkgs.add(pkg)
                continue
            }

            val hidden = if (isDo) isHiddenSafe(mgr, comp, pkg) else false
            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (!installed && !hidden) {
                if (isDo) deadPkgs.add(pkg)
                continue
            }
            val suspended = if (isDo && !hidden) isSuspendedSafe(mgr, comp, pkg) else false
            if (!hidden && !suspended) unfrozenCount++

            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            val tag = (allTags[pkg] as? String)?.trim().orEmpty()
            val modeOverride = parseMode(allModes[pkg] as? String)

            result.add(AppEntry(pkg, label, isSystem, hidden, suspended, tag, modeOverride))
        }

        if (deadPkgs.isNotEmpty()) {
            pruneDeadPackages(context, deadPkgs)
        }
        pruneOrphanDiskIconsOnce(context, getManagedPackages(context))
        updateCachedUnfrozenCount(context, unfrozenCount)
        return result.sortedWith(ENTRY_COMPARATOR)
    }

    @Suppress("DEPRECATION")
    fun loadPickerApps(context: Context): List<PickerApp> {
        val pm = context.applicationContext.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchablePkgs = runCatching {
            pm.queryIntentActivities(
                launcherIntent,
                PackageManager.MATCH_ALL or
                    PackageManager.MATCH_DISABLED_COMPONENTS or
                    PackageManager.MATCH_UNINSTALLED_PACKAGES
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
        val pm = context.applicationContext.packageManager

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
            clearAllDiskIcons(context)
            mainPrefs(context).edit()
                .putBoolean(KEY_CACHED_IS_DO, false)
                .putInt(KEY_CACHED_UNFROZEN, 0)
                .apply()
            notifyExternalStateChanged()
        }
        return cleared
    }
}
