package com.notifies.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** GitHub Releases 版本检查 + App 内后台下载 APK 并调起安装（不跳浏览器）。 */
object Updater {
    private const val TAG = "notifies"
    private const val API = "https://api.github.com/repos/tojoevan/notifies/releases/latest"
    private const val FALLBACK_URL = "https://github.com/tojoevan/notifies/releases"

    data class Result(
        val current: String,
        val latest: String?,
        val hasUpdate: Boolean,
        val url: String,
        val apkUrl: String?
    )

    /** 后台线程拉取，回调切回主线程。无论成功失败都回调。 */
    fun check(ctx: Context, cb: (Result) -> Unit) {
        val current = currentVersion(ctx)
        val main = Handler(Looper.getMainLooper())
        Thread {
            var result = Result(current, null, false, FALLBACK_URL, null)
            try {
                val req = Request.Builder().url(API)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "notifies-android").build()
                OkHttpClient().newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val j = JSONObject(resp.body?.string() ?: "{}")
                        val latest = j.optString("tag_name").removePrefix("v")
                        val url = j.optString("html_url").ifBlank { FALLBACK_URL }
                        var apk: String? = null
                        val assets = j.optJSONArray("assets")
                        if (assets != null) for (i in 0 until assets.length()) {
                            val a = assets.getJSONObject(i)
                            if (a.optString("name").endsWith(".apk")) {
                                apk = a.optString("browser_download_url")
                                break
                            }
                        }
                        val hasUpdate = latest.isNotBlank() && newer(latest, current)
                        result = Result(current, latest.ifBlank { null }, hasUpdate, url, apk)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "update check failed: ${e.message}")
            }
            main.post { cb(result) }
        }.start()
    }

    fun currentVersion(ctx: Context): String =
        try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
        } catch (_: Exception) { "0" }

    /** 后台下载 APK 到缓存目录，完成后用 FileProvider 拉起系统安装器。 */
    fun downloadAndInstall(ctx: Context, url: String, onStatus: (String) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
            main.post {
                onStatus("请先允许「安装未知应用」后重试")
                try {
                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {}
            }
            return
        }
        main.post { onStatus("正在后台下载更新…") }
        Thread {
            try {
                val dest = File(ctx.cacheDir, "notifies-update.apk")
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                val token = Store.token(ctx)
                if (token.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                conn.inputStream.use { inp -> dest.outputStream().use { out -> inp.copyTo(out) } }
                conn.disconnect()
                main.post {
                    onStatus("下载完成，正在调起安装…")
                    try {
                        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", dest)
                        val i = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        ctx.startActivity(i)
                    } catch (e: Exception) {
                        onStatus("调起安装失败：${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "download failed: ${e.message}")
                main.post { onStatus("下载失败：${e.message}") }
            }
        }.start()
    }

    /** 语义化版本比较：a 比 b 新返回 true。非数字段回退字符串不等判断。 */
    private fun newer(a: String, b: String): Boolean {
        val pa = a.split(".").mapNotNull { it.substringBefore('-').substringBefore('+').toIntOrNull() }
        val pb = b.split(".").mapNotNull { it.substringBefore('-').substringBefore('+').toIntOrNull() }
        if (pa.isEmpty() || pb.isEmpty()) return a != b
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
