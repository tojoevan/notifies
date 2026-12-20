package com.notifies.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
class MainActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var updateView: TextView
    private var updateResult: Updater.Result? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = 48
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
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
            setPadding(0, 0, 0, 48)
        }
        input = EditText(this).apply {
            hint = "服务器地址，如 http://192.168.1.10:8000"
            setText(Store.server(this@MainActivity))
            isSingleLine = true
        }
        val save = Button(this).apply { text = "保存并启动服务" }
        val stop = Button(this).apply { text = "停止服务" }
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
        val hint = TextView(this).apply {
            text = "提示：手机与服务端需在同一网络。首次请允许通知权限。\n" +
                   "桌面长按 → 小部件 → notifies 可添加待确认小部件。"
            textSize = 12f
            setTextColor(0xFF8B90A0.toInt())
            setPadding(0, 32, 0, 0)
        }
        root.addView(title); root.addView(sub); root.addView(input)
        root.addView(save); root.addView(stop); root.addView(status)
        root.addView(updateView); root.addView(hint)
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
        refreshStatus()
        checkUpdate()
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

    override fun onResume() { super.onResume(); refreshStatus() }

    private fun refreshStatus() {
        val s = Store.server(this)
        status.text = if (s.isBlank()) "状态：未配置服务器"
        else "服务器：$s\n待确认角标：${Store.badge(this)}\n已收消息帧：${Store.received(this)}"
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
