package com.stackv.ble

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 四步流程：连接设备 → 上传文件 → 传输到手表 → 安装应用。
 * 通过经典蓝牙 SPP 与蓝河手表通信。
 */
class MainActivity : Activity(), SppClient.Listener {

    private lateinit var api: SppClient
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("stackv_config", MODE_PRIVATE) }

    private lateinit var statusView: TextView
    private lateinit var connectBtn: Button
    private lateinit var connectState: TextView
    private lateinit var pickBtn: Button
    private lateinit var pickState: TextView
    private lateinit var fileView: TextView
    private lateinit var sendBtn: Button
    private lateinit var sendState: TextView
    private lateinit var urlView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var installBtn: Button
    private lateinit var installState: TextView
    private lateinit var installHint: TextView

    private var connected = false
    private var connectedName: String? = null
    private var connectedMac: String? = null
    private var phaseText = "未连接"
    private var businessReady = false

    private var fileBytes: ByteArray? = null
    private var fileName: String = ""
    private var fileMd5: String = ""
    private var appId: String = ""
    private var transferDone = false
    private var transferRunning = false
    private var installRunning = false
    private var httpServer: LocalHttpServer? = null

    private var scanList: List<SppClient.DeviceItem> = emptyList()
    private var scanDialog: AlertDialog? = null
    private var scanAdapter: ArrayAdapter<String>? = null
    private var pendingAfterPermission = false
    private var pendingAfterEnable = false

    private val logBuf = StringBuilder()
    private var logWriter: BufferedWriter? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val scanTimeout = Runnable {
        if (scanDialog != null) {
            api.stopScan()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        api = SppClient(this, prefs, this)
        initLogFile()
        setContentView(buildUi())
        updateUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        api.stopScan()
        api.disconnect()
        httpServer?.stop()
        try {
            logWriter?.close()
        } catch (_: Exception) {
        }
    }

    // ---------------- UI ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun color(hex: String): Int = Color.parseColor(hex)

    private fun roundedBg(fill: Int, stroke: Int = Color.TRANSPARENT, strokeDp: Int = 0, radiusDp: Int = 12): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0) setStroke(dp(strokeDp), stroke)
        }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = roundedBg(Color.WHITE, color("#E7E9EE"), 1, 14)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun makeState(): TextView = TextView(this).apply {
        textSize = 12f
        setTextColor(color("#8A909C"))
    }

    private fun makeButton(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        stateListAnimator = null
        setPadding(0, 0, 0, 0)
        setOnClickListener { onClick() }
    }

    private fun setButtonStyle(btn: Button, primary: Boolean, enabled: Boolean) {
        btn.isEnabled = enabled
        btn.alpha = if (enabled) 1f else 0.35f
        if (primary) {
            btn.background = roundedBg(color("#4B3FE3"), radiusDp = 10)
            btn.setTextColor(Color.WHITE)
        } else {
            btn.background = roundedBg(color("#ECEEF2"), radiusDp = 10)
            btn.setTextColor(color("#333844"))
        }
    }

    private fun stepCard(
        num: String,
        title: String,
        state: TextView,
        button: Button,
        extra: List<View> = emptyList()
    ): LinearLayout {
        val card = makeCard()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = num
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color("#4B3FE3"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        })
        header.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(color("#111318"))
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(8)
        })
        header.addView(state)
        card.addView(header)

        for (v in extra) {
            card.addView(v, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
        }

        card.addView(button, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(44)
        ).apply { topMargin = dp(10) })
        return card
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
            setBackgroundColor(color("#F4F5F7"))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "StackV"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(color("#111318"))
        })
        titleCol.addView(TextView(this).apply {
            text = "连接手表 · 传输文件 · 安装应用"
            textSize = 12f
            setTextColor(color("#7A808C"))
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(this).apply {
            text = "日志"
            textSize = 13f
            setTextColor(color("#4B3FE3"))
            setPadding(dp(12), dp(8), 0, dp(8))
            setOnClickListener { showLog() }
        })
        root.addView(header)

        statusView = TextView(this).apply {
            textSize = 13f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedBg(color("#ECEEF2"), radiusDp = 10)
        }
        root.addView(statusView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(12)
            bottomMargin = dp(12)
        })

        connectState = makeState()
        connectBtn = makeButton("扫描并连接") { onConnectClicked() }
        connectBtn.setOnLongClickListener {
            showManualConnect()
            true
        }
        root.addView(stepCard("1", "连接设备", connectState, connectBtn))

        pickState = makeState()
        fileView = TextView(this).apply {
            text = "未选择文件"
            textSize = 12f
            setTextColor(color("#5B616D"))
        }
        pickBtn = makeButton("上传文件") { pickFile() }
        root.addView(stepCard("2", "上传文件", pickState, pickBtn, listOf(fileView)))

        sendState = makeState()
        urlView = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextColor(color("#5B616D"))
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(color("#4B3FE3"))
        }
        progressText = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(color("#8A909C"))
        }
        sendBtn = makeButton("准备安装包") { prepareTransfer() }
        root.addView(stepCard("3", "传输到手表", sendState, sendBtn, listOf(urlView, progressBar, progressText)))

        installState = makeState().apply { text = "先完成传输" }
        installHint = TextView(this).apply {
            text = "安装由手表从手机下载安装包完成"
            textSize = 11f
            setTextColor(color("#9AA0AC"))
        }
        installBtn = makeButton("安装应用") { install() }
        root.addView(stepCard("4", "安装应用", installState, installBtn, listOf(installHint)))

        return ScrollView(this).apply { addView(root) }
    }

    private fun updateUi() {
        runOnUiThread {
            statusView.text = if (connected) "已连接 · ${connectedName ?: connectedMac} · $phaseText" else "未连接"
            statusView.background = roundedBg(if (connected) color("#E8F7EE") else color("#ECEEF2"), radiusDp = 10)
            statusView.setTextColor(if (connected) color("#147A46") else color("#5B616D"))

            if (connected) {
                connectBtn.text = "断开连接"
                setButtonStyle(connectBtn, primary = false, enabled = true)
            } else {
                connectBtn.text = "扫描并连接"
                setButtonStyle(connectBtn, primary = true, enabled = true)
            }
            connectState.text = phaseText
            connectState.setTextColor(if (connected) color("#147A46") else color("#8A909C"))

            val canPick = !transferRunning && !installRunning
            setButtonStyle(pickBtn, primary = false, enabled = canPick)
            pickState.text = if (fileBytes != null) "已选择" else "未选择"
            pickState.setTextColor(if (fileBytes != null) color("#147A46") else color("#8A909C"))

            setButtonStyle(sendBtn, primary = true, enabled = fileBytes != null && !transferRunning && !installRunning)
            sendState.text = when {
                fileBytes == null -> "请先选择文件"
                transferRunning -> "准备中…"
                transferDone -> "安装包服务就绪"
                else -> "点击启动本地 HTTP 服务"
            }
            sendState.setTextColor(if (transferDone) color("#147A46") else color("#8A909C"))

            val canInstall = connected && fileBytes != null && transferDone && !installRunning
            setButtonStyle(installBtn, primary = true, enabled = canInstall)
            if (!installRunning && !businessReady && installState.text != "安装失败") {
                // 保持提示，但可由按钮触发
            }
        }
    }

    // ---------------- 步骤 1：连接设备 ----------------

    private fun onConnectClicked() {
        if (connected || connectedName != null) {
            api.disconnect()
        } else {
            startConnectFlow()
        }
    }

    private fun requiredPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPerms(): Boolean = requiredPerms().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun startConnectFlow() {
        if (!hasPerms()) {
            pendingAfterPermission = true
            requestPermissions(requiredPerms(), REQ_PERM)
            return
        }
        val a = BluetoothAdapter.getDefaultAdapter()
        if (a == null) {
            toast("本机没有蓝牙适配器")
            return
        }
        if (!a.isEnabled) {
            pendingAfterEnable = true
            try {
                startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE)
            } catch (e: Exception) {
                toast("无法请求打开蓝牙：${e.message}")
            }
            return
        }
        // 先展示已配对设备，同时开始扫描
        scanList = api.bondedDevices()
        openDevicePicker()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERM) return
        val granted = grantResults.isNotEmpty() &&
                grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (granted) {
            if (pendingAfterPermission) {
                pendingAfterPermission = false
                startConnectFlow()
            }
        } else {
            pendingAfterPermission = false
            toast("需要蓝牙权限才能连接手表")
        }
    }

    private fun openDevicePicker() {
        scanAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
        val dialog = AlertDialog.Builder(this)
            .setTitle("选择手表（长按可手动输入 MAC）")
            .setAdapter(scanAdapter) { _, which ->
                val r = scanList.getOrNull(which) ?: return@setAdapter
                api.stopScan()
                scanDialog?.dismiss()
                api.connect(r.mac)
            }
            .setNegativeButton("取消") { d, _ ->
                api.stopScan()
                d.dismiss()
            }
            .setNeutralButton("重新扫描", null)
            .setOnDismissListener {
                main.removeCallbacks(scanTimeout)
                api.stopScan()
                scanDialog = null
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { restartScan() }
            dialog.listView?.setOnLongClickListener {
                showManualConnect()
                true
            }
        }
        scanDialog = dialog
        dialog.show()
        renderScanDevices(scanList)
        restartScan()
    }

    private fun restartScan() {
        scanList = api.bondedDevices()
        renderScanDevices(scanList)
        scanDialog?.setTitle("选择手表（搜索中…）")
        main.removeCallbacks(scanTimeout)
        api.startScan()
        main.postDelayed(scanTimeout, 12000)
    }

    private fun renderScanDevices(list: List<SppClient.DeviceItem>) {
        scanAdapter?.let { ad ->
            ad.clear()
            ad.addAll(list.map { d ->
                val tag = if (d.bonded) "已配对" else (d.rssi?.let { "$it dBm" } ?: "未配对")
                "${d.name}    $tag    ${d.mac}"
            })
            ad.notifyDataSetChanged()
        }
        if (list.isNotEmpty()) scanDialog?.setTitle("选择手表（${list.size}）")
    }

    private fun showManualConnect() {
        val edit = EditText(this).apply {
            hint = "AA:BB:CC:DD:EE:FF"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
            setText(prefs.getString("last_mac", "") ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("手动输入手表 MAC")
            .setView(edit)
            .setPositiveButton("连接") { _, _ ->
                val mac = edit.text.toString().trim().uppercase(Locale.US)
                if (mac.matches(Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$"))) {
                    prefs.edit().putString("last_mac", mac).apply()
                    api.stopScan()
                    scanDialog?.dismiss()
                    api.connect(mac)
                } else {
                    toast("MAC 格式不正确")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- SppClient 回调 ----------------

    override fun onScanDevices(list: List<SppClient.DeviceItem>) {
        scanList = list
        runOnUiThread { renderScanDevices(list) }
    }

    override fun onLog(msg: String) {
        appendLog(msg)
    }

    override fun onConnectionChanged(connected: Boolean, name: String?, mac: String?) {
        this.connected = connected
        if (connected) {
            connectedName = name
            connectedMac = mac
        } else {
            connectedName = null
            connectedMac = null
            businessReady = false
        }
        updateUi()
    }

    override fun onPhaseChanged(phase: String) {
        phaseText = phase
        updateUi()
    }

    override fun onBusinessReady(ready: Boolean, summary: String) {
        businessReady = ready
        main.post {
            installState.text = if (ready) "可以安装" else summary
            installState.setTextColor(if (ready) color("#147A46") else color("#C0392B"))
            updateUi()
        }
    }

    override fun onInstallAccepted(code: Int, raw: String) {
        main.post {
            installRunning = false
            if (code == 0) {
                installState.text = "手表已接受安装请求"
                installState.setTextColor(color("#147A46"))
                progressBar.progress = 5
                progressText.text = "等待手表下载安装包…"
            } else {
                installState.text = "安装被拒绝 (code=$code)"
                installState.setTextColor(color("#C0392B"))
            }
            updateUi()
        }
    }

    override fun onInstallProgress(cid: Int, text: String) {
        appendLog(text)
        main.post {
            progressText.text = text
            if (cid == 132) progressBar.progress = (progressBar.progress.coerceAtLeast(5))
        }
    }

    // ---------------- 步骤 2：上传文件 ----------------

    private fun pickFile() {
        if (transferRunning || installRunning) {
            toast("正在处理，请稍候")
            return
        }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, REQ_FILE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ENABLE) {
            if (pendingAfterEnable) {
                pendingAfterEnable = false
                if (BluetoothAdapter.getDefaultAdapter()?.isEnabled == true) startConnectFlow()
            }
            return
        }
        if (requestCode != REQ_FILE || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            fileBytes = bytes
            fileName = queryName(uri)
            fileMd5 = SppClient.md5Hex(bytes)
            appId = fileName.removeSuffix(".rpk").removeSuffix(".RPK")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifEmpty { "app" }
            transferDone = false
            progressBar.progress = 0
            progressText.text = ""
            urlView.text = ""
            installState.text = "先完成传输"
            installState.setTextColor(color("#8A909C"))
            fileView.text = "$fileName  ·  ${formatSize(bytes.size)}  ·  md5=$fileMd5\nappId=$appId"
            appendLog("已选择文件：$fileName (${bytes.size} B) md5=$fileMd5 appId=$appId")
            updateUi()
        } catch (e: Exception) {
            toast("读取文件失败：${e.message}")
        }
    }

    private fun queryName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "file.rpk"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) name = c.getString(i)
            }
        } catch (_: Exception) {
        }
        return name
    }

    // ---------------- 步骤 3：准备 HTTP 服务 ----------------

    private fun prepareTransfer() {
        val data = fileBytes
        if (data == null) {
            toast("请先选择文件")
            return
        }
        if (transferRunning) return
        transferRunning = true
        updateUi()
        Thread {
            try {
                httpServer?.stop()
                val srv = LocalHttpServer(data, fileName) { msg -> appendLog(msg) }
                val port = srv.start()
                httpServer = srv
                val ip = LocalHttpServer.lanIp()
                val encoded = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
                val url = if (ip != null) "http://$ip:$port/$encoded" else "http://127.0.0.1:$port/$encoded"
                main.post {
                    transferRunning = false
                    transferDone = true
                    urlView.text = url
                    progressBar.progress = 0
                    progressText.text = if (ip != null) "本地服务已启动，等待手表下载" else "未检测到局域网 IP，请连接 Wi-Fi"
                    installState.text = if (businessReady) "可以安装" else "等待握手完成"
                    installState.setTextColor(if (businessReady) color("#147A46") else color("#8A909C"))
                    appendLog("本地 HTTP 服务: $url")
                    updateUi()
                }
            } catch (e: Exception) {
                main.post {
                    transferRunning = false
                    transferDone = false
                    progressText.text = "启动失败: ${e.message}"
                    updateUi()
                }
            }
        }.start()
    }

    // ---------------- 步骤 4：安装 ----------------

    private fun install() {
        if (!connected) {
            toast("请先连接手表")
            return
        }
        val data = fileBytes
        if (data == null || !transferDone) {
            toast("请先准备安装包")
            return
        }
        if (installRunning) return
        val url = urlView.text.toString().trim()
        if (!url.startsWith("http")) {
            toast("安装包地址无效，请重新准备传输")
            return
        }
        installRunning = true
        installState.text = "发送安装请求…"
        installState.setTextColor(color("#8A909C"))
        updateUi()
        api.sendInstallRequest(appId, fileName, data.size, url, fileMd5, "")
        Thread {
            api.awaitInstallAccepted(12000)
        }.start()
    }

    // ---------------- 日志 ----------------

    private fun initLogFile() {
        try {
            val dir = getExternalFilesDir(null) ?: filesDir
            val f = File(dir, "stackv-${System.currentTimeMillis()}.log")
            logWriter = BufferedWriter(FileWriter(f, true))
        } catch (_: Exception) {
        }
    }

    private fun appendLog(msg: String) {
        val line = "${timeFmt.format(Date())}  $msg"
        logBuf.append(line).append('\n')
        if (logBuf.length > 60000) logBuf.delete(0, logBuf.length - 45000)
        try {
            logWriter?.run {
                write(line)
                newLine()
                flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun showLog() {
        val tv = TextView(this).apply {
            text = if (logBuf.isEmpty()) "暂无日志" else logBuf.toString()
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("日志")
            .setView(scroll)
            .setPositiveButton("复制") { _, _ ->
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("StackV log", logBuf.toString()))
                    toast("日志已复制")
                } catch (_: Exception) {
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun formatSize(bytes: Int): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        appendLog(msg)
    }

    companion object {
        private const val REQ_PERM = 1
        private const val REQ_FILE = 2
        private const val REQ_ENABLE = 3
    }
}
