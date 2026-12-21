package com.notifies.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var loginStatus: TextView
    private lateinit var updateView: TextView
    private lateinit var pendingBox: LinearLayout
    private lateinit var pagePending: LinearLayout
    private lateinit var pageService: LinearLayout
    private lateinit var pageAbout: LinearLayout
    private lateinit var pageViews: List<View>
    private lateinit var tabUis: List<TabUi>
    private var updateResult: Updater.Result? = null
    private var pendingFocusKey: String? = null
    private var pendingFocusHandled = false

    private val cTitle = 0xFF1A1D24.toInt()
    private val cMuted = 0xFF6B7280.toInt()
    private val cMutedTab = 0xFF9CA3AF.toInt()
    private val cAccent = 0xFF2F6BFF.toInt()
    private val cDanger = 0xFFE5484D.toInt()

    private class TabUi(
        val root: LinearLayout,
        val icon: ImageView,
        val label: TextView,
        val badge: TextView
    )

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingFocusKey = intent.getStringExtra("focus_key")

        val pad = 40
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(0, 0, 0, 0)
            setOnApplyWindowInsetsListener { v, insets ->
                v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                insets
            }
        }
        val title = TextView(this).apply {
            text = "notifies"
            textSize = 26f
            setTextColor(cTitle)
            setPadding(pad, pad, pad, 0)
            paint.isFakeBoldText = true
        }
        val sub = TextView(this).apply {
            text = "自托管告警通知 · Beta"
            textSize = 13f
            setTextColor(cMuted)
            setPadding(pad, 2, pad, 12)
        }

        // ---------- 页1：待确认消息 ----------
        pagePending = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pendingBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pagePending.addView(pendingBox)

        // ---------- 页2：服务 ----------
        pageService = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        input = EditText(this).apply {
            hint = "服务器地址，如 https://notifies.study3d.com"
            setText(Store.server(this@MainActivity))
            isSingleLine = true
        }
        val save = Button(this).apply { text = "保存并启动服务" }
        val stop = Button(this).apply { text = "停止服务" }
        loginStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(cTitle)
            setPadding(0, dp(12), 0, 0)
        }
        val loginBtn = Button(this).apply { text = "使用 Study3D ID 登录" }
        status = TextView(this).apply {
            textSize = 12f
            setTextColor(cMuted)
            setPadding(0, 24, 0, 0)
        }
        val copyDebug = Button(this).apply { text = "复制诊断信息" }
        pageService.addView(loginStatus)
        pageService.addView(loginBtn)
        pageService.addView(input)
        pageService.addView(save)
        pageService.addView(stop)
        pageService.addView(status)
        pageService.addView(copyDebug)

        // ---------- 页3：关于 / 更新 ----------
        pageAbout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        updateView = TextView(this).apply {
            text = "版本：${Updater.currentVersion(this@MainActivity)} · 检查更新中…"
            textSize = 13f
            setTextColor(cMuted)
            setPadding(0, 24, 0, 0)
        }
        val refresh = Button(this).apply { text = "检查更新" }
        val download = Button(this).apply { text = "后台下载并安装最新版" }
        val hint = TextView(this).apply {
            text = "提示：首次使用请允许通知权限，并在系统设置中允许自启动与后台运行，避免收不到推送。\n" +
                   "小部件可拖拽调整宽高，最多显示 3 条待确认标题。\n" +
                   "桌面长按 → 小部件 → notifies 可添加小部件。"
            textSize = 12f
            setTextColor(cMuted)
            setPadding(0, 28, 0, 0)
        }
        pageAbout.addView(updateView)
        pageAbout.addView(refresh)
        pageAbout.addView(download)
        pageAbout.addView(hint)

        fun scrollOf(v: View): ScrollView = ScrollView(this).apply { addView(v) }
        pageViews = listOf(scrollOf(pagePending), scrollOf(pageService), scrollOf(pageAbout))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF7F8FA.toInt())
            setPadding(pad, 0, pad, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        pageViews.forEach { content.addView(it) }

        // ---------- 底部标签栏：图标 + 文字 + 未读徽标 ----------
        val divider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(0xFFE5E7EB.toInt())
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFFFFFFFF.toInt())
        }
        val tabDefs = listOf(
            Pair("消息", R.drawable.ic_tab_msg),
            Pair("服务", R.drawable.ic_tab_service),
            Pair("关于", R.drawable.ic_tab_about)
        )
        tabUis = tabDefs.mapIndexed { i, (labelText, iconRes) ->
            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
            }
            val badge = TextView(this).apply {
                textSize = 9f
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundResource(R.drawable.badge_dot)
                gravity = Gravity.CENTER
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.END or Gravity.TOP)
            }
            val iconWrap = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(24)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                addView(icon); addView(badge)
            }
            val label = TextView(this).apply {
                text = labelText
                textSize = 11f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(0, dp(2), 0, 0)
            }
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(iconWrap); addView(label)
                setOnClickListener { switchTab(i) }
            }
            bar.addView(tab)
            TabUi(tab, icon, label, badge)
        }
        root.addView(title); root.addView(sub); root.addView(content)
        root.addView(divider); root.addView(bar)
        setContentView(root)

        // ---------- 事件 ----------
        save.setOnClickListener {
            if (!saveServerInput()) return@setOnClickListener
            requestNotificationPermission()
            if (!Auth.isLoggedIn(this)) {
                Toast.makeText(this, "请先使用 Study3D ID 登录", Toast.LENGTH_SHORT).show()
                Auth.openLogin(this)
                return@setOnClickListener
            }
            NotifyService.start(this)
            Toast.makeText(this, "服务已启动", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
        loginBtn.setOnClickListener {
            if (!saveServerInput()) return@setOnClickListener
            requestNotificationPermission()
            Auth.openLogin(this)
        }
        stop.setOnClickListener {
            stopService(Intent(this, NotifyService::class.java))
            Toast.makeText(this, "服务已停止", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
        copyDebug.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("notifies-debug", debugText()))
            Toast.makeText(this, "已复制诊断信息", Toast.LENGTH_SHORT).show()
        }
        refresh.setOnClickListener { checkUpdate() }
        download.setOnClickListener { downloadUpdate() }

        switchTab(if (pendingFocusKey != null) 0 else 0)
        refreshStatus()
        checkUpdate()
        renderPending()
        handleAuthIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAuthIntent(intent)
    }

    /** 接收系统浏览器登录完成后的 notifies://auth/callback?code=... 深度链接。 */
    private fun handleAuthIntent(i: Intent?): Boolean {
        val data = i?.data ?: return false
        if (data.scheme != "notifies" || data.host != "auth") return false
        i.data = null // 防止配置变更/重建时重复消费
        val code = data.getQueryParameter("code")
        if (code.isNullOrBlank()) {
            Toast.makeText(this, "登录回调缺少 code", Toast.LENGTH_SHORT).show()
            return true
        }
        if (Store.server(this).isBlank()) {
            Toast.makeText(this, "请先填写并保存服务器地址", Toast.LENGTH_SHORT).show()
            return true
        }
        Toast.makeText(this, "正在完成 Study3D ID 登录…", Toast.LENGTH_SHORT).show()
        Auth.exchangeCode(this, code) { ok, msg ->
            if (ok) {
                Toast.makeText(this, "登录成功", Toast.LENGTH_SHORT).show()
                NotifyService.start(this)
                refreshStatus()
                renderPending()
            } else {
                Toast.makeText(this, "登录失败：$msg", Toast.LENGTH_SHORT).show()
            }
        }
        return true
    }

    /** 校验并保存服务器地址；地址变更时清除旧登录态。 */
    private fun saveServerInput(): Boolean {
        val url = input.text.toString().trim().trimEnd('/')
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "地址需以 http:// 或 https:// 开头", Toast.LENGTH_SHORT).show()
            return false
        }
        if (url != Store.server(this)) Store.clearAuth(this)
        Store.setServer(this, url)
        return true
    }

    private fun switchTab(i: Int) {
        pageViews.forEachIndexed { idx, v ->
            v.visibility = if (idx == i) View.VISIBLE else View.GONE
        }
        tabUis.forEachIndexed { idx, t ->
            val color = if (idx == i) cAccent else cMutedTab
            t.icon.setColorFilter(color)
            t.label.setTextColor(color)
            t.label.paint.isFakeBoldText = idx == i
        }
        when (i) {
            0 -> renderPending()
            1 -> refreshStatus()
            2 -> {}
        }
    }

    override fun onResume() {
        super.onResume()
        ensureServiceRunning()
        NotifyService.instance?.markViewed() // 用户已打开 App 看到消息，停止响铃（仍需填说明确认）
        refreshStatus()
        renderPending()
        val hadToken = Auth.isLoggedIn(this)
        if (hadToken && Store.server(this).isNotBlank()) {
            Auth.checkMe(this) { ok, _ ->
                if (!ok && hadToken) {
                    if (NotifyService.instance != null) stopService(Intent(this, NotifyService::class.java))
                    Toast.makeText(this, "登录已过期，请重新登录", Toast.LENGTH_SHORT).show()
                }
                refreshStatus()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // HyperOS 打开 App 会清桌面角标；退回桌面/后台时把未确认数写回
        NotifyService.instance?.refreshBadge()
    }

    /** 消息 tab 徽标：待确认事件总数。 */
    private fun updateTabBadge() {
        if (!::tabUis.isInitialized) return
        val n = try { JSONArray(Store.events(this)).length() } catch (_: Exception) { 0 }
        val b = tabUis[0].badge
        if (n > 0) {
            b.text = if (n > 9) "9+" else n.toString()
            b.visibility = View.VISIBLE
        } else {
            b.visibility = View.GONE
        }
    }

    /** 供“复制 debug”和状态页展示的诊断文本。 */
    private fun debugText(): String {
        val ev = try { JSONArray(Store.events(this)) } catch (_: Exception) { JSONArray() }
        val nm = getSystemService(NotificationManager::class.java)
        val canBadge = nm.getNotificationChannel(NotifyService.CH_CRITICAL)?.canShowBadge()
        return buildString {
            appendLine("== notifies debug ==")
            appendLine("version=${Updater.currentVersion(this@MainActivity)}")
            appendLine("server=${Store.server(this@MainActivity)}")
            appendLine("loggedIn=${Auth.isLoggedIn(this@MainActivity)} user=${Store.userName(this@MainActivity)}")
            appendLine("criticalCount=${Store.criticalCount(this@MainActivity)}")
            appendLine("events(${ev.length()})=$ev")
            appendLine("lastSeq=${Store.lastSeq(this@MainActivity)} history=${try { JSONArray(Store.history(this@MainActivity)).length() } catch (_: Exception) { 0 }}")
            appendLine("received=${Store.received(this@MainActivity)}")
            appendLine("alarm=${Store.alarmState(this@MainActivity)}")
            appendLine("channelShowBadge=$canBadge")
        }
    }

    private fun refreshStatus() {
        val s = Store.server(this)
        loginStatus.text = when {
            s.isBlank() -> "Study3D ID：未配置服务器"
            !Auth.isLoggedIn(this) -> "Study3D ID：未登录（先保存地址，再点下方按钮登录）"
            else -> {
                val u = Store.userName(this)
                "Study3D ID：已登录" + (if (u.isNotBlank()) "（$u）" else "")
            }
        }
        status.text = when {
            s.isBlank() -> "状态：未配置服务器"
            NotifyService.instance == null -> "服务未连接，打开 App 会自动启动；也可点「保存并启动服务」"
            NotifyService.instance?.isWsConnected() == true -> "服务运行中，已实时连接"
            else -> "服务运行中，连接中…"
        }
    }

    private fun checkUpdate() {
        updateView.text = "版本：${Updater.currentVersion(this)} · 检查更新中…"
        updateView.setOnClickListener(null)
        Updater.check(this) { r ->
            updateResult = r
            if (r.hasUpdate) {
                updateView.text = "版本：${r.current} → 新版本 ${r.latest} 可用 · 点击后台下载安装"
                updateView.setTextColor(cAccent)
                updateView.setOnClickListener { downloadUpdate() }
                Toast.makeText(this, "发现新版本 ${r.latest}", Toast.LENGTH_SHORT).show()
            } else {
                updateView.text = if (r.latest == null)
                    "版本：${r.current} · 更新检查失败（需联网）· 点击重试"
                else "版本：${r.current} · 已是最新"
                updateView.setTextColor(cMuted)
                updateView.setOnClickListener { checkUpdate() }
            }
        }
    }

    /** App 内后台下载并拉起安装（优先服务端 /download，免跳浏览器）。 */
    private fun downloadUpdate() {
        val s = Store.server(this).trimEnd('/')
        val url = if (s.isNotBlank()) "$s/download" else updateResult?.apkUrl
        if (url.isNullOrBlank()) {
            Toast.makeText(this, "请先配置服务器地址", Toast.LENGTH_SHORT).show()
            return
        }
        Updater.downloadAndInstall(this, url) { msg ->
            runOnUiThread { updateView.text = msg }
        }
        switchTab(2)
    }

    /** 从本地缓存渲染待确认消息列表；critical 优先、升级次数高优先。 */
    private fun renderPending() {
        updateTabBadge()
        pendingBox.removeAllViews()
        val arr = try { JSONArray(Store.events(this)) } catch (_: Exception) { JSONArray() }
        val items = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) items.add(arr.getJSONObject(i))
        items.sortWith(compareBy(
            { if (it.optString("severity") == "critical") 0 else 1 },
            { -it.optInt("escalate", 0) }
        ))
        if (items.isEmpty()) {
            pendingBox.addView(TextView(this).apply {
                text = "暂无待确认消息，有新告警会显示在这里"
                textSize = 13f
                setTextColor(cMuted)
                setPadding(0, 24, 0, 0)
            })
        } else {
            for (e in items) {
                val key = e.optString("key")
                val sev = e.optString("severity")
                val title = e.optString("title")
                val body = e.optString("body")
                val esc = e.optInt("escalate", 0)
                val label = TextView(this).apply {
                    val tag = if (sev == "critical") "[紧急]" else "[警告]"
                    text = "$tag $title" + (if (esc > 0) "  ⚠升级×$esc" else "") +
                           (if (body.isNotBlank()) "\n$body" else "")
                    textSize = 14f
                    setTextColor(cTitle)
                    setPadding(0, 16, 0, 4)
                }
                val btn = Button(this).apply {
                    text = "确认并填写说明"
                    isAllCaps = false
                }
                btn.setOnClickListener { showAckDialog(key, title) }
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, 4, 0, 12)
                }
                card.addView(label); card.addView(btn)
                pendingBox.addView(card)
            }
            // 从通知栏点击某条确认时，自动弹出该条应答框
            if (!pendingFocusHandled && pendingFocusKey != null) {
                pendingFocusHandled = true
                items.firstOrNull { it.optString("key") == pendingFocusKey }?.let {
                    showAckDialog(it.optString("key"), it.optString("title"))
                }
            }
        }
        renderHistory()
    }

    /** 最近已结束（ack/resolved）事件：淡色列表，供断线/错过后回看，不参与角标与响铃。 */
    private fun renderHistory() {
        val arr = try { JSONArray(Store.history(this)) } catch (_: Exception) { JSONArray() }
        if (arr.length() == 0) return
        pendingBox.addView(TextView(this).apply {
            text = "最近已结束"
            textSize = 12f
            setTextColor(cMuted)
            setPadding(0, 28, 0, 4)
        })
        val n = minOf(arr.length(), 10)
        for (i in 0 until n) {
            val e = arr.optJSONObject(i) ?: continue
            val st = if (e.optString("state") == "ack") "已确认" else "已恢复"
            val sev = when (e.optString("severity")) {
                "critical" -> "[紧急]"; "warn" -> "[警告]"; else -> "[信息]"
            }
            val t = fmtTime(e.optString("acked_at").ifBlank { e.optString("updated_at") })
            pendingBox.addView(TextView(this).apply {
                text = "$st $sev ${e.optString("title")}" + (if (t.isNotBlank()) "  ·  $t" else "")
                textSize = 12f
                setTextColor(cMuted)
                setPadding(0, 6, 0, 6)
            })
        }
    }

    /** ISO(UTC) 时间转本地「MM-dd HH:mm」。 */
    private fun fmtTime(iso: String): String {
        if (iso.length < 19) return ""
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
            val d = sdf.parse(iso.substring(0, 19)) ?: return ""
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(d)
        } catch (_: Exception) { "" }
    }

    private fun showAckDialog(key: String, title: String) {
        val noteInput = EditText(this).apply {
            hint = "请填写处理说明（如：已重启服务、已联系值班）"
            minLines = 2
            gravity = Gravity.TOP
        }
        AlertDialog.Builder(this)
            .setTitle("应答：$title")
            .setMessage("确认后停止报警并记录说明")
            .setView(noteInput)
            .setPositiveButton("确认应答") { _, _ ->
                val note = noteInput.text.toString().trim()
                if (note.isBlank()) {
                    Toast.makeText(this, "请填写说明", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                ackEvent(key, note)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 发 ack（带说明）给前台服务，并本地即时移除该条、刷新角标与 widget。 */
    private fun ackEvent(key: String, note: String) {
        val i = Intent(this, NotifyService::class.java).apply {
            action = NotifyService.ACTION_ACK
            putExtra("key", key)
            putExtra("note", note)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i)
        else startService(i)

        // 本地即时移除（服务端广播回来后 reconcile 会再统一一次，幂等）
        NotifyService.instance?.localAck(key) // 立即取消通知并刷新角标/小部件，不等服务端广播
        val arr = try { JSONArray(Store.events(this)) } catch (_: Exception) { JSONArray() }
        val keep = JSONArray()
        var critical = 0
        for (i2 in 0 until arr.length()) {
            val e = arr.getJSONObject(i2)
            if (e.optString("key") != key) {
                keep.put(e)
                if (e.optString("severity") == "critical") critical++
            }
        }
        Store.setEvents(this, keep.toString())
        Store.setBadge(this, critical)
        Badge.setHyperOs(this, critical)
        NotifiesWidget.refreshAll(this)
        renderPending()
        refreshStatus()
        Toast.makeText(this, "已应答", Toast.LENGTH_SHORT).show()
    }

    /** 已配置服务器且已登录、服务未运行时自动拉起，免去每次打开 App 手动点“保存并启动服务”。 */
    private fun ensureServiceRunning() {
        if (Store.server(this).isBlank() || !Auth.isLoggedIn(this)) return
        if (NotifyService.instance == null) NotifyService.start(this)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
