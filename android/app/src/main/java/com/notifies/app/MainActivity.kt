package com.notifies.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var updateView: TextView
    private lateinit var pendingBox: LinearLayout
    private var updateResult: Updater.Result? = null
    private var pendingFocusKey: String? = null
    private var pendingFocusHandled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingFocusKey = intent.getStringExtra("focus_key")

        val pad = 48
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            // targetSdk 35 强制 edge-to-edge，需主动让出状态栏高度，否则标题钻进状态栏
            @Suppress("DEPRECATION")
            setOnApplyWindowInsetsListener { v, insets ->
                v.setPadding(pad, pad + insets.systemWindowInsetTop, pad, pad)
                insets
            }
        }
        val title = TextView(this).apply {
            text = "notifies"
            textSize = 26f
            setTextColor(0xFFE6E8EE.toInt())
        }
        val sub = TextView(this).apply {
            text = "X notifies U · 第一版 demo"
            textSize = 13f
            setTextColor(0xFF8B90A0.toInt())
            setPadding(0, 0, 0, 36)
        }
        input = EditText(this).apply {
            hint = "服务器地址，如 http://192.168.1.10:8000"
            setText(Store.server(this@MainActivity))
            isSingleLine = true
        }
        val save = Button(this).apply { text = "保存并启动服务" }
        val stop = Button(this).apply { text = "停止服务" }
        val refresh = Button(this).apply { text = "检查更新" }
        val download = Button(this).apply { text = "下载最新版 APK" }
        status = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFF8B90A0.toInt())
            setPadding(0, 32, 0, 0)
        }
        updateView = TextView(this).apply {
            text = "版本：${Updater.currentVersion(this@MainActivity)} · 检查更新中…"
            textSize = 13f
            setTextColor(0xFF8B90A0.toInt())
            setPadding(0, 24, 0, 0)
        }
        val pendingTitle = TextView(this).apply {
            text = "待确认消息"
            textSize = 16f
            setTextColor(0xFFE6E8EE.toInt())
            setPadding(0, 40, 0, 12)
        }
        pendingBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val hint = TextView(this).apply {
            text = "提示：手机与服务端需在同一网络。首次请允许通知权限。\n" +
                   "小部件只显示待确认数，点击会打开本页，在下方填写说明后应答。\n" +
                   "桌面长按 → 小部件 → notifies 可添加小部件。"
            textSize = 12f
            setTextColor(0xFF8B90A0.toInt())
            setPadding(0, 32, 0, 0)
        }
        root.addView(title); root.addView(sub); root.addView(input)
        root.addView(save); root.addView(stop); root.addView(refresh); root.addView(download)
        root.addView(status); root.addView(updateView)
        root.addView(pendingTitle); root.addView(pendingBox); root.addView(hint)
        setContentView(root)

        save.setOnClickListener {
            val url = input.text.toString().trim().trimEnd('/')
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                Toast.makeText(this, "地址需以 http:// 开头", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Store.setServer(this, url)
            requestNotificationPermission()
            NotifyService.start(this)
            Toast.makeText(this, "服务已启动", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
        stop.setOnClickListener {
            stopService(Intent(this, NotifyService::class.java))
            Toast.makeText(this, "服务已停止", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
        refresh.setOnClickListener { checkUpdate() }
        download.setOnClickListener { openDownload() }
        refreshStatus()
        checkUpdate()
        renderPending()
    }

    private fun checkUpdate() {
        updateView.text = "版本：${Updater.currentVersion(this)} · 检查更新中…"
        updateView.setOnClickListener(null)
        Updater.check(this) { r ->
            updateResult = r
            if (r.hasUpdate) {
                updateView.text = "版本：${r.current} → 新版本 ${r.latest} 可用 · 点击下载安装"
                updateView.setTextColor(0xFF4C9AFF.toInt())
                updateView.setOnClickListener { Updater.open(this, r) }
                Toast.makeText(this, "发现新版本 ${r.latest}", Toast.LENGTH_SHORT).show()
            } else {
                updateView.text = if (r.latest == null)
                    "版本：${r.current} · 更新检查失败（需联网）· 点击重试"
                else "版本：${r.current} · 已是最新"
                updateView.setTextColor(0xFF8B90A0.toInt())
                updateView.setOnClickListener { checkUpdate() }
            }
        }
    }

    /** 用浏览器打开服务端托管的 APK 下载链接（不打断前台报警服务）。 */
    private fun openDownload() {
        val s = Store.server(this).trimEnd('/')
        if (s.isBlank()) {
            Toast.makeText(this, "请先配置服务器地址", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$s/download")))
        } catch (e: Exception) {
            Toast.makeText(this, "打开浏览器失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() { super.onResume(); refreshStatus(); renderPending() }

    private fun refreshStatus() {
        val s = Store.server(this)
        val ev = try { JSONArray(Store.events(this)) } catch (_: Exception) { JSONArray() }
        val sevs = (0 until ev.length()).mapNotNull { ev.optJSONObject(it)?.optString("severity") }
        val nm = getSystemService(NotificationManager::class.java)
        val canBadge = nm.getNotificationChannel(NotifyService.CH_CRITICAL)?.canShowBadge()
        status.text = if (s.isBlank()) "状态：未配置服务器"
        else "服务器：$s\n待确认角标：${Store.criticalCount(this)}（事件数 ${ev.length()}，severity=$sevs）\n已收消息帧：${Store.received(this)}\n响铃：${Store.alarmState(this)}\n系统渠道角标开关：$canBadge"
    }

    /** 从本地缓存渲染待确认消息列表；critical 优先、升级次数高优先。 */
    private fun renderPending() {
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
                text = "（暂无待确认消息）"
                textSize = 13f
                setTextColor(0xFF8B90A0.toInt())
            })
            return
        }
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
                setTextColor(if (sev == "critical") 0xFFE5484D.toInt() else 0xFFE6E8EE.toInt())
            }
            val btn = Button(this).apply {
                text = "确认并填写说明"
                isAllCaps = false
            }
            btn.setOnClickListener { showAckDialog(key, title) }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 16, 0, 16)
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
        NotifiesWidget.refreshAll(this)
        renderPending()
        refreshStatus()
        Toast.makeText(this, "已应答", Toast.LENGTH_SHORT).show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
