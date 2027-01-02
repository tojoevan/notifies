package com.notifies.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.text.util.Linkify
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var searchInput: EditText
    private lateinit var subTitle: TextView
    private lateinit var loginStatus: TextView
    private lateinit var loginBtn: Button
    private lateinit var updateView: TextView
    private var versionHeader = ""
    private lateinit var pendingBox: LinearLayout
    private lateinit var pagePending: LinearLayout
    private lateinit var pageStats: LinearLayout
    private lateinit var statsBox: LinearLayout
    private lateinit var pageService: LinearLayout
    private lateinit var channelsBox: LinearLayout
    private lateinit var pageAbout: LinearLayout
    private lateinit var aboutRefresh: SwipeRefreshLayout
    private lateinit var pageViews: List<View>
    private lateinit var tabUis: List<TabUi>
    private var updateResult: Updater.Result? = null
    private var pendingFocusKey: String? = null
    private var pendingFocusHandled = false
    private lateinit var saveBtn: Button
    private lateinit var stopBtn: Button
    private var currentTab = 0
    private var msgLimit = PAGE_SIZE
    private var msgTotal = 0
    private lateinit var msgRefresh: SwipeRefreshLayout
    private lateinit var msgScroll: ScrollView

    companion object {
        private const val PAGE_SIZE = 6
    }

    /** 服务运行/连接状态变化时由 NotifyService 广播，即时刷新按钮与状态标签。 */
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            refreshStatus()
            if (::pendingBox.isInitialized) renderPending()
            if (::channelsBox.isInitialized && currentTab == 2) renderChannels()
        }
    }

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

    /** 白底细边圆角卡片，与事件/统计卡片同一视觉。 */
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(0xFFFFFFFF.toInt())
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), 0xFFECEFF3.toInt())
        }
        setPadding(dp(12), dp(12), dp(12), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(cMuted)
        setPadding(dp(2), dp(20), 0, dp(8))
    }

    /** 卡片内按钮：白底细边圆角，主操作强调色、次操作标题色。 */
    private fun cardBtn(label: String, primary: Boolean = true) = Button(this).apply {
        text = label
        textSize = 14f
        isAllCaps = false
        stateListAnimator = null
        minHeight = 0
        minimumHeight = 0
        gravity = Gravity.CENTER
        setTextColor(if (primary) cAccent else cTitle)
        background = GradientDrawable().apply {
            setColor(0xFFFFFFFF.toInt())
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), 0xFFECEFF3.toInt())
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
    }

    /** 卡片内输入框：白底细边圆角，去掉默认下划线。 */
    private fun cardInput(et: EditText) = et.apply {
        textSize = 14f
        setTextColor(cTitle)
        setHintTextColor(cMuted)
        background = GradientDrawable().apply {
            setColor(0xFFFFFFFF.toInt())
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), 0xFFECEFF3.toInt())
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    /** 滚动时间选择器：时 / 分两列滚轮，确认后写入 HH:mm。 */
    private fun pickTime(et: EditText) {
        val cur = Store.quietMinutes(et.text.toString().trim()) ?: 0
        fun wheel(max: Int, init: Int) = NumberPicker(this).apply {
            minValue = 0
            maxValue = max
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            wrapSelectorWheel = true
            setFormatter { String.format(java.util.Locale.US, "%02d", it) }
            value = init
        }
        val hw = wheel(23, cur / 60)
        val mw = wheel(59, cur % 60)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(hw, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@MainActivity).apply {
                text = ":"
                textSize = 17f
                setTextColor(cMuted)
                gravity = Gravity.CENTER
            })
            addView(mw, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        AlertDialog.Builder(this)
            .setTitle("选择时间")
            .setView(row)
            .setPositiveButton("确定") { _, _ ->
                et.setText(String.format(java.util.Locale.US, "%02d:%02d", hw.value, mw.value))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingFocusKey = intent.getStringExtra("focus_key")
        Store.cleanupLegacyMessages(this)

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
        subTitle = TextView(this).apply {
            text = "自托管告警通知 · Beta"
            textSize = 14f
            setTextColor(cMuted)
            setPadding(pad, 2, pad, 12)
        }

        // ---------- 页1：待确认消息 ----------
        pagePending = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        searchInput = EditText(this).apply {
            hint = "搜索标题 / 内容 / 来源 / 说明"
            isSingleLine = true
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0xFFECEFF3.toInt())
            }
            setPadding(dp(12), dp(9), dp(12), dp(9))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    msgLimit = PAGE_SIZE
                    renderPending()
                }
            })
        }
        pendingBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pagePending.addView(searchInput, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })
        pagePending.addView(pendingBox)

        // ---------- 页2：统计 ----------
        pageStats = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        statsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pageStats.addView(statsBox)

        // ---------- 页3：服务 ----------
        pageService = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        input = EditText(this).apply {
            hint = "服务器地址，如 https://notifies.study3d.com"
            setText(Store.server(this@MainActivity))
            isSingleLine = true
        }
        cardInput(input)
        saveBtn = cardBtn("保存并启动服务")
        stopBtn = cardBtn("停止服务", primary = false)
        loginStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(cTitle)
        }
        loginBtn = cardBtn("使用 Study3D ID 登录", primary = false)
        // ---------- 静默时段（App 本地生效，不影响消息记录与角标） ----------
        val quietTitle = TextView(this).apply {
            text = "不响铃不震动，消息与角标照常保留"
            textSize = 12f
            setTextColor(cMuted)
        }
        val quietToggle = cardBtn("静默时段")
        val quietBypass = cardBtn("紧急告警穿透")
        val quietRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun quietRowOf(start: String, end: String): LinearLayout {
            val stEt = cardInput(EditText(this@MainActivity).apply {
                setText(start); hint = "HH:mm"; isSingleLine = true
                gravity = Gravity.CENTER
                isFocusable = false; isCursorVisible = false; isLongClickable = false
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { pickTime(this) }
            })
            val sep = TextView(this@MainActivity).apply {
                text = "→"; textSize = 14f; setTextColor(cMuted)
                setPadding(dp(6), 0, dp(6), 0)
            }
            val enEt = cardInput(EditText(this@MainActivity).apply {
                setText(end); hint = "HH:mm"; isSingleLine = true
                gravity = Gravity.CENTER
                isFocusable = false; isCursorVisible = false; isLongClickable = false
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { pickTime(this) }
            })
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            // 圆形删除图标：24dp 浅灰圆 + ×，外层 36dp 点击热区
            val del = FrameLayout(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                setOnClickListener { quietRows.removeView(row) }
                addView(TextView(this@MainActivity).apply {
                    text = "×"; textSize = 14f; setTextColor(cMuted)
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(0xFFF3F4F6.toInt())
                    }
                    layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
                })
            }
            row.addView(stEt); row.addView(sep); row.addView(enEt); row.addView(del)
            return row
        }
        fun renderQuietRows(segs: List<Pair<String, String>>) {
            quietRows.removeAllViews()
            segs.forEach { (s, e) -> quietRows.addView(quietRowOf(s, e)) }
        }
        fun collectQuietSegments(): List<Pair<String, String>>? {
            if (quietRows.childCount == 0) return null
            val out = mutableListOf<Pair<String, String>>()
            for (i in 0 until quietRows.childCount) {
                val row = quietRows.getChildAt(i) as LinearLayout
                val st = (row.getChildAt(0) as EditText).text.toString().trim()
                val en = (row.getChildAt(2) as EditText).text.toString().trim()
                if (Store.quietMinutes(st) == null || Store.quietMinutes(en) == null) return null
                out.add(st to en)
            }
            return out.sortedBy { Store.quietMinutes(it.first) ?: 0 }
        }
        val quietAdd = cardBtn("＋ 添加时段", primary = false).apply {
            setOnClickListener { quietRows.addView(quietRowOf("", "")) }
        }
        val quietApply = cardBtn("保存静默时段", primary = false)
        fun syncQuietUi() {
            quietToggle.text = "静默时段：" + (if (Store.quietEnabled(this)) "已开启" else "已关闭") +
                               (if (Store.inQuietHours(this)) "（当前静默中）" else "")
            quietBypass.text = "紧急告警穿透：" + if (Store.quietBypass(this)) "已开启" else "已关闭"
        }
        fun saveQuiet(
            enabled: Boolean = Store.quietEnabled(this),
            bypass: Boolean = Store.quietBypass(this),
            sortRows: Boolean = false
        ) {
            val segs = collectQuietSegments()
            if (segs == null) {
                Toast.makeText(this, "时间格式应为 HH:mm，请填写或删除空时段", Toast.LENGTH_SHORT).show()
                return
            }
            Store.setQuiet(this, enabled, segs, bypass)
            if (sortRows) renderQuietRows(segs)
            syncQuietUi()
            NotifyService.instance?.refreshQuiet()
        }
        renderQuietRows(Store.quietSegments(this))
        syncQuietUi()
        quietToggle.setOnClickListener { saveQuiet(enabled = !Store.quietEnabled(this)) }
        quietBypass.setOnClickListener { saveQuiet(bypass = !Store.quietBypass(this)) }
        quietApply.setOnClickListener { saveQuiet(sortRows = true) }

        val copyDebug = cardBtn("复制诊断信息", primary = false).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val svcAccount = card().apply { addView(loginStatus); addView(loginBtn) }
        val svcServer = card().apply { addView(input); addView(saveBtn); addView(stopBtn) }
        val svcQuiet = card().apply {
            addView(quietTitle); addView(quietToggle); addView(quietBypass); addView(quietRows)
            addView(quietAdd); addView(quietApply)
        }
        channelsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val svcChannels = card().apply { addView(channelsBox) }
        pageService.addView(sectionTitle("账号"))
        pageService.addView(svcAccount)
        pageService.addView(sectionTitle("服务器"))
        pageService.addView(svcServer)
        pageService.addView(sectionTitle("消息通道"))
        pageService.addView(svcChannels)
        pageService.addView(sectionTitle("静默时段"))
        pageService.addView(svcQuiet)
        pageService.addView(copyDebug)

        // ---------- 页4：关于 / 更新 ----------
        pageAbout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        updateView = TextView(this).apply {
            text = "版本：${Updater.currentVersion(this@MainActivity)} · ${Updater.currentApkSize(this@MainActivity)}"
            textSize = 14f
            setTextColor(cMuted)
            setLineSpacing(0f, 1.25f)
        }
        val refresh = cardBtn("检查更新", primary = false)
        val download = cardBtn("后台下载并安装最新版")
        val hint = TextView(this).apply {
            text = "首次使用请允许通知权限，并在系统设置中允许自启动与后台运行，避免收不到推送。\n" +
                   "小部件可拖拽调整宽高，最多显示 3 条待确认标题。\n" +
                   "桌面长按 → 小部件 → notifies 可添加小部件。"
            textSize = 12f
            setTextColor(cMuted)
            setPadding(dp(2), dp(16), dp(2), 0)
        }
        pageAbout.addView(sectionTitle("版本"))
        pageAbout.addView(card().apply { addView(updateView); addView(refresh); addView(download) })
        pageAbout.addView(sectionTitle("许可证"))
        fun badgePart(text: String, color: Int, left: Boolean) = TextView(this@MainActivity).apply {
            this.text = text
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(6), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
            background = GradientDrawable().apply {
                setColor(color)
                val r = dp(3).toFloat()
                cornerRadii = if (left) floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
                              else floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            }
        }
        val badge = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(20))
            addView(badgePart("License", 0xFF555555.toInt(), left = true))
            addView(badgePart("MITNC-1.0", 0xFFDD4343.toInt(), left = false))
        }
        val openLicense = View.OnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://github.com/the-shop/mitnc/blob/main/LICENSE")))
            } catch (_: Exception) {}
        }
        pageAbout.addView(card().apply {
            addView(badge)
            addView(TextView(this@MainActivity).apply {
                text = "源码开放 / 自托管 · MITNC-1.0（MIT + NO CLAUDE，非 OSI 认证开源许可证）"
                textSize = 12f
                setTextColor(cMuted)
                setPadding(0, dp(8), 0, 0)
            })
            addView(TextView(this@MainActivity).apply {
                text = "查看 MITNC-1.0 协议全文 →"
                textSize = 12f
                setTextColor(cAccent)
                setPadding(0, dp(8), 0, 0)
                setOnClickListener(openLicense)
            })
            setOnClickListener(openLicense)
        })
        pageAbout.addView(hint)

        fun scrollOf(v: View): ScrollView = ScrollView(this).apply {
            addView(v)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        msgScroll = ScrollView(this).apply {
            addView(pagePending)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setOnScrollChangeListener { v, _, y, _, _ ->
                val child = (v as ScrollView).getChildAt(0) ?: return@setOnScrollChangeListener
                if (child.height > 0 && y + v.height >= child.height - dp(48)) loadMoreMessages()
            }
        }
        msgRefresh = SwipeRefreshLayout(this).apply {
            setColorSchemeColors(cAccent)
            setBackgroundColor(0xFFF7F8FA.toInt())
            addView(msgScroll)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setOnRefreshListener { refreshHistory() }
        }
        aboutRefresh = SwipeRefreshLayout(this).apply {
            setColorSchemeColors(cAccent)
            setBackgroundColor(0xFFF7F8FA.toInt())
            addView(ScrollView(this@MainActivity).apply {
                addView(pageAbout)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            })
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        pageViews = listOf(msgRefresh, scrollOf(pageStats), scrollOf(pageService), aboutRefresh)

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
            Pair("统计", R.drawable.ic_tab_stats),
            Pair("服务", R.drawable.ic_tab_service),
            Pair("关于", R.drawable.ic_tab_about)
        )
        tabUis = tabDefs.mapIndexed { i, (labelText, iconRes) ->
            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
            }
            val badge = TextView(this).apply {
                textSize = 11f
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
        root.addView(title); root.addView(subTitle); root.addView(content)
        root.addView(divider); root.addView(bar)
        setContentView(root)

        // ---------- 事件 ----------
        saveBtn.setOnClickListener {
            if (!saveServerInput()) return@setOnClickListener
            requestNotificationPermission()
            if (!Auth.isLoggedIn(this)) {
                Toast.makeText(this, "请先使用 Study3D ID 登录", Toast.LENGTH_SHORT).show()
                Auth.openLogin(this)
                return@setOnClickListener
            }
            val running = NotifyService.instance != null
            if (running) {
                // 保存新地址后需重启服务才会用新配置重连
                stopService(Intent(this, NotifyService::class.java))
                window.decorView.postDelayed({
                    NotifyService.start(this)
                    window.decorView.postDelayed({ if (!isFinishing) refreshStatus() }, 400)
                }, 300)
                Toast.makeText(this, "配置已保存，正在重启服务", Toast.LENGTH_SHORT).show()
            } else {
                NotifyService.start(this)
                Toast.makeText(this, "服务已启动", Toast.LENGTH_SHORT).show()
            }
            refreshStatus()
            // 服务启动/创建是异步的，稍后再刷一次让按钮文案跟上运行状态
            window.decorView.postDelayed({ if (!isFinishing) refreshStatus() }, 400)
        }
        loginBtn.setOnClickListener {
            if (Auth.isLoggedIn(this)) {
                AlertDialog.Builder(this)
                    .setTitle("退出登录")
                    .setMessage("退出后将停止服务并清除本机登录令牌与缓存消息。")
                    .setPositiveButton("退出") { _, _ ->
                        Store.clearAuth(this)
                        Store.setEvents(this, "[]")
                        Store.setBadge(this, 0)
                        stopService(Intent(this, NotifyService::class.java))
                        renderPending()
                        Toast.makeText(this, "已退出登录", Toast.LENGTH_SHORT).show()
                        refreshStatus()
                        window.decorView.postDelayed({ if (!isFinishing) refreshStatus() }, 300)
                    }
                    .setNegativeButton("取消", null)
                    .show()
                return@setOnClickListener
            }
            if (!saveServerInput()) return@setOnClickListener
            requestNotificationPermission()
            Auth.openLogin(this)
        }
        stopBtn.setOnClickListener {
            stopService(Intent(this, NotifyService::class.java))
            Toast.makeText(this, "服务已停止", Toast.LENGTH_SHORT).show()
            refreshStatus()
            // 服务 onDestroy 是异步的，稍后再刷一次让按钮状态跟上
            window.decorView.postDelayed({ refreshStatus() }, 300)
        }
        copyDebug.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("notifies-debug", debugText()))
            Toast.makeText(this, "已复制诊断信息", Toast.LENGTH_SHORT).show()
        }
        refresh.setOnClickListener { checkUpdate() }
        aboutRefresh.setOnRefreshListener { checkUpdate { aboutRefresh.isRefreshing = false } }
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
        currentTab = i
        subTitle.text = listOf(
            "自托管告警通知 · Beta",
            "故障时长与恢复概览",
            "服务与静默时段",
            "版本与检查更新"
        )[i]
        pageViews.forEachIndexed { idx, v ->
            v.visibility = if (idx == i) View.VISIBLE else View.GONE
        }
        tabUis.forEachIndexed { idx, t ->
            val color = if (idx == i) cAccent else cMutedTab
            t.icon.setColorFilter(color)
            t.label.setTextColor(color)
            t.label.paint.isFakeBoldText = idx == i
        }
        searchInput.visibility = if (i == 0) View.VISIBLE else View.GONE
        when (i) {
            0 -> renderPending()
            1 -> renderStats()
            2 -> { refreshStatus(); renderChannels() }
            3 -> {}
        }
    }

    override fun onStart() {
        super.onStart()
        val f = IntentFilter(NotifyService.BROADCAST_STATE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(stateReceiver, f)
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
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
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
            appendLine("updateDiag=${Store.updateDiag(this@MainActivity)}")
            appendLine("dns=${Updater.serverDns(this@MainActivity)}")
            appendLine("ip=${try { Net.cachedIp(this@MainActivity, java.net.URL(Store.server(this@MainActivity)).host) } catch (_: Exception) { "" }}")
            val svc = NotifyService.instance
            val wsState = when {
                svc == null -> "stopped"
                svc.isWsConnected() -> "connected"
                else -> "disconnected"
            }
            appendLine("ws=$wsState wsDiag=${Store.wsDiag(this@MainActivity)}")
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
        val running = NotifyService.instance != null
        if (::loginBtn.isInitialized) {
            loginBtn.text = if (Auth.isLoggedIn(this)) "退出登录" else "使用 Study3D ID 登录"
        }
        // 按钮文案/可用态跟随服务运行状态：运行中「停止服务」可点，已停止「服务已停止」置灰
        if (::saveBtn.isInitialized) {
            saveBtn.text = if (running) "保存并重启服务" else "保存并启动服务"
            stopBtn.text = if (running) "停止服务" else "服务已停止"
            stopBtn.isEnabled = running
            stopBtn.alpha = if (running) 1f else 0.5f
        }
    }

    /** 保存通道订阅/策略到本地与服务端，并即时重算通知、角标与界面。 */
    private fun saveChannel(ch: String, subscribed: Boolean, prefs: JSONObject, label: String? = null) {
        NotifyService.saveSubscription(this, ch, subscribed, prefs, label)
        NotifyService.instance?.refreshQuiet()
        renderPending()
        renderChannels()
    }

    /** 手工添加/订阅一个通道（还没有消息也可以先订阅，等后端/Agent 往该 channel 发消息）。 */
    private fun addChannelDialog() {
        val chIn = EditText(this).apply {
            hint = "通道 ID（小写字母/数字/._-，如 infra）"
            isSingleLine = true
        }
        cardInput(chIn)
        val lbIn = EditText(this).apply {
            hint = "显示名称（可选，如 基础设施）"
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        cardInput(lbIn)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = "订阅后该通道的消息会独立分段显示并正常提醒；未订阅时消息静默进「草稿」段。"
                textSize = 12f; setTextColor(cMuted); setPadding(0, dp(8), 0, 0)
            })
            addView(chIn); addView(lbIn)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("添加通道")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("取消", null)
            .setPositiveButton("添加并订阅", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val ch = chIn.text.toString().trim().lowercase()
                val label = lbIn.text.toString().trim().take(24)
                if (!Regex("^[a-z0-9][a-z0-9._-]{0,31}$").matches(ch)) {
                    Toast.makeText(this, "通道 ID 只能是小写字母/数字/._-，1-32 位", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                saveChannel(ch, true, JSONObject().apply {
                    put("notify", true); put("bypassQuiet", false)
                }, label)
                Toast.makeText(this, "已订阅通道「${label.ifBlank { ch }}」", Toast.LENGTH_SHORT).show()
                dlg.dismiss()
            }
        }
        dlg.show()
    }

    /** 服务页「消息通道」：列出频道（订阅状态 + 待确认数），点击行设置策略，底部可手工添加通道。 */
    private fun renderChannels() {
        if (!::channelsBox.isInitialized) return
        channelsBox.removeAllViews()
        val cache = Store.channelCache(this)
        val subs = Store.subscriptions(this)
        val keys = LinkedHashSet<String>()
        val it = cache.keys()
        while (it.hasNext()) keys.add(it.next())
        val sk = subs.keys()
        while (sk.hasNext()) keys.add(sk.next())
        for (raw in listOf(Store.events(this), Store.history(this))) {
            val arr = try { JSONArray(raw) } catch (_: Exception) { continue }
            for (i in 0 until arr.length()) {
                val ch = arr.optJSONObject(i)?.txt("channel").orEmpty().ifBlank { "default" }
                keys.add(ch)
            }
        }
        if (keys.isEmpty()) {
            channelsBox.addView(TextView(this).apply {
                text = "暂无通道消息"; textSize = 12f; setTextColor(cMuted); setPadding(0, dp(2), 0, 0)
            })
        }
        for (ch in keys) {
            val obj = cache.optJSONObject(ch)
            val sub = subs.optJSONObject(ch)
            val label = sub?.txt("label").orEmpty().ifBlank { obj?.txt("label").orEmpty() }.ifBlank { ch }
            val subscribed = Store.isSubscribed(this, ch)
            val prefs = sub?.optJSONObject("prefs") ?: JSONObject()
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            left.addView(TextView(this).apply {
                text = label; textSize = 14f; setTextColor(cTitle)
                paint.isFakeBoldText = subscribed
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val subInfo = buildString {
                append(ch)
                if (obj != null) append(" · 待确认 ${obj.optInt("active_count", 0)}")
                if (!prefs.optBoolean("notify", true)) append(" · 通知已关")
                if (prefs.optBoolean("bypassQuiet", false)) append(" · 穿透静默")
            }
            left.addView(TextView(this).apply {
                text = subInfo; textSize = 12f; setTextColor(cMuted)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
            val subBtn: TextView = if (ch == "default") {
                TextView(this).apply {
                    text = "默认通道"
                    textSize = 12f
                    setTextColor(cMuted)
                    gravity = Gravity.CENTER
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                }
            } else {
                cardBtn(if (subscribed) "已订阅" else "未订阅", primary = subscribed).apply {
                    textSize = 12f
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    setOnClickListener { saveChannel(ch, !Store.isSubscribed(this@MainActivity, ch), prefs, label.takeIf { it != ch }) }
                }
            }
            subBtn.layoutParams = LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
                addView(left); addView(subBtn)
                setOnClickListener {
                    showChannelPrefs(ch, label, Store.isSubscribed(this@MainActivity, ch), prefs)
                }
            }
            channelsBox.addView(row)
        }
        channelsBox.addView(TextView(this).apply {
            text = "＋ 添加通道（按 channel ID 订阅）"
            textSize = 12f
            setTextColor(cAccent)
            setPadding(0, dp(10), 0, dp(2))
            setOnClickListener { addChannelDialog() }
        })
    }

    /** 单通道策略设置：显示名称、是否接收通知、是否在静默时段仍提醒。 */
    private fun showChannelPrefs(channel: String, label: String, subscribed: Boolean, prefs: JSONObject) {
        val nameIn = EditText(this).apply {
            hint = "显示名称（留空则用通道 ID）"
            isSingleLine = true
            if (label != channel) setText(label)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        cardInput(nameIn)
        val notifyCb = CheckBox(this).apply {
            text = "接收通知（响铃 / 通知栏）"; textSize = 14f; setTextColor(cTitle)
            isChecked = prefs.optBoolean("notify", true)
            setPadding(0, dp(8), 0, 0)
        }
        val bypassCb = CheckBox(this).apply {
            text = "静默时段仍提醒本通道"; textSize = 14f; setTextColor(cTitle)
            isChecked = prefs.optBoolean("bypassQuiet", false)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = "通道：$channel" + if (subscribed) "" else "（未订阅，通知不生效）"
                textSize = 12f; setTextColor(cMuted); setPadding(0, dp(8), 0, 0)
            })
            addView(nameIn)
            addView(notifyCb); addView(bypassCb)
        }
        lateinit var dlg: AlertDialog
        if (channel != "default") {
            box.addView(TextView(this).apply {
                text = "删除通道"
                textSize = 14f
                setTextColor(0xFFD92D20.toInt())
                setPadding(0, dp(18), 0, dp(4))
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("删除通道「$label」？")
                        .setMessage("仅删除该通道的订阅、显示名称与提醒策略，已有消息不受影响；后续消息仍会静默进入「草稿」段。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("删除") { _, _ ->
                            dlg.dismiss()
                            NotifyService.deleteSubscription(this@MainActivity, channel) { ok ->
                                if (ok) {
                                    renderPending()
                                    renderChannels()
                                    Toast.makeText(this@MainActivity, "已删除通道「$label」", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(this@MainActivity, "删除失败，请检查网络或登录状态", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        .show()
                }
            })
        }
        dlg = AlertDialog.Builder(this)
            .setTitle(label)
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val p = JSONObject().apply {
                    put("notify", notifyCb.isChecked)
                    put("bypassQuiet", bypassCb.isChecked)
                }
                val newLabel = nameIn.text.toString().trim().take(24).let { if (it == channel) "" else it }
                saveChannel(channel, Store.isSubscribed(this, channel), p, newLabel)
            }
            .create()
        dlg.show()
    }

    /** 关于页版本：常态只显示当前版本一行；有新版本时追加蓝色「新版本：x · 点击更新」。 */
    private fun setVersionText(current: String, newVersion: String? = null, checkNote: String = "") {
        val size = Updater.currentApkSize(this)
        val cur = "版本：$current" + (if (size.isBlank()) "" else " · $size") +
            if (checkNote.isBlank()) "" else " · $checkNote"
        versionHeader = cur
        if (newVersion == null) {
            updateView.text = cur
            return
        }
        val lat = "新版本：$newVersion · 点击更新"
        versionHeader = "$cur\n$lat"
        updateView.text = android.text.SpannableString(versionHeader).apply {
            setSpan(
                android.text.style.ForegroundColorSpan(cAccent),
                cur.length + 1, cur.length + 1 + lat.length,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    private fun checkUpdate(onDone: (() -> Unit)? = null) {
        setVersionText(Updater.currentVersion(this), checkNote = "检查中…")
        updateView.setTextColor(cMuted)
        updateView.setOnClickListener(null)
        Updater.check(this) { r ->
            updateResult = r
            updateView.setTextColor(cMuted)
            if (r.hasUpdate) {
                setVersionText(r.current, r.latest.orEmpty())
                updateView.setOnClickListener { downloadUpdate() }
                Toast.makeText(this, "发现新版本 ${r.latest}", Toast.LENGTH_SHORT).show()
            } else {
                setVersionText(r.current, checkNote = if (r.latest == null) "检查失败（需联网）· 点击重试" else "")
                updateView.setOnClickListener { checkUpdate() }
            }
            onDone?.invoke()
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
            runOnUiThread {
                updateView.text = if (versionHeader.isBlank()) msg else "$versionHeader\n$msg"
            }
        }
        switchTab(3)
    }

    /** 首页消息：按已订阅通道分段（可折叠），未订阅通道汇总到底部「草稿」段；段内待确认在前、已结束在后，每批 6 条上滑续加载。 */
    private fun renderPending() {
        updateTabBadge()
        Store.resetCollapsedOnce(this)
        pendingBox.removeAllViews()
        val q = searchInput.text.toString().trim().lowercase()
        val activeArr = try { JSONArray(Store.events(this)) } catch (_: Exception) { JSONArray() }
        val active = mutableListOf<JSONObject>()
        for (i in 0 until activeArr.length()) {
            val e = activeArr.optJSONObject(i) ?: continue
            if (matchesQuery(e, q)) active.add(e)
        }
        active.sortWith(compareBy(
            { if (it.txt("severity") == "critical") 0 else 1 },
            { -it.optInt("escalate", 0) }
        ))
        val matched = mutableListOf<Pair<JSONObject, Boolean>>()
        active.forEach { matched.add(it to false) }
        val histArr = try { JSONArray(Store.history(this)) } catch (_: Exception) { JSONArray() }
        val ended = mutableListOf<JSONObject>()
        for (i in 0 until histArr.length()) {
            val e = histArr.optJSONObject(i) ?: continue
            if (matchesQuery(e, q)) ended.add(e)
        }
        // 本地归档为到达顺序头插，旧事件重放可能插队；按服务端 seq 倒序展示
        ended.sortByDescending { it.optLong("seq") }
        ended.forEach { matched.add(it to true) }
        msgTotal = matched.size
        if (matched.isEmpty()) {
            pendingBox.addView(TextView(this).apply {
                text = if (q.isNotBlank()) "没有匹配的消息" else "暂无消息，有新消息会显示在这里"
                textSize = 14f
                setTextColor(cMuted)
                setPadding(0, dp(16), 0, 0)
            })
            return
        }
        // 按通道分组：已订阅通道各成一段，未订阅通道汇总到草稿段
        val byChannel = LinkedHashMap<String, MutableList<Pair<JSONObject, Boolean>>>()
        for (item in matched) {
            val ch = item.first.txt("channel").ifBlank { "default" }
            byChannel.getOrPut(ch) { mutableListOf() }.add(item)
        }
        val cache = Store.channelCache(this)
        val channelOrder = LinkedHashSet<String>()
        val ck = cache.keys()
        while (ck.hasNext()) channelOrder.add(ck.next())
        fun orderOf(ch: String): Int = channelOrder.indexOf(ch).let { if (it < 0) 999 else it }
        fun latestAt(ch: String): String = byChannel[ch].orEmpty()
            .maxOfOrNull { it.first.txt("updated_at").ifBlank { it.first.txt("created_at") } }.orEmpty()
        val subscribed = byChannel.keys.filter { Store.isSubscribed(this, it) }
            .sortedWith(compareByDescending<String> { latestAt(it) }.thenBy { orderOf(it) }.thenBy { it })
        val latestCh = subscribed.firstOrNull()
        val draft = byChannel.keys.filter { !Store.isSubscribed(this, it) }
        val searching = q.isNotBlank()
        var budget = msgLimit
        var shownCount = 0

        fun addCard(item: Pair<JSONObject, Boolean>, showChannel: Boolean) {
            val (e, ended) = item
            if (ended) pendingBox.addView(eventCard(e, ended = true, showChannel = showChannel))
            else pendingBox.addView(eventCard(e, ended = false, showChannel = showChannel) {
                showAckDialog(e.txt("key"), e.txt("title"), e.txt("source"))
            })
        }

        fun addSection(key: String, title: String, items: List<Pair<JSONObject, Boolean>>,
                       draftMode: Boolean, defaultCollapsed: Boolean) {
            val pendingN = items.count { !it.second }
            val collapsed = !searching && Store.collapsed(this, key, defaultCollapsed)
            val info = buildString {
                if (draftMode) {
                    append("${items.size} 条")
                } else {
                    if (pendingN > 0) append("待确认 $pendingN")
                    if (items.size > pendingN) {
                        if (isNotEmpty()) append(" · ")
                        append("已结束 ${items.size - pendingN}")
                    }
                }
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(10), dp(2), dp(6))
                addView(TextView(this@MainActivity).apply {
                    text = title
                    textSize = 14f
                    setTextColor(cTitle)
                    paint.isFakeBoldText = true
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                addView(TextView(this@MainActivity).apply {
                    text = info
                    textSize = 12f
                    setTextColor(cMuted)
                    setPadding(dp(8), 0, 0, 0)
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(TextView(this@MainActivity).apply {
                    text = if (collapsed) "▸" else "▾"
                    textSize = 12f
                    setTextColor(cMuted)
                })
                setOnClickListener {
                    if (searching) return@setOnClickListener
                    Store.setCollapsed(this@MainActivity, key, !collapsed)
                    val y = msgScroll.scrollY
                    renderPending()
                    msgScroll.post { msgScroll.scrollTo(0, y) }
                }
            }
            pendingBox.addView(head)
            if (collapsed) return
            for (item in items) {
                if (budget <= 0) break
                budget--
                shownCount++
                addCard(item, showChannel = draftMode)
            }
        }

        for (ch in subscribed) {
            val items = byChannel[ch] ?: continue
            addSection("ch:$ch", Store.channelLabel(this, ch), items,
                draftMode = false, defaultCollapsed = ch != latestCh)
        }
        if (draft.isNotEmpty()) {
            val draftItems = draft.flatMap { byChannel[it] ?: emptyList() }
            addSection("draft", "草稿（未订阅通道）", draftItems,
                draftMode = true, defaultCollapsed = true)
        }
        when {
            msgTotal > shownCount && budget <= 0 -> pendingBox.addView(listFooter("上滑加载更早的消息"))
            msgTotal >= PAGE_SIZE -> pendingBox.addView(listFooter("已显示全部 $msgTotal 条"))
        }
        if (msgTotal > shownCount && budget <= 0) fillMessagesIfShort()
        // 从通知栏点击某条确认时，自动弹出该条应答框
        if (!pendingFocusHandled && pendingFocusKey != null) {
            pendingFocusHandled = true
            matched.firstOrNull { !it.second && it.first.txt("key") == pendingFocusKey }?.let {
                showAckDialog(it.first.txt("key"), it.first.txt("title"), it.first.txt("source"))
            }
        }
    }

    private fun matchesQuery(e: JSONObject, q: String): Boolean {
        if (q.isBlank()) return true
        return listOf("title", "body", "source", "key", "ack_note",
            "summary", "channel", "channel_label", "kind", "group_label")
            .any { e.txt(it).lowercase().contains(q) }
    }

    /** 列表尾部提示：还有下一批 / 已到末尾。 */
    private fun listFooter(text: String) = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(cMuted)
        gravity = Gravity.CENTER
        setPadding(0, dp(4), 0, dp(12))
    }

    /** 滚到列表底部时追加下一批，保持当前滚动位置。 */
    private fun loadMoreMessages() {
        if (msgLimit >= msgTotal) return
        val y = msgScroll.scrollY
        msgLimit += PAGE_SIZE
        renderPending()
        msgScroll.post { msgScroll.scrollTo(0, y) }
    }

    /** 首屏不足一屏时继续补下一批，避免内容不够滚导致永远无法加载更多。 */
    private fun fillMessagesIfShort(retry: Int = 3) {
        if (msgLimit >= msgTotal) return
        msgScroll.post {
            val child = msgScroll.getChildAt(0) ?: return@post
            if (child.height <= 0) {
                if (retry > 0) fillMessagesIfShort(retry - 1)
                return@post
            }
            if (child.height <= msgScroll.height) {
                msgLimit += PAGE_SIZE
                renderPending()
            }
        }
    }

    /** 下拉刷新：重新拉取服务端最近 100 条历史归档并合并，回到首屏。 */
    private fun refreshHistory() {
        val svc = NotifyService.instance
        if (svc == null) {
            msgRefresh.isRefreshing = false
            renderPending()
            return
        }
        svc.refreshHistory { ok ->
            msgRefresh.isRefreshing = false
            msgLimit = PAGE_SIZE
            renderPending()
            if (ok) msgScroll.smoothScrollTo(0, 0)
            else Toast.makeText(this, "刷新失败，请检查网络", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 告警标题常见形态「类型［修饰］：名称」（如「项目离线［服务真实故障（双探测点一致）］：AIGC 工具箱」）。
     * 拆出名称与去括号修饰的类型；无冒号、名称空或类型超过 6 字时不拆（长句保留原文）。
     */
    private fun splitEventTitle(title: String): Pair<String, String> {
        val t = title.trim()
        val i = maxOf(t.lastIndexOf('：'), t.lastIndexOf(':'))
        if (i <= 0 || i >= t.length - 1) return t to ""
        val head = t.substring(0, i)
        if (head.contains("http", ignoreCase = true)) return t to ""
        val name = t.substring(i + 1).trim()
        if (name.isEmpty()) return t to ""
        var type = head
        val bracket = Regex("\\[[^\\]]*\\]|［[^］]*］|\\([^)]*\\)|（[^）]*）")
        while (true) {
            val next = type.replace(bracket, "").trim()
            if (next == type) break
            type = next
        }
        return name to (if (type.length <= 6) type else "")
    }

    /** 单行极简事件卡片：色点 + 名称（14sp）+ 类型（12sp）+ 右侧「确认」或时间；草稿段类型位显示通道名。 */
    private fun eventCard(e: JSONObject, ended: Boolean, showChannel: Boolean = false,
                          onAck: (() -> Unit)? = null): LinearLayout {
        val sev = e.txt("severity")
        val sevColor = when (sev) { "critical" -> cDanger; "warn" -> 0xFFF5A524.toInt(); else -> 0xFF3E63DD.toInt() }
        val shortTime = fmtTime(e.txt("created_at")).take(11)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0xFFECEFF3.toInt())
            }
            setPadding(dp(12), dp(14), dp(12), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            alpha = if (ended) 0.6f else 1f
        }
        card.addView(View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(sevColor) }
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { rightMargin = dp(10) }
        })
        val (name, type) = splitEventTitle(e.txt("title").ifBlank { "（无标题）" })
        val kindTag = when (e.txt("kind")) {
            "work.cert_soon" -> "证书临期"
            "work.cert_expired" -> "证书过期"
            else -> ""
        }
        val tag = if (showChannel) Store.channelLabel(this, e.txt("channel").ifBlank { "default" })
                  else e.txt("brief").ifBlank { type.ifBlank { kindTag } }
        card.addView(TextView(this).apply {
            text = name
            textSize = 14f
            setTextColor(cTitle)
            paint.isFakeBoldText = !ended
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // 类型列固定列宽、始终占位，保证各行类型纵向对齐（草稿段显示通道名，稍宽）
        card.addView(TextView(this).apply {
            text = tag
            textSize = 12f
            setTextColor(cMuted)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }, LinearLayout.LayoutParams(dp(if (showChannel) 84 else 60), ViewGroup.LayoutParams.WRAP_CONTENT))
        // 右侧列固定列宽、左对齐，时间/确认从同一位置开始
        val ackRequired = e.optBoolean("ack_required", true)
        if (ended || !ackRequired) card.addView(TextView(this).apply {
            text = shortTime
            textSize = 12f
            setTextColor(cMuted)
            maxLines = 1
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }, LinearLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT)) else card.addView(TextView(this).apply {
            text = "确认"
            textSize = 12f
            setTextColor(cAccent)
            paint.isFakeBoldText = true
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), 0, dp(2))
            setOnClickListener { onAck?.invoke() }
        }, LinearLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT))
        card.setOnClickListener { showEventDetail(e, ended, onAck) }
        return card
    }

    /** 从正文取关键信息：优先「判定：」结论句；否则取要点列表（最多 3 条）；再否则首条非网址文本。其余正文进原始信息。 */
    private fun summaryLine(body: String): String {
        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        lines.firstOrNull { it.startsWith("判定：") || it.startsWith("判定:") }?.let { return it }
        val bullets = lines.filter { it.startsWith("· ") || it.startsWith("• ") || it.startsWith("- ") }
        if (bullets.isNotEmpty()) return bullets.take(3).joinToString("\n")
        return lines.filter { !it.startsWith("http://") && !it.startsWith("https://") }
            .take(3).joinToString("\n")
    }

    /** 事件详情：首屏只留名称 + 类型/状态 + 结论（summary/fields）+ 时间（含应答说明）；完整字段与正文收进「原始信息」折叠区。 */
    private fun showEventDetail(e: JSONObject, ended: Boolean, onAck: (() -> Unit)? = null) {
        val fullTitle = e.txt("title").ifBlank { "（无标题）" }
        val (name, type) = splitEventTitle(fullTitle)
        val sev = e.txt("severity")
        val sevLabel = when (sev) { "critical" -> "紧急"; "warn" -> "警告"; else -> "信息" }
        val isAck = e.txt("state") == "ack"
        val isDone = e.txt("state") == "done"
        val ackRequired = e.optBoolean("ack_required", true)
        val stText = if (ended) (if (isAck) "已确认" else if (isDone) "已结束" else "已恢复")
                     else (if (ackRequired) "待确认" else "进行中")
        val start = fmtTime(e.txt("created_at"))
        val endRaw = e.txt("acked_at").ifBlank { e.txt("updated_at") }
        val end = fmtTime(endRaw)
        val dur = isoMillis(e.txt("created_at"))?.let { a ->
            isoMillis(endRaw)?.let { b -> fmtDur(a, b) }
        } ?: ""
        val channel = e.txt("channel").ifBlank { "default" }
        val channelLabel = Store.channelLabel(this, channel)
        val kind = e.txt("kind")
        val group = e.txt("group")
        val groupLabel = e.txt("group_label")
        val esc = e.optInt("escalate", 0)
        val note = e.txt("ack_note")
        val body = e.txt("body")

        val clickUrl = e.txt("click_url")
        val hasClick = clickUrl.startsWith("http://") || clickUrl.startsWith("https://")
        // actions：open_url 作为可点击按钮/行；ack 已由底部「确认」承载，其余未知类型忽略
        data class Act(val label: String, val url: String)
        val openActs = mutableListOf<Act>()
        val actArr = e.optJSONArray("actions") ?: JSONArray()
        for (i in 0 until actArr.length()) {
            val a = actArr.optJSONObject(i) ?: continue
            val u = a.txt("url").trim()
            if (a.txt("action") == "ack" || a.txt("type") == "ack") continue
            if (!(u.startsWith("http://") || u.startsWith("https://"))) continue
            openActs.add(Act(a.txt("label").ifBlank { "打开" }, u))
        }
        val primaryUrl: String
        val primaryLabel: String
        if (hasClick) {
            primaryUrl = clickUrl; primaryLabel = "打开项目网址 ↗"
        } else if (openActs.isNotEmpty()) {
            primaryUrl = openActs.first().url; primaryLabel = "打开链接 ↗"
        } else { primaryUrl = ""; primaryLabel = "" }
        val extraActs = if (hasClick) openActs else openActs.drop(1)

        val headType = type.ifBlank { fullTitle.substringBefore('：').takeIf { it != fullTitle } ?: fullTitle }
        val head = listOf(headType, stText).filter { it.isNotBlank() }.joinToString(" · ")
        val sumText = e.txt("summary").trim().ifBlank { summaryLine(body) }
        // fields 自由数组：首屏以「label：value」逐行展示
        val fieldText = buildString {
            val fs = e.optJSONArray("fields") ?: JSONArray()
            for (i in 0 until fs.length()) {
                val f = fs.optJSONObject(i) ?: continue
                val fl = f.txt("label").trim()
                val fv = f.txt("value").trim()
                if (fl.isBlank() && fv.isBlank()) continue
                if (isNotEmpty()) append("\n")
                append(if (fl.isNotBlank()) "$fl：$fv" else fv)
            }
        }
        val firstScreen = listOf(sumText, fieldText).filter { it.isNotBlank() }.joinToString("\n")
        val endShort = if (start.length >= 5 && end.length >= 11 && end.take(5) == start.take(5)) {
            end.take(11).takeLast(5)
        } else end.take(11)
        val isResolved = e.txt("state") == "resolved"
        val timeLine = when {
            start.isBlank() -> ""
            ended -> listOf(
                if (isResolved) "故障 ${start.take(11)} → 恢复 ${end.take(11)}" else "${start.take(11)} → $endShort",
                if (!isDone && dur.isNotBlank()) "持续 $dur" else ""
            ).filter { it.isNotBlank() }.joinToString(" · ")
            else -> "${start.take(11)} 起"
        }
        val metaHead = listOf(channelLabel, timeLine).filter { it.isNotBlank() }.joinToString(" · ")
        val meta = listOf(metaHead, if (note.isNotBlank()) "说明：$note" else "")
            .filter { it.isNotBlank() }.joinToString("\n")
        val raw = buildString {
            appendLine("标题：$fullTitle")
            appendLine("通道：$channelLabel（$channel）")
            if (kind.isNotBlank()) appendLine("类型 kind：$kind")
            if (group.isNotBlank()) appendLine("分组：${groupLabel.ifBlank { group }}（$group）")
            appendLine("级别：$sevLabel（$sev）")
            appendLine("key：${e.txt("key")}")
            appendLine("来源：${e.txt("source")}")
            appendLine("状态：$stText" + (if (e.txt("mode") == "event") " · 一次性" else "") +
                       (if (!ackRequired) " · 无需确认" else ""))
            if (start.isNotBlank()) appendLine("开始时间：$start")
            val endLabel = if (isAck) "确认时间" else if (isDone) "结束时间" else "恢复时间"
            if (end.isNotBlank() && ended) appendLine("$endLabel：$end")
            if (isAck && dur.isNotBlank() && ended) appendLine("持续时长：$dur")
            if (esc > 0) appendLine("升级次数：$esc")
            if (note.isNotBlank()) appendLine("应答说明：$note")
            val rawData = e.opt("data")
            val data = when (rawData) {
                is JSONObject -> rawData
                is String -> try { JSONObject(rawData) } catch (_: Exception) { null }
                else -> null
            }
            if (data != null && data.length() > 0) appendLine("附加数据：${data.toString(2)}")
            if (hasClick) appendLine("项目网址：$clickUrl")
            if (body.isNotBlank()) {
                appendLine("完整正文：")
                appendLine(body.trimEnd())
            }
        }.trimEnd()

        var dlg: AlertDialog? = null
        val box = detailBox(firstScreen, meta, raw, head = head)
        // 附加操作行（第二个及以后的 open_url）；主操作放底部按钮
        for (a in extraActs) {
            box.addView(TextView(this).apply {
                text = "${a.label} ↗"
                textSize = 14f
                setTextColor(cAccent)
                setPadding(0, dp(10), 0, 0)
                setOnClickListener {
                    try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(a.url))) }
                    catch (_: Exception) { Toast.makeText(this@MainActivity, "无法打开该网址", Toast.LENGTH_SHORT).show() }
                }
            })
        }
        // 未订阅通道：详情内提供一键订阅（草稿段的主要入口）
        if (!Store.isSubscribed(this, channel)) {
            box.addView(TextView(this).apply {
                text = "＋ 订阅通道「${channelLabel}」"
                textSize = 14f
                setTextColor(cAccent)
                paint.isFakeBoldText = true
                setPadding(0, dp(12), 0, 0)
                setOnClickListener {
                    val prefs = Store.subscriptions(this@MainActivity)
                        .optJSONObject(channel)?.optJSONObject("prefs") ?: JSONObject()
                    saveChannel(channel, true, prefs)
                    dlg?.dismiss()
                    Toast.makeText(this@MainActivity, "已订阅「${channelLabel}」", Toast.LENGTH_SHORT).show()
                }
            })
        }
        val b = AlertDialog.Builder(this)
            .setTitle(name.ifBlank { "（无标题）" })
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭", null)
        if (primaryUrl.isNotBlank()) b.setPositiveButton(primaryLabel) { _, _ ->
            try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(primaryUrl))) }
            catch (_: Exception) { Toast.makeText(this, "无法打开该网址", Toast.LENGTH_SHORT).show() }
        }
        if (!ended && ackRequired) b.setNeutralButton("确认并填写说明") { _, _ -> onAck?.invoke() }
        dlg = b.create()
        dlg.show()
    }

    /** 详情弹窗共用内容：可选头部小字 + 摘要正文 + 一行元信息 + 可展开的原始信息/明细。 */
    private fun detailBox(body: String, meta: String, raw: String, foldLabel: String = "原始信息", head: String = ""): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        if (head.isNotBlank()) box.addView(TextView(this).apply {
            text = head
            textSize = 12f
            setTextColor(cMuted)
            setPadding(0, dp(8), 0, 0)
        })
        if (body.isNotBlank()) box.addView(TextView(this).apply {
            text = body
            textSize = 14f
            setTextColor(cTitle)
            setPadding(0, if (head.isNotBlank()) dp(6) else dp(8), 0, 0)
        })
        if (meta.isNotBlank()) box.addView(TextView(this).apply {
            text = meta
            textSize = 12f
            setTextColor(cMuted)
            setPadding(0, dp(10), 0, 0)
        })
        if (raw.isNotBlank()) {
            val rawView = TextView(this).apply {
                text = raw
                textSize = 12f
                setTextColor(cMuted)
                visibility = View.GONE
                setPadding(0, dp(8), 0, 0)
                setTextIsSelectable(true)
            }
            Linkify.addLinks(rawView, Linkify.WEB_URLS)
            val copyBtn = TextView(this).apply {
                text = "复制"
                textSize = 12f
                setTextColor(cAccent)
                paint.isFakeBoldText = true
                setPadding(dp(14), dp(12), 0, dp(4))
                visibility = View.GONE
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText(foldLabel, raw))
                    Toast.makeText(this@MainActivity, "已复制$foldLabel", Toast.LENGTH_SHORT).show()
                }
            }
            val foldBtn = TextView(this).apply {
                text = "$foldLabel ▾"
                textSize = 12f
                setTextColor(cMuted)
                setPadding(0, dp(12), 0, dp(4))
                setOnClickListener {
                    val open = rawView.visibility == View.VISIBLE
                    rawView.visibility = if (open) View.GONE else View.VISIBLE
                    copyBtn.visibility = rawView.visibility
                    text = if (open) "$foldLabel ▾" else "$foldLabel ▴"
                }
            }
            box.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(foldBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(copyBtn)
            })
            box.addView(rawView)
        }
        return box
    }

    /** 统计卡片详情：结论 + 一行元信息 + 明细折叠，与事件详情同构。 */
    private fun showStatDetail(title: String, body: String, meta: String, raw: String = "") {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(detailBox(body, meta, raw, "明细")) })
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 统计页：与 Web 面板同口径（近 14 天、仅自动恢复计故障时长），卡片均可点开明细。 */
    private fun renderStats() {
        statsBox.removeAllViews()
        val merged = LinkedHashMap<String, JSONObject>()
        for (raw in listOf(Store.events(this), Store.history(this))) {
            val arr = try { JSONArray(raw) } catch (_: Exception) { continue }
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                merged[e.txt("source") + "/" + e.txt("key")] = e
            }
        }
        val all = merged.values.toList()
        val ended = all.filter { it.txt("state") != "active" }
        val auto = ended.filter { it.txt("state") == "resolved" }
        val p = { n: Int -> String.format(java.util.Locale.US, "%02d", n) }
        val today = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }
        class Day(val label: String, val day: String, var count: Int = 0, var sec: Long = 0)
        val days = (13 downTo 0).map { i ->
            val c = today.clone() as java.util.Calendar
            c.add(java.util.Calendar.DAY_OF_YEAR, -i)
            Day("${p(c.get(java.util.Calendar.MONTH) + 1)}-${p(c.get(java.util.Calendar.DAY_OF_MONTH))}",
                p(c.get(java.util.Calendar.DAY_OF_MONTH)))
        }
        val byDay = days.associateBy { it.label }
        var totalSec = 0L
        for (e in auto) {
            val a = isoMillis(e.txt("created_at")) ?: continue
            val b = isoMillis(e.txt("updated_at")) ?: continue
            val dur = (b - a) / 1000
            if (dur < 0 || dur >= 86400L * 14) continue
            val c = java.util.Calendar.getInstance().apply { timeInMillis = a }
            val d = byDay["${p(c.get(java.util.Calendar.MONTH) + 1)}-${p(c.get(java.util.Calendar.DAY_OF_MONTH))}"] ?: continue
            d.count++; d.sec += dur; totalSec += dur
        }
        val avg = if (auto.isNotEmpty()) fmtDur(0, (totalSec / auto.size) * 1000) else "—"
        val rate = if (ended.isNotEmpty()) Math.round(auto.size * 100f / ended.size) else 0
        val active = days.filter { it.count > 0 }
        val peak = active.maxByOrNull { it.sec }
        val byDayText = active.joinToString("\n") { "${it.label} · ${it.count} 次 · ${fmtDur(0, it.sec * 1000)}" }
        val ackCount = ended.size - auto.size

        fun card(big: String, label: String, index: Int, onClick: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt()); cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0xFFECEFF3.toInt())
            }
            setPadding(dp(10), dp(12), dp(10), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = if (index > 0) dp(10) else 0
            }
            addView(TextView(this@MainActivity).apply {
                text = big; textSize = 17f; setTextColor(cTitle); paint.isFakeBoldText = true
                maxLines = 1
            })
            addView(TextView(this@MainActivity).apply {
                text = label; textSize = 12f; setTextColor(cMuted); setPadding(0, dp(3), 0, 0)
            })
            setOnClickListener { onClick() }
        }
        fun statTitle(name: String) = TextView(this).apply {
            text = name; textSize = 12f; setTextColor(cMuted)
            setPadding(dp(2), dp(22), 0, dp(8))
        }

        statsBox.addView(statTitle("概览"))
        statsBox.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(card("${all.size}", "累计告警", 0) {
                showStatDetail("累计告警", "${all.size} 条（近 14 天）",
                    "自动恢复 ${auto.size} · 人工确认 $ackCount",
                    "级别：紧急 ${all.count { it.txt("severity") == "critical" }} · 警告 ${all.count { it.txt("severity") == "warn" }} · 信息 ${all.count { it.txt("severity") == "info" }}\n" +
                    "来源：${all.groupingBy { it.txt("source") }.eachCount().entries.joinToString(" · ") { "${it.key} ${it.value}" }}")
            })
            addView(card(avg, "平均故障时长", 1) {
                showStatDetail("平均故障时长", "$avg（自动恢复 ${auto.size} 次）",
                    if (peak != null) "峰值日 ${peak.label} ${fmtDur(0, peak.sec * 1000)} · 有故障 ${active.size} 天" else "暂无自动恢复记录",
                    "口径：created_at → updated_at，仅自动恢复\n人工确认不计入，避免等待时间拉高均值\n\n$byDayText")
            })
            addView(card("$rate%", "自动恢复率", 2) {
                showStatDetail("自动恢复率", "$rate% · 自动恢复 ${auto.size} / 共 ${ended.size}",
                    "人工确认 $ackCount 次",
                    "自动恢复：系统或推送方解除告警\n人工确认：用户在 App 填写说明后确认\n按已结束事件统计")
            })
        })

        statsBox.addView(statTitle("故障时长趋势"))
        val max = days.maxOfOrNull { it.sec } ?: 0L
        val trendTitle = "近 14 天" + (peak?.let { " · 峰值 ${fmtDur(0, it.sec * 1000)}" } ?: "")
        val trendCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt()); cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0xFFECEFF3.toInt())
            }
            setPadding(dp(12), dp(12), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = trendTitle
                    textSize = 12f; setTextColor(cMuted)
                })
                addView(View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
                addView(TextView(this@MainActivity).apply {
                    text = "›"; textSize = 12f; setTextColor(0xFFC4CAD4.toInt())
                })
            })
        }
        val bars = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, dp(12), 0, 0)
        }
        for (d in days) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    showStatDetail("${d.label} · 故障时长",
                        if (d.count > 0) "总 ${fmtDur(0, d.sec * 1000)} · ${d.count} 次" else "无自动恢复故障",
                        if (d.count > 0) "平均 ${fmtDur(0, (d.sec / d.count) * 1000)} · 按故障发生日统计" else "",
                        "")
                }
            }
            val h = if (d.count > 0) maxOf(4, if (max > 0) (d.sec * 66 / max).toInt() else 4) else 2
            col.addView(View(this).apply {
                background = GradientDrawable().apply {
                    setColor(if (d.count > 0) 0xFFFFA524.toInt() else 0xFFECEFF3.toInt())
                    cornerRadius = dp(3).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(dp(14), dp(h))
            })
            col.addView(TextView(this).apply {
                text = d.day; textSize = 11f; setTextColor(cMuted); setPadding(0, dp(3), 0, 0)
            })
            bars.addView(col)
        }
        trendCard.addView(bars)
        trendCard.setOnClickListener {
            showStatDetail("故障时长趋势",
                "近 14 天累计 ${fmtDur(0, totalSec * 1000)}",
                if (peak != null) "有故障 ${active.size} 天 · 峰值 ${peak.label}（${fmtDur(0, peak.sec * 1000)}）" else "暂无自动恢复记录",
                if (byDayText.isNotBlank()) "点击单根柱子查看当天明细\n\n$byDayText" else "")
        }
        statsBox.addView(trendCard)

        statsBox.addView(statTitle("项目故障时长 Top10"))
        // 标题冒号后为项目名；聚合消息（「N 项异常」）正文按「· 标题」逐条分拆
        fun projectOf(title: String): String {
            val t = title.trim().trimStart('·').trim()
            val c = t.lastIndexOf('：').let { if (it >= 0) it else t.lastIndexOf(':') }
            return if (c >= 0) t.substring(c + 1).trim().ifBlank { t } else t
        }
        fun splitProjects(e: JSONObject): List<String> {
            val parts = e.txt("body").split('\n').map { it.trim() }
                .filter { it.startsWith("·") }.map { projectOf(it.removePrefix("·")) }
            return parts.ifEmpty { listOf(projectOf(e.txt("title").ifBlank { "（无标题）" })) }
        }
        class ProjStat(var sec: Long = 0, val items: MutableList<String> = mutableListOf())
        val byProj = LinkedHashMap<String, ProjStat>()
        for (e in auto) {
            val a = isoMillis(e.txt("created_at")) ?: continue
            val b = isoMillis(e.txt("updated_at")) ?: continue
            val dur = (b - a) / 1000
            if (dur < 0 || dur >= 86400L * 14) continue
            val parts = splitProjects(e)
            val each = dur / parts.size // 聚合消息无单项时长，均摊避免总时长虚高
            for (name in parts) {
                val s = byProj.getOrPut(name) { ProjStat() }
                s.sec += each
                s.items.add("${fmtDur(0, each * 1000)} · ${fmtTime(e.txt("created_at"))} → " +
                    "${fmtTime(e.txt("updated_at"))} · ${e.txt("title")}")
            }
        }
        val top = byProj.entries.sortedByDescending { it.value.sec }.take(10)
        val topCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt()); cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0xFFECEFF3.toInt())
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        if (top.isEmpty()) {
            topCard.addView(TextView(this).apply {
                text = "近 14 天暂无自动恢复故障"; textSize = 12f; setTextColor(cMuted)
                setPadding(0, dp(6), 0, dp(6))
            })
        } else {
            for ((idx, item) in top.withIndex()) {
                val (name, stat) = item
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(7), 0, dp(7))
                    setOnClickListener {
                        showStatDetail("项目故障时长 #${idx + 1}", name,
                            "累计 ${fmtDur(0, stat.sec * 1000)} · ${stat.items.size} 次",
                            stat.items.joinToString("\n"))
                    }
                }
                row.addView(TextView(this).apply {
                    text = "${idx + 1}"; textSize = 12f; setTextColor(cMuted)
                    setPadding(dp(6), 0, dp(8), 0)
                })
                row.addView(TextView(this).apply {
                    text = name
                    textSize = 13f; setTextColor(cTitle)
                    maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(this).apply {
                    text = fmtDur(0, stat.sec * 1000); textSize = 12f; setTextColor(0xFFFFA524.toInt())
                    paint.isFakeBoldText = true
                    setPadding(dp(8), 0, 0, 0)
                })
                topCard.addView(row)
            }
        }
        if (top.isNotEmpty()) topCard.setOnClickListener {
            showStatDetail("项目故障时长 Top10",
                "近 14 天累计最长的 ${top.size} 个项目",
                "聚合告警按项目分拆、时长均摊；同项目多次累加",
                top.joinToString("\n") { (name, stat) ->
                    "${fmtDur(0, stat.sec * 1000)} · $name（${stat.items.size} 次）" })
        }
        statsBox.addView(topCard)
    }

    /** ISO(UTC) 时间转本地「MM-dd HH:mm:ss」。 */
    private fun fmtTime(iso: String): String {
        if (iso.length < 19) return ""
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
            val d = sdf.parse(iso.substring(0, 19)) ?: return ""
            java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(d)
        } catch (_: Exception) { "" }
    }

    private fun isoMillis(iso: String): Long? {
        if (iso.length < 19) return null
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
            sdf.parse(iso.substring(0, 19))?.time
        } catch (_: Exception) { null }
    }

    /** 毫秒差转「4分33秒 / 2小时5分」。 */
    private fun fmtDur(a: Long, b: Long): String {
        val s = ((b - a) / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "${s}秒"
            s < 3600 -> "${s / 60}分${s % 60}秒"
            else -> "${s / 3600}小时${(s % 3600) / 60}分"
        }
    }

    /** 应答弹窗：与详情弹窗同构（名称标题 + 12sp 状态头 + 说明 + 圆角输入框），空白说明不关闭。 */
    private fun showAckDialog(key: String, title: String, source: String) {
        val (name, type) = splitEventTitle(title.ifBlank { "（无标题）" })
        val noteInput = EditText(this).apply {
            hint = "如：已重启服务、已联系值班"
            minLines = 2
            gravity = Gravity.TOP
        }
        cardInput(noteInput)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = listOf(type, "待确认").filter { it.isNotBlank() }.joinToString(" · ")
                textSize = 12f
                setTextColor(cMuted)
                setPadding(0, dp(8), 0, 0)
            })
            addView(TextView(this@MainActivity).apply {
                text = "确认后停止报警，并记录处理说明。"
                textSize = 14f
                setTextColor(cTitle)
                setPadding(0, dp(6), 0, 0)
            })
            addView(noteInput, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) })
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(name)
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("取消", null)
            .setPositiveButton("确认应答", null)
            .create()
        dlg.show()
        // 覆盖默认监听，说明为空时保留弹窗与已输入内容
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val note = noteInput.text.toString().trim()
            if (note.isBlank()) {
                Toast.makeText(this, "请填写说明", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dlg.dismiss()
            ackEvent(key, note, source)
        }
    }

    /** 发 ack（带说明）给前台服务，并本地即时移除该条、刷新角标与 widget。 */
    private fun ackEvent(key: String, note: String, source: String) {
        val i = Intent(this, NotifyService::class.java).apply {
            action = NotifyService.ACTION_ACK
            putExtra("key", key)
            putExtra("source", source)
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
            if (e.txt("key") != key) {
                keep.put(e)
                if (e.txt("severity") == "critical") critical++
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
