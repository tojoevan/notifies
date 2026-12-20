package com.notifies.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** GitHub Releases 版本检查：发现新版给出提示，跳浏览器下载安装（不静默安装）。 */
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

    /** 点按跳转浏览器：优先 APK 直链，否则 release 页。 */
    fun open(ctx: Context, r: Result) {
        val url = r.apkUrl ?: r.url
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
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
