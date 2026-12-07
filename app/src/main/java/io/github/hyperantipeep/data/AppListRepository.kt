package io.github.hyperantipeep.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    val isSystemApp: Boolean,
    val hasLauncherEntry: Boolean,
)

/**
 * Loads installed applications and lazily caches scaled launcher icons off the main thread
 * so the per-app filter picker remains responsive at 120Hz.
 */
object AppListRepository {
    private const val ICON_SIZE_PX = 96
    private const val ICON_CACHE_MAX_ENTRIES = 160

    private val iconCache = LruCache<String, ImageBitmap>(ICON_CACHE_MAX_ENTRIES)

    suspend fun loadInstalledApps(context: Context): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val selfPkg = context.packageName

        val launcherPackages = runCatching {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    launcherIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            }
            resolved.mapNotNull { it.activityInfo?.packageName }.toSet()
        }.getOrDefault(emptySet())

        // Avoid PackageManager.GET_META_DATA: serializing meta-data Bundles across 300+ apps
        // can trigger TransactionTooLargeException and silently produce an empty app list.
        val rawApps = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrDefault(emptyList())

        val collator = Collator.getInstance(Locale.CHINA)
        rawApps
            .asSequence()
            .filter { it.packageName != selfPkg }
            .map { info ->
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                val label = runCatching { pm.getApplicationLabel(info)?.toString() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: info.packageName
                InstalledAppInfo(
                    packageName = info.packageName,
                    label = label,
                    isSystemApp = isSystem,
                    hasLauncherEntry = info.packageName in launcherPackages,
                )
            }
            .sortedWith { a, b ->
                val launcherOrder = b.hasLauncherEntry.compareTo(a.hasLauncherEntry)
                if (launcherOrder != 0) launcherOrder else collator.compare(a.label, b.label)
            }
            .toList()
    }

    suspend fun loadIconBitmap(context: Context, packageName: String): ImageBitmap? {
        iconCache.get(packageName)?.let { return it }
        return withContext(Dispatchers.IO) {
            iconCache.get(packageName)?.let { return@withContext it }
            val drawable = runCatching {
                context.packageManager.getApplicationIcon(packageName)
            }.getOrNull() ?: return@withContext null
            val imageBitmap = drawableToImageBitmap(drawable, ICON_SIZE_PX)
            iconCache.put(packageName, imageBitmap)
            imageBitmap
        }
    }

    private fun drawableToImageBitmap(drawable: Drawable, sizePx: Int): ImageBitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            val src = drawable.bitmap
            val scaled = if (src.width > sizePx || src.height > sizePx) {
                Bitmap.createScaledBitmap(src, sizePx, sizePx, true)
            } else {
                src
            }
            return scaled.asImageBitmap()
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap.asImageBitmap()
    }
}
