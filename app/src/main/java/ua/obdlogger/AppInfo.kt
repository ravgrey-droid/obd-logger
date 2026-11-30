package ua.obdlogger

import android.content.Context

/** Версія і номер збірки (versionCode = номер збірки GitHub Actions). */
object AppInfo {
    fun version(ctx: Context): String = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val build = pi.longVersionCode
        "v" + (pi.versionName ?: "").substringBeforeLast('.') + " · збірка " + build
    } catch (_: Exception) { "" }

    /** Для шапок CSV: «Sandero Logbook v0.1 build 15». */
    fun header(ctx: Context): String = "Sandero Logbook " + version(ctx).replace(" · збірка ", " build ")
}
