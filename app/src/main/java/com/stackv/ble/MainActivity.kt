package com.stackv.ble

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanResult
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 极简四步：连接设备 → 上传文件 → 传输到手表 → 安装应用。
 * 写入特征与安装指令自动选择，长按「安装应用」可手动覆盖。
 */
class MainActivity : Activity(), BleProbe.Listener {

    private lateinit var probe: BleProbe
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
    private lateinit var progressBar: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var installBtn: Button
    private lateinit var installState: TextView

    private var connectedName: String? = null
    private var chars: List<CharInfo> = emptyList()
    private var writeInfo: CharInfo? = null
    private var fileBytes: ByteArray? = null
    private var fileName: String = ""
    private var transferDone = false
    private var transferRunning = false
    private var installSending = false

    private var scanList: List<ScanResult> = emptyList()
    private var scanDialog: AlertDialog? = null
    private var scanAdapter: ArrayAdapter<String>? = null
    private var pendingAfterPermission = false
    private var pendingAfterEnable = false

    private val subQueue = ArrayList<CharInfo>()
    private var subRunning = false

    private val logBuf = StringBuilder()
    private var logWriter: BufferedWriter? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val scanTimeout = Runnable {
        if (scanDialog != null) {
            probe.stopScan()
            if (scanList.isEmpty()) scanDialog?.setTitle("未发现设备，可点「重新扫描」")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        probe = BleProbe(this)
        probe.listener = this
        initLogFile()
        setContentView(buildUi())
        updateUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        probe.close()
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
        sendBtn = makeButton("传输到手表") { sendFile() }
        root.addView(stepCard("3", "传输到手表", sendState, sendBtn, listOf(progressBar, progressText)))

        installState = makeState().apply { text = "先完成传输" }
        val installHint = TextView(this).apply {
            text = "长按下方按钮可设置安装指令与特征"
            textSize = 11f
            setTextColor(color("#9AA0AC"))
        }
        installBtn = makeButton("安装应用") { install() }
        installBtn.setOnLongClickListener {
            showAdvanced()
            true
        }
        root.addView(stepCard("4", "安装应用", installState, installBtn, listOf(installHint)))

        return ScrollView(this).apply { addView(root) }
    }

    private fun updateUi() {
        val connected = probe.isConnected && connectedName != null
        statusView.text = if (connected) "已连接 · $connectedName" else "未连接"
        statusView.background = roundedBg(if (connected) color("#E8F7EE") else color("#ECEEF2"), radiusDp = 10)
        statusView.setTextColor(if (connected) color("#147A46") else color("#5B616D"))

        if (connected) {
            connectBtn.text = "断开连接"
            setButtonStyle(connectBtn, primary = false, enabled = true)
        } else {
            connectBtn.text = "扫描并连接"
            setButtonStyle(connectBtn, primary = true, enabled = true)
        }
        connectState.text = if (connected) "已连接" else "未连接"
        connectState.setTextColor(if (connected) color("#147A46") else color("#8A909C"))

        val canPick = !transferRunning && !installSending
        setButtonStyle(pickBtn, primary = false, enabled = canPick)
        pickState.text = if (fileBytes != null) "已选择" else "未选择"
        pickState.setTextColor(if (fileBytes != null) color("#147A46") else color("#8A909C"))

        val canSend = connected && writeInfo != null && fileBytes != null && !transferRunning && !installSending
        setButtonStyle(sendBtn, primary = true, enabled = canSend)
        sendState.text = when {
            !connected -> "请先连接手表"
            writeInfo == null -> "未找到可写特征"
            fileBytes == null -> "请先选择文件"
            transferRunning -> "传输中…"
            transferDone -> "传输完成"
            else -> "MTU ${probe.mtu} · 分片 ${(probe.mtu - 3).coerceAtLeast(20)}B"
        }
        sendState.setTextColor(if (transferDone) color("#147A46") else color("#8A909C"))

        setButtonStyle(
            installBtn,
            primary = true,
            enabled = connected && transferDone && !transferRunning && !installSending
        )
    }

    // ---------------- 步骤 1：连接设备 ----------------

    private fun onConnectClicked() {
        if (probe.isConnected || connectedName != null) {
            probe.disconnect()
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
        val a = probe.adapter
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
        scanList = emptyList()
        scanAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
        val dialog = AlertDialog.Builder(this)
            .setTitle("选择手表")
            .setAdapter(scanAdapter) { _, which ->
                val r = scanList.getOrNull(which) ?: return@setAdapter
                probe.stopScan()
                scanDialog?.dismiss()
                probe.connect(r.device)
            }
            .setNegativeButton("取消") { d, _ ->
                probe.stopScan()
                d.dismiss()
            }
            .setNeutralButton("重新扫描", null)
            .setOnDismissListener {
                main.removeCallbacks(scanTimeout)
                probe.stopScan()
                scanDialog = null
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { restartScan() }
        }
        scanDialog = dialog
        dialog.show()
        restartScan()
    }

    private fun restartScan() {
        scanList = emptyList()
        scanAdapter?.clear()
        scanAdapter?.notifyDataSetChanged()
        scanDialog?.setTitle("选择手表（搜索中…）")
        main.removeCallbacks(scanTimeout)
        probe.startScan("")
        main.postDelayed(scanTimeout, 12000)
    }

    private fun displayName(r: ScanResult): String =
        r.scanRecord?.deviceName
            ?: runCatching { r.device.name }.getOrNull()
            ?: "未知设备"

    private fun isWatchLike(name: String): Boolean {
        val n = name.uppercase(Locale.US)
        return n.contains("WATCH") || n.contains("IQOO") || n.contains("VIVO") ||
                n.contains("BLUE") || n.contains("GT")
    }

    override fun onScanResults(list: List<ScanResult>) {
        if (scanDialog == null) return
        val sorted = list.sortedWith(
            compareBy<ScanResult> { if (isWatchLike(displayName(it))) 0 else 1 }
                .thenByDescending { it.rssi }
        )
        scanList = sorted
        scanAdapter?.let { ad ->
            ad.clear()
            ad.addAll(sorted.map { r ->
                "${displayName(r)}    ${r.rssi} dBm    ${r.device.address}"
            })
            ad.notifyDataSetChanged()
        }
        if (sorted.isNotEmpty()) {
            scanDialog?.setTitle("选择手表（${sorted.size}）")
        }
    }

    // ---------------- BleProbe 回调 ----------------

    override fun onConnected(name: String?, address: String) {
        connectedName = name ?: address
        transferDone = false
        transferRunning = false
        installSending = false
        progressBar.progress = 0
        progressText.text = ""
        installState.text = "先完成传输"
        installState.setTextColor(color("#8A909C"))
        updateUi()
    }

    override fun onDisconnected() {
        connectedName = null
        chars = emptyList()
        writeInfo = null
        transferDone = false
        transferRunning = false
        installSending = false
        subQueue.clear()
        progressBar.progress = 0
        progressText.text = ""
        installState.text = "先完成传输"
        installState.setTextColor(color("#8A909C"))
        updateUi()
    }

    override fun onServices(list: List<CharInfo>) {
        chars = list
        writeInfo = resolveWriteInfo(list)
        subQueue.clear()
        subQueue.addAll(list.filter { it.canNotify })
        subRunning = false
        subscribeNext()
        if (writeInfo == null) {
            toast("没有找到可写特征")
        }
        updateUi()
    }

    override fun onMtuChanged(mtu: Int) {
        updateUi()
    }

    private fun resolveWriteInfo(list: List<CharInfo>): CharInfo? {
        val candidates = list.filter { it.canWrite }
        if (candidates.isEmpty()) return null
        val preferred = prefs.getString(KEY_WRITE_UUID, "").orEmpty().trim()
        if (preferred.isNotEmpty()) {
            candidates.firstOrNull { it.uuid.toString().equals(preferred, ignoreCase = true) }
                ?.let { return it }
        }
        return candidates.sortedWith(
            compareBy<CharInfo> { if (isSigBase(it.serviceUuid)) 1 else 0 }
                .thenBy { if (it.preferResponse) 0 else 1 }
                .thenBy { if (it.canNotify) 0 else 1 }
        ).firstOrNull()
    }

    private fun isSigBase(uuid: UUID): Boolean =
        uuid.toString().lowercase(Locale.US).endsWith("-0000-1000-8000-00805f9b34fb")

    private fun subscribeNext() {
        if (subRunning || subQueue.isEmpty()) return
        val info = subQueue.removeAt(0)
        subRunning = true
        probe.enableNotify(info)
        main.postDelayed({
            subRunning = false
            subscribeNext()
        }, 250)
    }

    // ---------------- 步骤 2：上传文件 ----------------

    private fun pickFile() {
        if (transferRunning || installSending) {
            toast("正在传输，请稍候")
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
                if (probe.adapter?.isEnabled == true) openDevicePicker()
            }
            return
        }
        if (requestCode != REQ_FILE || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            fileBytes = bytes
            fileName = queryName(uri)
            transferDone = false
            progressBar.progress = 0
            progressText.text = ""
            installState.text = "先完成传输"
            installState.setTextColor(color("#8A909C"))
            fileView.text = "$fileName  ·  ${formatSize(bytes.size)}"
            appendLog("已选择文件：$fileName (${bytes.size} B)")
            updateUi()
        } catch (e: Exception) {
            toast("读取文件失败：${e.message}")
        }
    }

    private fun queryName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "file"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) name = c.getString(i)
            }
        } catch (_: Exception) {
        }
        return name
    }

    // ---------------- 步骤 3：传输到手表 ----------------

    private fun sendFile() {
        val info = writeInfo
        val data = fileBytes
        if (!probe.isConnected) {
            toast("请先连接手表")
            return
        }
        if (info == null) {
            toast("没有可写特征")
            return
        }
        if (data == null) {
            toast("请先选择文件")
            return
        }
        if (transferRunning || installSending) return

        transferRunning = true
        transferDone = false
        progressBar.progress = 0
        progressText.text = "准备传输…"
        installState.text = "先完成传输"
        installState.setTextColor(color("#8A909C"))
        updateUi()

        val chunk = (probe.mtu - 3).coerceAtLeast(20)
        val started = probe.send(info.characteristic, data, chunk, info.preferResponse, 15L)
        if (!started) {
            transferRunning = false
            progressText.text = "发送失败"
            updateUi()
        }
    }

    override fun onWriteProgress(sent: Int, total: Int, done: Boolean, ok: Boolean, note: String) {
        if (installSending) {
            if (!done) return
            installSending = false
            if (ok) {
                installState.text = "安装指令已发送"
                installState.setTextColor(color("#147A46"))
            } else {
                installState.text = "安装失败：$note"
                installState.setTextColor(color("#C0392B"))
            }
            updateUi()
            return
        }
        if (!transferRunning) return

        val pct = if (total > 0) (sent * 100L / total).toInt().coerceIn(0, 100) else 0
        progressBar.progress = pct
        if (done) {
            transferRunning = false
            if (ok) {
                transferDone = true
                progressText.text = "传输完成 · ${formatSize(total)}"
                installState.text = "可以安装"
                installState.setTextColor(color("#147A46"))
            } else {
                transferDone = false
                progressText.text = "传输失败：$note"
                progressText.setTextColor(color("#C0392B"))
            }
            updateUi()
        } else {
            progressText.setTextColor(color("#8A909C"))
            progressText.text = "传输中 $pct%  ${formatSize(sent)} / ${formatSize(total)}"
        }
    }

    // ---------------- 步骤 4：安装应用 ----------------

    private fun install() {
        if (!probe.isConnected) {
            toast("请先连接手表")
            return
        }
        val info = resolveInstallInfo()
        if (info == null) {
            installState.text = "未找到安装特征"
            return
        }
        val hex = prefs.getString(KEY_INSTALL_HEX, DEFAULT_INSTALL_HEX) ?: DEFAULT_INSTALL_HEX
        val cmd = Hex.parse(hex)
        if (cmd == null) {
            installState.text = "安装指令 HEX 格式错误"
            installState.setTextColor(color("#C0392B"))
            return
        }
        if (cmd.isEmpty()) {
            installState.text = "无安装指令，等待手表自动安装"
            return
        }
        if (transferRunning || installSending) return

        installSending = true
        installState.text = "安装指令发送中…"
        installState.setTextColor(color("#8A909C"))
        updateUi()
        val ok = probe.send(info.characteristic, cmd, cmd.size, info.preferResponse, 0L)
        if (!ok) {
            installSending = false
            installState.text = "发送失败：链路忙"
            installState.setTextColor(color("#C0392B"))
            updateUi()
        }
    }

    private fun resolveInstallInfo(): CharInfo? {
        val preferred = prefs.getString(KEY_INSTALL_UUID, "").orEmpty().trim()
        if (preferred.isNotEmpty()) {
            chars.firstOrNull { it.uuid.toString().equals(preferred, ignoreCase = true) }
                ?.let { return it }
        }
        return writeInfo
    }

    private fun showAdvanced() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        fun field(label: String, hint: String, key: String, def: String): EditText {
            container.addView(TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(color("#666C78"))
                setPadding(0, dp(10), 0, dp(2))
            })
            val e = EditText(this).apply {
                this.hint = hint
                setText(prefs.getString(key, def) ?: def)
                textSize = 13f
                setSingleLine(true)
            }
            container.addView(e)
            return e
        }
        val writeField = field("写入特征 UUID", "留空自动选择", KEY_WRITE_UUID, "")
        val installHexField = field("安装指令 HEX", "默认 01", KEY_INSTALL_HEX, DEFAULT_INSTALL_HEX)
        val installCharField = field("安装特征 UUID", "留空同写入特征", KEY_INSTALL_UUID, "")

        AlertDialog.Builder(this)
            .setTitle("高级设置")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit()
                    .putString(KEY_WRITE_UUID, writeField.text.toString().trim())
                    .putString(KEY_INSTALL_HEX, installHexField.text.toString().trim().ifEmpty { DEFAULT_INSTALL_HEX })
                    .putString(KEY_INSTALL_UUID, installCharField.text.toString().trim())
                    .apply()
                if (chars.isNotEmpty()) writeInfo = resolveWriteInfo(chars)
                updateUi()
                toast("已保存")
            }
            .setNegativeButton("取消", null)
            .show()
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
        if (logBuf.length > 40000) logBuf.delete(0, logBuf.length - 30000)
        try {
            logWriter?.run {
                write(line)
                newLine()
                flush()
            }
        } catch (_: Exception) {
        }
    }

    override fun log(msg: String) {
        appendLog(msg)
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
        private const val KEY_WRITE_UUID = "write_uuid"
        private const val KEY_INSTALL_HEX = "install_hex"
        private const val KEY_INSTALL_UUID = "install_uuid"
        private const val DEFAULT_INSTALL_HEX = "01"
    }
}
