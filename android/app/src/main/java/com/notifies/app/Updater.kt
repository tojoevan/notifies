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

/** 自有服务器版本检查 + App 内后台下载 APK 并调起安装（不跳浏览器）。 */
object Updater {
    private const val TAG = "notifies"
    private const val FALLBACK_URL = "https://github.com/tojoevan/notifies/releases"
    // 复用连接并放宽超时：移动/Wi-Fi 跨境链路偶发抖动时，避免默认 10s 读超时误报检查失败
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .build()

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
        Store.setUpdateDiag(ctx, "checking ${Store.diagTime()}")
        Thread {
            var result = Result(current, null, false, FALLBACK_URL, null)
            // 以自有服务器托管的最新 APK 为准
            val server = Store.server(ctx).trimEnd('/')
            val token = Store.token(ctx)
            if (server.isNotBlank() && token.isNotBlank()) {
                try {
                    val sreq = Request.Builder().url("$server/api/apk")
                        .header("Authorization", "Bearer $token")
                        .header("Accept", "application/json").build()
                    http.newCall(sreq).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val j = JSONObject(resp.body?.string() ?: "{}")
                            val latest = j.optString("version").removePrefix("v")
                            if (latest.isNotBlank()) {
                                result = Result(current, latest, newer(latest, current), "$server/download", "$server/download")
                                Store.setUpdateDiag(ctx, "ok ${Store.diagTime()} latest=$latest hasUpdate=${result.hasUpdate}")
                                main.post { cb(result) }
                                return@Thread
                            }
                            Store.setUpdateDiag(ctx, "fail ${Store.diagTime()} empty_version")
                        } else {
                            Store.setUpdateDiag(ctx, "fail ${Store.diagTime()} HTTP ${resp.code}")
                        }
                    }
                } catch (e: Exception) {
                    Store.setUpdateDiag(ctx, "fail ${Store.diagTime()} ${e.javaClass.simpleName}:${e.message}")
                    Log.w(TAG, "server update check failed: ${e.message}")
                }
            } else {
                Store.setUpdateDiag(ctx, "skip ${Store.diagTime()} no_server_or_token")
            }
            // GitHub Release 已停更且版本更旧，不再作为回退源，避免误报「已是最新」
            main.post { cb(result) }
        }.start()
    }

    fun currentVersion(ctx: Context): String =
        try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
        } catch (_: Exception) { "0" }

    /** 诊断：用系统 DNS 解析当前服务器域名（与 OkHttp 同源），便于对比 Wi-Fi / 移动数据解析差异。 */
    fun serverDns(ctx: Context): String {
        val host = try { java.net.URI(Store.server(ctx)).host } catch (_: Exception) { "" }
        if (host.isBlank()) return "no_server"
        return try {
            java.net.InetAddress.getAllByName(host).joinToString(",") { it.hostAddress ?: "?" }
        } catch (e: Exception) { "fail:${e.javaClass.simpleName}" }
    }

    /** 当前已安装 APK 的体积，供关于页版本号后展示。 */
    fun currentApkSize(ctx: Context): String =
        try {
            val bytes = java.io.File(ctx.packageManager.getApplicationInfo(ctx.packageName, 0).sourceDir).length()
            if (bytes < 1024 * 1024) "${maxOf(1, bytes / 1024)} KB"
            else String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576f)
        } catch (_: Exception) { "" }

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
                val token = Store.token(ctx)
                val host = URL(url).host ?: ""
                val needsAuth = host.endsWith("study3d.com")
                if (needsAuth && token.isBlank()) {
                    main.post { onStatus("请先在「服务」页使用 Study3D ID 登录后再更新") }
                    return@Thread
                }
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                if (needsAuth) conn.setRequestProperty("Authorization", "Bearer $token")
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                val code = conn.responseCode
                if (code != 200) {
                    val err = try { conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "" } catch (_: Exception) { "" }
                    conn.disconnect()
                    val msg = when (code) {
                        401, 403 -> "下载失败：需要登录（请先在「服务」页使用 Study3D ID 登录，再重试更新）"
                        404 -> "下载失败：服务器上没有可用安装包"
                        else -> "下载失败：HTTP $code"
                    }
                    Log.w(TAG, "download http $code: ${err.take(200)}")
                    main.post { onStatus(msg) }
                    return@Thread
                }
                dest.delete()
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

    /**
     * 版本比较：a 比 b 新返回 true。
     * 先比主版本号数字段，再比预发布后缀：正式版 > beta；同为 beta 比末尾时间戳（越大越新）。
     */
    private fun newer(a: String, b: String): Boolean {
        val pa = parseNums(a); val pb = parseNums(b)
        if (pa.isEmpty() || pb.isEmpty()) return a != b
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }; val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        val sa = suffix(a); val sb = suffix(b)
        if (sa == sb) return false
        if (sb.isEmpty()) return false      // b 是正式版，同主版本下不存在更新的预发布
        if (sa.isEmpty()) return true       // a 是正式版，比预发布新
        val ta = stamp(sa); val tb = stamp(sb)
        if (ta != null && tb != null) return ta > tb
        return sa > sb
    }

    private fun parseNums(v: String): List<Int> =
        v.substringBefore('-').substringBefore('+').split(".").mapNotNull { it.toIntOrNull() }

    private fun suffix(v: String): String {
        val i = v.indexOf('-')
        return if (i < 0) "" else v.substring(i + 1).substringBefore('+')
    }

    /** 取预发布后缀里最长的纯数字段作为构建时间戳（如 beta-202612220000 → 202612220000）。 */
    private fun stamp(s: String): Long? =
        s.split('-', '.', '_').filter { it.isNotEmpty() && it.all { c -> c.isDigit() } }
            .maxByOrNull { it.length }?.toLongOrNull()
}
