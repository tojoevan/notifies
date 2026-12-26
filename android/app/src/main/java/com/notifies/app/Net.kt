package com.notifies.app

import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** 缓存域名→IP，默认直连缓存 IP 绕过本地 DNS；失败时试系统 DNS，仅成功才更新缓存。 */
object Net {
    private const val PREF = "notifies_net"
    private const val K_HOST = "host"
    private const val K_IP = "ip"
    private const val DEFAULT_HOST = "notifies.study3d.com"
    private const val DEFAULT_IP = "67.215.237.94"

    private val overrideIp = ThreadLocal<String>()
    @Volatile private var client: OkHttpClient? = null

    private fun prefs(ctx: android.content.Context) =
        ctx.applicationContext.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)

    fun cachedIp(ctx: android.content.Context, host: String): String? {
        val p = prefs(ctx)
        return if (p.getString(K_HOST, "") == host) p.getString(K_IP, "")?.takeIf { it.isNotBlank() } else null
    }

    private fun saveIp(ctx: android.content.Context, host: String, ip: String) {
        prefs(ctx).edit().putString(K_HOST, host).putString(K_IP, ip).apply()
    }

    private fun initialIp(ctx: android.content.Context, host: String): String {
        cachedIp(ctx, host)?.let { return it }
        if (host == DEFAULT_HOST) return DEFAULT_IP
        val ip = try { InetAddress.getAllByName(host).firstOrNull()?.hostAddress } catch (_: Exception) { null }
        return ip ?: throw IOException("DNS failed: $host")
    }

    fun client(ctx: android.content.Context): OkHttpClient = client ?: synchronized(this) {
        client ?: OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val ip = overrideIp.get() ?: initialIp(ctx, hostname)
                    return listOf(InetAddress.getByName(ip))
                }
            })
            .addInterceptor(object : Interceptor {
                override fun intercept(chain: Interceptor.Chain): Response {
                    val req = chain.request()
                    val host = req.url.host
                    try {
                        return chain.proceed(req)
                    } catch (e: IOException) {
                        val sysIp = try {
                            InetAddress.getAllByName(host).firstOrNull()?.hostAddress
                        } catch (_: Exception) { null }
                        if (sysIp == null || sysIp == cachedIp(ctx, host)) throw e
                        overrideIp.set(sysIp)
                        try {
                            val resp = chain.proceed(req)
                            saveIp(ctx, host, sysIp)
                            return resp
                        } catch (_: IOException) {
                            throw e
                        } finally {
                            overrideIp.remove()
                        }
                    }
                }
            })
            .build().also { client = it }
    }
}
