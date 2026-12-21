package com.notifies.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Study3D ID 登录：系统浏览器走 OIDC，深度链接回调后用一次性 code 换设备令牌。 */
object Auth {
    private const val TAG = "notifies"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    fun isLoggedIn(ctx: Context): Boolean = Store.token(ctx).isNotBlank()

    /** 用系统浏览器打开登录页，登录完成后由 notifies://auth/callback 回到 App。 */
    fun openLogin(ctx: Context) {
        val server = Store.server(ctx).trimEnd('/')
        if (server.isBlank()) return
        val i = Intent(Intent.ACTION_VIEW, Uri.parse("$server/auth/app-login"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }

    /** 深度链接回调的一次性 code → 设备令牌；回调切回主线程。 */
    fun exchangeCode(ctx: Context, code: String, cb: (Boolean, String) -> Unit) {
        val server = Store.server(ctx).trimEnd('/')
        val main = Handler(Looper.getMainLooper())
        if (server.isBlank()) { cb(false, "未配置服务器地址"); return }
        Thread {
            try {
                val body = JSONObject().put("code", code).toString().toRequestBody(JSON)
                val req = Request.Builder().url("$server/api/auth/device").post(body).build()
                OkHttpClient().newCall(req).execute().use { resp ->
                    val text = resp.body?.string() ?: ""
                    if (resp.isSuccessful) {
                        val j = JSONObject(text)
                        val token = j.optString("token")
                        val u = j.optJSONObject("user") ?: JSONObject()
                        val name = u.optString("name").ifBlank {
                            u.optString("username").ifBlank { u.optString("email") }
                        }
                        if (token.isNotBlank()) Store.setAuth(ctx, token, name)
                        main.post { cb(token.isNotBlank(), if (token.isNotBlank()) "成功" else "响应缺少令牌") }
                    } else {
                        main.post { cb(false, "HTTP ${resp.code}") }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "auth exchange failed: ${e.message}")
                main.post { cb(false, e.message ?: "网络错误") }
            }
        }.start()
    }

    /** 校验本地令牌是否仍有效（/api/me）；401 时清除令牌。回调切回主线程。 */
    fun checkMe(ctx: Context, cb: (Boolean, String) -> Unit) {
        val server = Store.server(ctx).trimEnd('/')
        val token = Store.token(ctx)
        val main = Handler(Looper.getMainLooper())
        if (server.isBlank() || token.isBlank()) { cb(false, ""); return }
        Thread {
            try {
                val req = Request.Builder().url("$server/api/me")
                    .header("Authorization", "Bearer $token").build()
                OkHttpClient().newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val j = JSONObject(resp.body?.string() ?: "{}")
                        val name = j.optString("name").ifBlank {
                            j.optString("username").ifBlank { j.optString("email") }
                        }
                        if (name.isNotBlank()) Store.setUserName(ctx, name)
                        main.post { cb(true, name) }
                    } else if (resp.code == 401) {
                        Store.clearAuth(ctx)
                        main.post { cb(false, "") }
                    } else {
                        main.post { cb(true, Store.userName(ctx)) }
                    }
                }
            } catch (e: Exception) {
                // 网络错误不清除登录态，避免离线时被登出
                main.post { cb(true, Store.userName(ctx)) }
            }
        }.start()
    }
}
