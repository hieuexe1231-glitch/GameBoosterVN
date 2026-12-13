package com.boostvn.gamebooster

import android.Manifest
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.boostvn.gamebooster.databinding.ActivityMainBinding
import rikka.shizuku.Shizuku
import java.io.File
import kotlin.math.roundToInt

/**
 * GHI CHÚ QUAN TRỌNG:
 * - Android hiện đại tự quản lý RAM rất tốt, ứng dụng KHÔNG có quyền "tăng RAM vật lý"
 *   hay "làm mát CPU vật lý". Mọi nút trong app làm việc THẬT trong giới hạn hệ điều
 *   hành cho phép.
 * - App hoạt động đầy đủ trên MỌI máy (không cần Shizuku): tối ưu bất kỳ game nào đã
 *   cài, đo nhiệt độ pin thật, chế độ Tự động thích ứng theo RAM/nhiệt độ.
 * - Nếu có Shizuku (người dùng tự cài & bật), app nâng cấp thêm: force-stop app khác
 *   thật sự, đọc nhiệt độ CPU chính xác hơn, bật/tắt Wifi-Data trực tiếp, và tự động
 *   dọn dẹp định kỳ trong lúc chơi lâu để máy ổn định hơn.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())

    private val FREE_FIRE_PACKAGE = "com.dts.freefireth"
    private val LIEN_QUAN_PACKAGE = "com.garena.game.kgvn"

    private val REQUEST_CODE_STORAGE = 1001
    private val REQUEST_CODE_NOTIF = 1002

    // Ghi nhớ game đang được tối ưu/theo dõi gần nhất - dùng để HUD (kể cả chế độ ẩn)
    // biết cần bảo vệ app nào khi người dùng bấm "Bật HUD nổi" thủ công sau đó.
    private var activeGamePackage: String? = null


    enum class PerfMode(val label: String) {
        TIET_KIEM("Tiết kiệm"), CAN_BANG("Cân bằng"), CUC_MANH("Cực mạnh"), TU_DONG("Tự động")
    }
    private var currentPerfMode = PerfMode.TU_DONG

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == ShizukuHelper.REQUEST_CODE) {
            runOnUiThread {
                updateShizukuButtonLabel()
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                Toast.makeText(
                    this,
                    if (granted) "Đã cấp quyền Shizuku ⚡" else "Bạn đã từ chối quyền Shizuku",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // Giảm tần suất lấy mẫu cho biểu đồ RAM ở màn hình chính (2s -> 6s): đây chỉ là hiển
    // thị tham khảo trước khi vào game, không phải hành động tối ưu, nên không cần lấy
    // mẫu dày - đỡ tốn CPU/pin một cách không cần thiết, đúng hướng "ưu tiên tối ưu thật,
    // giảm bớt đo đạc".
    private val chartSamplerRunnable = object : Runnable {
        override fun run() {
            sampleRamForChart()
            mainHandler.postDelayed(this, 6000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            binding = ActivityMainBinding.inflate(layoutInflater)
            setContentView(binding.root)

            try {
                Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            } catch (_: Throwable) { }

            // Recovery chạy nền — không chặn UI / không crash nếu Shizuku lỗi
            Thread {
                runCatching { GameOptimizationEngine.recoverInterruptedSession(applicationContext) }
            }.start()

            try { refreshSystemInfo() } catch (_: Throwable) { }
            setupClickListenersSafely()
            // Vivo Y21 / máy yếu: mặc định Cân bằng (tránh Cực mạnh → nóng → lag/văng)
            val defaultMode = if (DeviceProfileHelper.isVivoY21() ||
                DeviceProfileHelper.detectTier(this) == DeviceProfileHelper.Tier.WEAK
            ) PerfMode.CAN_BANG else PerfMode.TU_DONG
            setPerfMode(defaultMode)
            showTab(TabId.OVERVIEW)
        } catch (e: Exception) {
            Toast.makeText(this, "Lỗi khởi động: ${e.javaClass.simpleName}: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        } catch (e: Throwable) { }
    }

    private fun setupClickListenersSafely() {
        binding.btnClearCache.setOnClickListener { clearOwnCache(showToast = true) }
        binding.btnKillBackground.setOnClickListener { killBackgroundApps(excludePackage = null, showUi = true) }
        binding.btnScanJunk.setOnClickListener { scanAndCleanJunk() }
        binding.btnRestoreSystem.setOnClickListener { restoreSystemSettings() }
        binding.btnDailySmooth.setOnClickListener { toggleDailySmooth() }
        setupDailySmoothSwitches()
        refreshDailySmoothUi()
        binding.btnAutoBoost.setOnClickListener { toggleAutoBoost() }
        refreshAutoBoostUi()
        binding.btnGrantPermissions.setOnClickListener { requestNeededPermissions() }
        binding.btnPerfTips.setOnClickListener { openPerfTips() }
        binding.btnWifiPanel.setOnClickListener { openQuickInternetPanel() }
        binding.btnShizuku.setOnClickListener { onShizukuButtonClick() }
        binding.btnToggleWifi.setOnClickListener { toggleWifiViaShizuku() }
        binding.btnToggleData.setOnClickListener { toggleDataViaShizuku() }

        binding.btnModeSave.setOnClickListener { setPerfMode(PerfMode.TIET_KIEM) }
        binding.btnModeBalance.setOnClickListener { setPerfMode(PerfMode.CAN_BANG) }
        binding.btnModeExtreme.setOnClickListener { setPerfMode(PerfMode.CUC_MANH) }
        binding.btnModeAuto.setOnClickListener { setPerfMode(PerfMode.TU_DONG) }

        binding.btnDownscaleOff.setOnClickListener { setDownscale("off") }
        binding.btnDownscale55.setOnClickListener { setDownscale("0.55") }
        binding.btnDownscale65.setOnClickListener { setDownscale("0.65") }
        binding.btnDownscale75.setOnClickListener { setDownscale("0.75") }
        binding.btnDownscale85.setOnClickListener { setDownscale("0.85") }
        refreshDownscaleUi()

        binding.btnHud.setOnClickListener { toggleHud() }
        binding.btnDnd.setOnClickListener { toggleDnd() }
        binding.btnPing.setOnClickListener { measureAndShowPing() }

        binding.tabBtnOverview.setOnClickListener { showTab(TabId.OVERVIEW) }
        binding.tabBtnGame.setOnClickListener { showTab(TabId.GAME) }
        binding.tabBtnSystem.setOnClickListener { showTab(TabId.SYSTEM) }
        binding.tabBtnCleanup.setOnClickListener { showTab(TabId.CLEANUP) }
    }

    // ---------- THANH TAB DƯỚI CÙNG ----------

    private enum class TabId { OVERVIEW, GAME, SYSTEM, CLEANUP }
    private var currentTab = TabId.OVERVIEW

    private fun showTab(tab: TabId) {
        currentTab = tab
        binding.tabContentOverview.visibility = if (tab == TabId.OVERVIEW) android.view.View.VISIBLE else android.view.View.GONE
        binding.tabContentGame.visibility = if (tab == TabId.GAME) android.view.View.VISIBLE else android.view.View.GONE
        binding.tabContentSystem.visibility = if (tab == TabId.SYSTEM) android.view.View.VISIBLE else android.view.View.GONE
        binding.tabContentCleanup.visibility = if (tab == TabId.CLEANUP) android.view.View.VISIBLE else android.view.View.GONE

        val selectedBg = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.btn_mode_selected)
        val pairs = listOf(
            Triple(binding.tabBtnOverview, binding.tabLabelOverview, tab == TabId.OVERVIEW),
            Triple(binding.tabBtnGame, binding.tabLabelGame, tab == TabId.GAME),
            Triple(binding.tabBtnSystem, binding.tabLabelSystem, tab == TabId.SYSTEM),
            Triple(binding.tabBtnCleanup, binding.tabLabelCleanup, tab == TabId.CLEANUP)
        )
        pairs.forEach { (container, label, selected) ->
            container.background = if (selected) selectedBg else null
            label.setTextColor(ContextCompat.getColor(this, if (selected) R.color.text_primary else R.color.text_secondary))
        }

        // Vào tab Game -> quét lại danh sách game thật đã cài (rẻ, nhanh, không cần cache
        // phức tạp - máy người dùng hiếm khi cài/gỡ game liên tục giữa các lần bấm tab).
        if (tab == TabId.GAME) populateDetectedGames()
    }

    // ---------- TỰ PHÁT HIỆN GAME ĐÃ CÀI ----------

    // Việc quét game chạy ở luồng IO (GameLibraryScanner) - trước đây quét ngay trên luồng UI
    // nên máy cài nhiều app có thể khựng khi chuyển sang tab Game.
    private var gamesScanJob: kotlinx.coroutines.Job? = null

    private fun populateDetectedGames() {
        gamesScanJob?.cancel()
        gamesScanJob = lifecycleScope.launch {
            val games = GameLibraryScanner.scanInstalledGames(this@MainActivity)
            if (isFinishing || isDestroyed) return@launch
            renderDetectedGames(games)
        }
    }

    private fun renderDetectedGames(games: List<GameLibraryScanner.InstalledGame>) {
        val container = binding.detectedGamesContainer
        container.removeAllViews()
        binding.tvGamesCount.text = "${games.size} game"
        binding.tvNoGamesFound.visibility = if (games.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        val density = resources.displayMetrics.density

        games.forEach { game ->
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = (10 * density).toInt()
                layoutParams = lp
                background = androidx.core.content.ContextCompat.getDrawable(this@MainActivity, R.drawable.btn_secondary_redmagic)
            }

            val icon = android.widget.ImageView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams((40 * density).toInt(), (40 * density).toInt()).also {
                    it.marginEnd = (12 * density).toInt()
                }
                setImageDrawable(game.icon)
            }

            val label = android.widget.TextView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = game.appName
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 14f
            }

            val boostBtn = android.widget.Button(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, (40 * density).toInt()
                )
                text = "BOOST"
                isAllCaps = false
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                background = androidx.core.content.ContextCompat.getDrawable(this@MainActivity, R.drawable.btn_primary_redmagic)
                setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
                setOnClickListener { startGameMode(game.packageName, game.appName) }
            }

            row.addView(icon)
            row.addView(label)
            row.addView(boostBtn)
            container.addView(row)
        }
    }

    /** SỬA THÊM (tích luỹ theo NGÀY): bộ nhớ trong đầy dần lên mỗi ngày (ảnh, cache, file
     * tải về...) là hiện tượng THẬT của Android/Linux - khi dung lượng trống xuống quá
     * thấp, tốc độ đọc/ghi file TOÀN MÁY chậm hẳn đi (không riêng gì lúc chơi game), góp
     * phần vào đúng kiểu "mấy ngày đầu mượt, sau đó lag dần" mà không liên quan gì tới AI
     * hay cấu hình tối ưu. App đã có "Dọn cache sâu" nhưng trước đây chỉ chạy khi tự bấm -
     * giờ chủ động nhắc khi phát hiện bộ nhớ trống xuống dưới 10%, tối đa 1 lần/ngày để
     * không làm phiền. */
    private fun checkLowStorageAndSuggest() {
        try {
            val prefs = getSharedPreferences("booster_health_state", MODE_PRIVATE)
            val lastShown = prefs.getLong("last_low_storage_nudge", 0L)
            if (System.currentTimeMillis() - lastShown < 24 * 60 * 60 * 1000L) return

            val stat = android.os.StatFs(filesDir.path)
            val totalBytes = stat.totalBytes
            if (totalBytes <= 0) return
            val freePercent = (stat.availableBytes.toDouble() / totalBytes * 100.0)
            if (freePercent >= 10.0) return

            prefs.edit().putLong("last_low_storage_nudge", System.currentTimeMillis()).apply()
            Toast.makeText(
                this,
                "Bộ nhớ máy chỉ còn ${"%.0f".format(freePercent)}% trống - dễ làm máy chậm dần. Thử \"Dọn cache\" để giải phóng thêm.",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Throwable) { }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemInfo()
        mainHandler.post(chartSamplerRunnable)
        updateDndButtonLabel()
        updateHudButtonLabel()
        updateShizukuButtonLabel()
        checkHealthAndWarnIfRegressed()
        checkLowStorageAndSuggest()
    }

    /** "Lúc đầu mượt, về sau lag lại như cũ" - xem HealthCheckHelper. Kiểm tra mỗi lần mở
     * app: nếu Shizuku hoặc quyền bỏ qua tối ưu hoá pin TỪNG hoạt động tốt mà giờ không còn,
     * báo NGAY bằng dialog rõ ràng (không chỉ dòng log dễ bị bỏ qua) kèm nút bấm sửa trực
     * tiếp - để người dùng biết chính xác lý do, không tưởng nhầm là "app/AI dở đi". */
    private fun checkHealthAndWarnIfRegressed() {
        val status = HealthCheckHelper.check(this)
        if (!status.regressedShizuku && !status.regressedBattery) return

        val message = buildString {
            if (status.regressedShizuku) {
                append("• Shizuku đã mất kết nối/mất quyền - TOÀN BỘ tối ưu nâng cao ")
                append("(Fixed Performance Mode, dọn app nền, hạn chế chạy nền...) đang KHÔNG hoạt động.\n")
                append("  Cách sửa: mở lại app Shizuku (thường tự tắt sau khi khởi động lại máy).\n\n")
            }
            if (status.regressedBattery) {
                append("• Quyền \"Bỏ qua tối ưu hoá pin\" đã bị thu hồi (thường do trình quản lý pin ")
                append("riêng của hãng máy tự tắt sau vài ngày) - app có thể bị hệ thống giới hạn chạy nền.\n")
                append("  Cách sửa: cấp lại quyền trong phần cài đặt pin.\n")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("⚠️ Phát hiện tối ưu bị tắt âm thầm")
            .setMessage(message.trim())
            .setPositiveButton("Mở Shizuku") { _, _ ->
                try {
                    val i = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    if (i != null) startActivity(i)
                    else Toast.makeText(this, "Chưa cài Shizuku", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) { }
            }
            .setNeutralButton("Cài đặt pin") { _, _ ->
                // TĂNG CƯỜNG CHO MÁY KHÔNG CÓ SHIZUKU: dùng thẳng dialog xin miễn tối ưu
                // hoá pin CHO ĐÚNG APP NÀY (1 chạm xác nhận) thay vì mở cả danh sách cài đặt
                // bắt người dùng tự tìm - API công khai
                // (REQUEST_IGNORE_BATTERY_OPTIMIZATIONS là quyền thường, tự cấp khi cài,
                // không cần Shizuku/root). Đây chính là bước hay bị bỏ sót nhất khiến
                // "tự nhiên lag lại" (xem HealthCheckHelper) - làm dễ hơn để người dùng
                // thực sự cấp được, không nản giữa chừng.
                try {
                    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    i.data = Uri.parse("package:$packageName")
                    startActivity(i)
                } catch (_: Throwable) {
                    try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Throwable) { }
                }
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(chartSamplerRunnable)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQUEST_CODE_STORAGE -> {
                Toast.makeText(
                    this,
                    if (granted) "Đã có quyền, bấm 'Quét & xóa file rác' lại để quét"
                    else "Cần cấp quyền bộ nhớ mới quét được file rác",
                    Toast.LENGTH_SHORT
                ).show()
            }
            REQUEST_CODE_NOTIF -> {
                if (granted) toggleHud()
            }
        }
    }

    // ---------- CHỌN GAME BẤT KỲ ĐỂ TỐI ƯU (không chỉ Free Fire / Liên Quân) ----------

    private fun getInstalledLaunchableApps(): List<Pair<String, String>> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = try { pm.queryIntentActivities(intent, 0) } catch (e: Exception) { emptyList() }

        return resolveInfos
            .filter { it.activityInfo.packageName != packageName }
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
    }

    private fun showPickAnyGameDialog() {
        val apps = getInstalledLaunchableApps()
        if (apps.isEmpty()) {
            Toast.makeText(this, "Không tìm thấy ứng dụng nào trên máy", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = apps.map { it.second }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Chọn app / game để tối ưu")
            .setItems(labels) { _, index ->
                val (pkg, label) = apps[index]
                startGameMode(pkg, label)
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    // ---------- SHIZUKU ----------

    private fun updateShizukuButtonLabel() {
        val granted = try { ShizukuHelper.hasPermission() } catch (e: Throwable) { false }
        binding.btnShizuku.text = if (granted)
            "⚡ Shizuku: ĐÃ KÍCH HOẠT (sức mạnh tối đa)"
        else
            "⚡ Cấp quyền Shizuku (mở khoá thêm sức mạnh)"
        binding.btnShizuku.background = ContextCompat.getDrawable(
            this, if (granted) R.drawable.btn_shizuku_granted else R.drawable.btn_shizuku
        )
    }

    private fun openShizukuOrStore() {
        val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) {
            try { startActivity(launch); return } catch (_: Exception) { }
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=moe.shizuku.privileged.api")))
        } catch (e: Exception) {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api"))
                )
            } catch (ignored: Exception) { }
        }
    }

    private fun onShizukuButtonClick() {
        val running = try { ShizukuHelper.isShizukuAppRunning() } catch (e: Throwable) { false }
        if (!running) {
            // Hướng dẫn đúng theo hãng máy (Xiaomi/OPPO/Vivo/Samsung...) thay cho 1 câu chung chung.
            val installed = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api") != null
            ShizukuOnboardingHelper.showGuideDialog(this, installed) { openShizukuOrStore() }
            return
        }

        if (ShizukuHelper.hasPermission()) {
            Toast.makeText(this, "Shizuku đã bật sẵn cho app này rồi", Toast.LENGTH_SHORT).show()
            return
        }

        ShizukuHelper.requestPermission()
    }

    private fun toggleWifiViaShizuku() {
        if (!ShizukuHelper.hasPermission()) {
            Toast.makeText(this, "Cần bật Shizuku trước để dùng chức năng này", Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            // Không có API công khai để biết chắc Wifi đang bật hay tắt, nên bấm 1 lần sẽ
            // thử TẮT trước; nếu máy báo đã tắt sẵn thì lệnh BẬT sẽ có tác dụng ở lần bấm kế.
            val ok = ShizukuHelper.runShellCommand("svc wifi disable") || ShizukuHelper.runShellCommand("svc wifi enable")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                log(if (ok) "Đã chuyển trạng thái Wifi qua Shizuku" else "Lệnh Wifi thất bại trên máy này")
                Toast.makeText(this, if (ok) "Đã bật/tắt Wifi" else "Không thực hiện được trên máy này", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun toggleDataViaShizuku() {
        if (!ShizukuHelper.hasPermission()) {
            Toast.makeText(this, "Cần bật Shizuku trước để dùng chức năng này", Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            val ok = ShizukuHelper.runShellCommand("svc data disable") || ShizukuHelper.runShellCommand("svc data enable")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                log(if (ok) "Đã chuyển trạng thái Dữ liệu di động qua Shizuku" else "Lệnh dữ liệu di động thất bại trên máy này")
                Toast.makeText(this, if (ok) "Đã bật/tắt Dữ liệu di động" else "Không thực hiện được trên máy này", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    // ---------- THÔNG TIN HỆ THỐNG ----------

    private fun refreshSystemInfo() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val totalGb = memInfo.totalMem / 1_073_741_824.0
        val availGb = memInfo.availMem / 1_073_741_824.0
        val usedPercent = ((1 - memInfo.availMem.toDouble() / memInfo.totalMem) * 100).roundToInt()
        binding.tvRamInfo.text = "RAM: ${"%.1f".format(availGb)} GB trống / ${"%.1f".format(totalGb)} GB (đang dùng $usedPercent%)"

        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batteryPct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        binding.tvBatteryInfo.text = if (batteryPct in 0..100) "Pin: $batteryPct%" else "Pin: không xác định"

        val stat = StatFs(Environment.getDataDirectory().path)
        val availStorage = stat.availableBytes / 1_073_741_824.0
        val totalStorage = stat.totalBytes / 1_073_741_824.0
        binding.tvStorageInfo.text = "Bộ nhớ: ${"%.1f".format(availStorage)} GB trống / ${"%.1f".format(totalStorage)} GB"

        // Đọc nhiệt độ CPU qua Shizuku chạy lệnh shell -> có thể mất chút thời gian,
        // đưa ra luồng nền để không làm giật giao diện chính (đặc biệt là khi bấm đi
        // bấm lại các nút liên tục).
        val batteryTempFast = TemperatureHelper.getBatteryTemperatureC(this)
        binding.tvTempInfo.text = if (batteryTempFast != null)
            "Nhiệt độ pin: ${"%.1f".format(batteryTempFast)}°C" else "Nhiệt độ: không đọc được"
        checkOverheat(batteryTempFast)

        if (ShizukuHelper.hasPermission()) {
            Thread {
                val cpuTemp = TemperatureHelper.getCpuTemperatureC()
                if (cpuTemp != null) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        binding.tvTempInfo.text = "Nhiệt độ CPU: ${"%.1f".format(cpuTemp)}°C (qua Shizuku)"
                        checkOverheat(cpuTemp)
                    }
                }
            }.start()
        }
    }

    private var lastOverheatWarnTime = 0L
    private fun checkOverheat(tempC: Float?) {
        if (tempC == null) return
        val now = System.currentTimeMillis()
        if (tempC >= 44f && now - lastOverheatWarnTime > 60_000) {
            lastOverheatWarnTime = now
            log("⚠️ Máy đang khá nóng (${"%.1f".format(tempC)}°C) - cân nhắc nghỉ vài phút")
            Toast.makeText(this, "Máy đang nóng (${"%.1f".format(tempC)}°C), nên nghỉ vài phút", Toast.LENGTH_LONG).show()
        }
    }

    private fun sampleRamForChart() {
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            val usedPercent = ((1 - memInfo.availMem.toDouble() / memInfo.totalMem) * 100).toFloat()
            binding.chartRam.addValue(usedPercent)
            updateDashboardGauges(usedPercent)
        } catch (e: Exception) { }
    }

    // ---------- DASHBOARD 4 ĐỒNG HỒ (dữ liệu THẬT, không phải minh hoạ) ----------

    // Trạng thái riêng cho phép đo CPU% của MÀN HÌNH CHÍNH - tách biệt hoàn toàn với bộ đo
    // CPU bên trong AdaptiveGameEngine (dùng riêng cho lúc đang chơi game qua HUD), vì 2 nơi
    // có vòng đời khác nhau (màn hình chính có thể mở/đóng nhiều lần trong ngày, dùng chung
    // 1 bộ đếm dồn-tích-luỹ sẽ làm sai lệch phép tính delta của cả 2 bên).
    private var lastOverviewCpuTotal = -1L
    private var lastOverviewCpuIdle = -1L
    // Ping gần nhất (ms), -1 = chưa đo/không đo được. Đo 1 lần lúc mở app (nền, nhẹ) + mỗi
    // lần người dùng bấm "Đo ping" - KHÔNG đo liên tục vì ping liên tục tốn pin/dữ liệu vô
    // ích khi chỉ đang xem màn hình chính (chưa chơi game).
    @Volatile private var lastPingMs: Long = -1L
    private var overviewPingRequested = false

    private fun requestPingOnceForOverview() {
        if (overviewPingRequested) return
        overviewPingRequested = true
        Thread { lastPingMs = NetworkPingHelper.measurePingMs() }.start()
    }

    /** Đọc %CPU bận thật qua /proc/stat (chuẩn Linux: 1 - idle/total giữa 2 lần đọc) -
     * không cần Shizuku, ai cũng đọc được file này. Trả về null ở lần gọi đầu tiên (chưa có
     * mốc trước đó để tính delta). */
    private fun readOverviewCpuPercent(): Int? {
        return try {
            val line = File("/proc/stat").useLines { it.firstOrNull { l -> l.startsWith("cpu ") } } ?: return null
            val values = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
            if (values.size < 5) return null
            val idle = values[3] + values[4] // idle + iowait, chuẩn Linux
            val total = values.sum()
            val prevTotal = lastOverviewCpuTotal
            val prevIdle = lastOverviewCpuIdle
            lastOverviewCpuTotal = total
            lastOverviewCpuIdle = idle
            if (prevTotal < 0 || total <= prevTotal) return null
            val dTotal = total - prevTotal
            val dIdle = idle - prevIdle
            ((1.0 - dIdle.toDouble() / dTotal) * 100.0).roundToInt().coerceIn(0, 100)
        } catch (e: Throwable) { null }
    }

    /** Cập nhật cả 4 đồng hồ + biểu đồ CPU - gọi cùng chu kỳ với sampleRamForChart() (mỗi
     * 6s) để không thêm luồng/lịch mới, giữ overhead ở mức tối thiểu. */
    private fun updateDashboardGauges(ramUsedPercent: Float) {
        requestPingOnceForOverview()
        val gb = 1024.0 * 1024.0 * 1024.0

        val cpuPercent = readOverviewCpuPercent()
        if (cpuPercent != null) {
            binding.gaugeCpuLoad.setValue(cpuPercent.toFloat(), "$cpuPercent%", "CPU")
            binding.chartCpu.addValue(cpuPercent.toFloat())
            binding.tvGaugeCpuDetail.text = "CPU LOAD: $cpuPercent%"
        }

        // RAM: số GB THẬT đã dùng/còn trống (ActivityManager.MemoryInfo)
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mem = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mem)
            val usedGb = (mem.totalMem - mem.availMem) / gb
            val freeGb = mem.availMem / gb
            binding.gaugeRamOverview.setValue(ramUsedPercent, "${ramUsedPercent.roundToInt()}%", "RAM")
            binding.tvGaugeRamDetail.text = "RAM: %.1fGB used / %.1fGB free".format(usedGb, freeGb)
        } catch (e: Throwable) {
            binding.gaugeRamOverview.setValue(ramUsedPercent, "${ramUsedPercent.roundToInt()}%", "RAM")
        }

        // Ping + nhiệt độ gộp chung 1 chú thích (đúng kiểu "PING: 33ms / TEMP: 35.6°C" ở ảnh 2).
        // Vòng cung theo NHIỆT ĐỘ (0-60°C -> 0-100%) vì nhiệt độ có dữ liệu liên tục, ping thì
        // chỉ đo khi cần nên chỉ hiện trong chú thích, không điều khiển vòng.
        val batteryTemp = TemperatureHelper.getBatteryTemperatureC(this)
        val pingText = if (lastPingMs >= 0) "${lastPingMs}ms" else "--"
        if (batteryTemp != null) {
            val tempPercent = (batteryTemp / 60f * 100f).coerceIn(0f, 100f)
            binding.gaugeTempOverview.setValue(tempPercent, "%.0f°".format(batteryTemp), "PING/TEMP")
            binding.tvGaugeTempDetail.text = "PING: $pingText / TEMP: %.1f°C".format(batteryTemp)
        } else {
            binding.tvGaugeTempDetail.text = "PING: $pingText / TEMP: --"
        }

        // Bộ nhớ trong: dùng/tổng (GB thật, StatFs)
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val totalGb = stat.totalBytes / gb
            val usedGb = (stat.totalBytes - stat.availableBytes) / gb
            val usedStoragePercent = ((1 - stat.availableBytes.toDouble() / stat.totalBytes) * 100).toFloat()
            binding.gaugeStorageOverview.setValue(usedStoragePercent, "${usedStoragePercent.roundToInt()}%", "MEM")
            binding.tvGaugeStorageDetail.text = "MEM: %.1fGB used / %.1fGB total".format(usedGb, totalGb)
        } catch (e: Throwable) { }
    }

    // ---------- CHẾ ĐỘ HIỆU NĂNG ----------

    private fun setPerfMode(mode: PerfMode) {
        currentPerfMode = mode
        binding.btnModeSave.background = ContextCompat.getDrawable(
            this, if (mode == PerfMode.TIET_KIEM) R.drawable.btn_mode_selected else R.drawable.btn_mode_unselected
        )
        binding.btnModeBalance.background = ContextCompat.getDrawable(
            this, if (mode == PerfMode.CAN_BANG) R.drawable.btn_mode_selected else R.drawable.btn_mode_unselected
        )
        binding.btnModeExtreme.background = ContextCompat.getDrawable(
            this, if (mode == PerfMode.CUC_MANH) R.drawable.btn_mode_selected else R.drawable.btn_mode_unselected
        )
        binding.btnModeAuto.background = ContextCompat.getDrawable(
            this, if (mode == PerfMode.TU_DONG) R.drawable.btn_mode_selected else R.drawable.btn_mode_unselected
        )
        log("Chế độ hiệu năng: ${mode.label}")
        Toast.makeText(this, "Đã chọn chế độ: ${mode.label}", Toast.LENGTH_SHORT).show()
        persistProfileForActiveGame()
    }

    // ---------- DOWNSCALE (FPS) ----------
    private fun setDownscale(factor: String) {
        GameOptimizationEngine.setDownscaleFactor(this, factor)
        refreshDownscaleUi()
        val label = when (factor) {
            "off" -> "Tắt (độ phân giải gốc)"
            "0.55" -> "0.55 — FPS cao nhất, hình mờ hơn"
            "0.65" -> "0.65 — Mượt máy yếu (khuyên Y21)"
            "0.75" -> "0.75 — Cân bằng"
            "0.85" -> "0.85 — Hơi giảm, hình gần gốc"
            else -> factor
        }
        log("Downscale: $label")
        Toast.makeText(this, "Downscale: $label", Toast.LENGTH_SHORT).show()
        persistProfileForActiveGame()
    }

    private fun refreshDownscaleUi() {
        val factor = GameOptimizationEngine.getDownscaleFactor(this)
        fun bg(selected: Boolean) = ContextCompat.getDrawable(
            this, if (selected) R.drawable.btn_mode_selected else R.drawable.btn_mode_unselected
        )
        binding.btnDownscaleOff.background = bg(factor == "off")
        binding.btnDownscale55.background = bg(factor == "0.55")
        binding.btnDownscale65.background = bg(factor == "0.65")
        binding.btnDownscale75.background = bg(factor == "0.75")
        binding.btnDownscale85.background = bg(factor == "0.85")
        binding.tvDownscaleStatus.text = when (factor) {
            "off" -> "Đang chọn: Tắt — giữ nguyên đồ họa game"
            "0.55" -> "Đang chọn: 0.55 — ưu tiên FPS tối đa (hình mờ)"
            "0.65" -> "Đang chọn: 0.65 — máy yếu / Y21 (khuyên dùng)"
            "0.75" -> "Đang chọn: 0.75 — cân bằng FPS và hình"
            "0.85" -> "Đang chọn: 0.85 — giảm nhẹ, hình gần gốc"
            else -> "Đang chọn: $factor"
        }
    }

    /** Chế độ Tự động: tự đánh giá RAM/nhiệt độ hiện tại để chọn mức hành xử phù hợp.
     * SỬA LỖI v1.8: trước đây dùng ngưỡng RAM 90% cố định cho mọi máy, không khớp với
     * ngưỡng cảnh báo RAM 88% đã đặt riêng cho máy yếu trong AdaptiveGameEngine - máy
     * yếu có thể bị "Tự động" chọn nhầm CỰC MẠNH trong khi RAM đã ở mức cảnh báo. Giờ
     * dùng cùng ngưỡng nhất quán qua DeviceProfileHelper. */
    private fun resolveEffectiveMode(): PerfMode {
        if (currentPerfMode != PerfMode.TU_DONG) return currentPerfMode

        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val ramUsedPercent = (1 - memInfo.availMem.toDouble() / memInfo.totalMem) * 100
        val temp = TemperatureHelper.getCpuTemperatureC() ?: TemperatureHelper.getBatteryTemperatureC(this) ?: 0f
        val ramThreshold = if (DeviceProfileHelper.isLowRamDevice(this)) 85 else 90

        return when {
            temp >= DeviceProfileHelper.thermalSafeThresholdC(this) -> PerfMode.CAN_BANG
            ramUsedPercent >= ramThreshold -> PerfMode.CAN_BANG
            else -> PerfMode.CUC_MANH
        }
    }


    // ---------- XOÁ CACHE ----------

    /** SỬA THEO YÊU CẦU: trước đây chỉ xoá cache của chính app X-Force Booster (an toàn
     * nhưng không đúng kỳ vọng "dọn cache" của người dùng - cache game/app khác mới là thứ
     * chiếm dung lượng đáng kể). Giờ dùng `pm trim-caches` qua Shizuku (lệnh CHÍNH THỨC
     * Android, đúng lệnh mà Cài đặt > Bộ nhớ > Giải phóng dung lượng dùng nội bộ) để dọn
     * cache của TẤT CẢ app, cộng thêm dọn cache riêng của booster (không cần quyền, luôn
     * chạy được dù chưa cấp Shizuku). Đây là hành động người dùng TỰ BẤM, không phải tối ưu
     * tự động giữa trận, nên không áp dụng nguyên tắc "không trim cache trong lúc chơi".
     *
     * SỬA TIẾP: theo tài liệu AOSP, `pm trim-caches` chỉ dọn được cache của app KHÔNG đang
     * chạy - app còn sống trong RAM bị bỏ qua dù số truyền vào cực lớn. Đây là lý do trước
     * đây cảm giác "không giải phóng hết". Giờ dừng hẳn các app nền hợp lệ trước (vẫn tôn
     * trọng đầy đủ danh sách bảo vệ hệ thống/IME/Accessibility/launcher/foreground), rồi
     * mới trim-caches 2 lần (gọi lặp lại giúp dọn triệt để hơn theo đúng cách hệ thống xử
     * lý yêu cầu này dần dần, không phải 1 lần là xong ngay).
     */
    private fun clearOwnCache(showToast: Boolean) {
        // Cập nhật vòng tiến trình theo TỪNG BƯỚC THẬT đã xong (không phải hoạt ảnh giả) -
        // các lệnh shell bên dưới chỉ trả về xong/không xong, không có % tiến trình thật
        // sự, nên chia thành các mốc rõ ràng theo đúng số bước sẽ thực hiện.
        runOnUiThread {
            binding.gaugeCleanup.setValue(0f, "0%", "ĐANG DỌN")
            binding.tvCleanupStatus.text = "Đang xoá cache của app..."
        }
        Thread {
            var freed = 0L
            cacheDir?.let { freed += deleteRecursivelyAndCount(it) }
            externalCacheDir?.let { freed += deleteRecursivelyAndCount(it) }
            val freedFinal = freed
            runOnUiThread {
                binding.gaugeCleanup.setValue(30f, "30%", "ĐANG DỌN")
                binding.tvCleanupStatus.text = "Đang dừng app nền..."
            }

            var stoppedApps = 0
            var systemWideOk = false
            if (ShizukuHelper.hasPermission()) {
                stoppedApps = BackgroundAppKiller.stopAllBackgroundApps(this, packageName)
                runOnUiThread {
                    binding.gaugeCleanup.setValue(65f, "65%", "ĐANG DỌN")
                    binding.tvCleanupStatus.text = "Đang dọn cache toàn hệ thống..."
                }
                systemWideOk = ShizukuHelper.runShellCommand("pm trim-caches 999999999999")
                ShizukuHelper.runShellCommand("pm trim-caches 999999999999") // gọi lần 2 để dọn triệt để hơn
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                binding.gaugeCleanup.setValue(100f, "100%", "XONG")
                val freedMb = freedFinal / 1_048_576.0
                if (showToast) {
                    val msg = when {
                        systemWideOk -> "Đã dừng $stoppedApps app nền và dọn cache của mọi app trên máy"
                        ShizukuHelper.hasPermission() -> "Đã dọn cache của X-Force Booster (lệnh dọn toàn máy thất bại)"
                        else -> "Đã dọn cache của X-Force Booster - bật Shizuku để dọn được cache của mọi app"
                    }
                    binding.tvCleanupStatus.text = msg
                    log("Dọn cache: ${"%.2f".format(freedMb)} MB (booster) ${if (systemWideOk) "+ dừng $stoppedApps app nền + toàn hệ thống" else ""}")
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
                refreshSystemInfo()
                // Về lại trạng thái sẵn sàng sau 2s để lần dọn kế tiếp không bị hiểu nhầm
                // là đang chạy tiếp từ 100%.
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        binding.gaugeCleanup.setValue(0f, "0%", "SẴN SÀNG")
                        binding.tvCleanupStatus.text = "Sẵn sàng dọn dẹp"
                    }
                }, 2000)
            }
        }.start()
    }

    private fun deleteRecursivelyAndCount(dir: File): Long {
        var size = 0L
        dir.listFiles()?.forEach { file ->
            size += if (file.isDirectory) deleteRecursivelyAndCount(file) else file.length().also { file.delete() }
        }
        return size
    }

    private fun openAppInfoScreen(packageName: String) {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        } catch (e: Exception) { }
    }

    // ---------- TẮT APP CHẠY NỀN ----------

    private fun killBackgroundApps(excludePackage: String?, showUi: Boolean): Int {
        val target = excludePackage ?: BackgroundAppKiller.getLikelyForegroundPackage(this)
        val count = BackgroundAppKiller.cleanBeforeGame(
            this,
            gamePackage = target ?: "",
            ownPackage = packageName,
            maxApps = 2
        )
        log("Đã dọn chọn lọc $count app nền; không đụng game/launcher/hệ thống")
        if (showUi) Toast.makeText(this, "Đã dọn chọn lọc $count app nền", Toast.LENGTH_SHORT).show()
        refreshSystemInfo()
        return count
    }

    // ---------- QUÉT & XOÁ FILE RÁC ----------

    private val junkExtensions = listOf(".log", ".tmp", ".bak", ".old", ".crdownload", ".dmp")

    private fun hasLegacyStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return true
        return ContextCompat.checkSelfPermission(
            this, Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun scanAndCleanJunk() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                Toast.makeText(this, "Cần cấp quyền truy cập bộ nhớ trước", Toast.LENGTH_LONG).show()
                requestAllFilesAccess()
                return
            }
        } else if (!hasLegacyStoragePermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQUEST_CODE_STORAGE
            )
            return
        }

        Toast.makeText(this, "Đang quét file rác, vui lòng đợi...", Toast.LENGTH_SHORT).show()
        log("Bắt đầu quét file rác...")

        Thread {
            val root = Environment.getExternalStorageDirectory()
            val result = scanJunkRecursive(root, depthLimit = 6)

            var totalFreed = 0L
            var totalFiles = 0
            result.forEach { file ->
                totalFreed += file.length()
                if (file.delete()) totalFiles++
            }

            val freedMb = totalFreed / 1_048_576.0
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                log("Đã xoá $totalFiles file rác, giải phóng ${"%.2f".format(freedMb)} MB")
                Toast.makeText(this, "Đã dọn $totalFiles file rác (${"%.1f".format(freedMb)} MB)", Toast.LENGTH_SHORT).show()
                refreshSystemInfo()
            }
        }.start()
    }

    private fun scanJunkRecursive(dir: File, depthLimit: Int): List<File> {
        if (depthLimit <= 0 || !dir.isDirectory) return emptyList()
        val found = mutableListOf<File>()
        dir.listFiles()?.forEach { f ->
            if (f.isDirectory) {
                found += scanJunkRecursive(f, depthLimit - 1)
            } else if (junkExtensions.any { f.name.endsWith(it, ignoreCase = true) }) {
                found += f
            }
        }
        return found
    }

    // ---------- QUYỀN ----------

    private fun requestNeededPermissions() {
        // Học từ việc khảo sát 1 app cùng lĩnh vực: dùng Shizuku (nếu đã có quyền) để TỰ
        // CẤP Usage Access qua lệnh `appops`, thay vì luôn bắt người dùng tự vào Cài đặt
        // tìm và bật tay - đây là bước dễ gây bỏ cuộc/cấu hình thiếu nhất trong cả quá
        // trình setup. Chỉ mở màn Cài đặt thủ công khi chưa có Shizuku hoặc tự cấp thất bại.
        val selfGranted = if (ShizukuHelper.hasPermission()) {
            ShizukuHelper.runShellCommand("appops set $packageName GET_USAGE_STATS allow")
        } else false

        if (selfGranted) {
            Toast.makeText(this, "Đã tự cấp quyền 'Truy cập dữ liệu sử dụng' qua Shizuku", Toast.LENGTH_SHORT).show()
        } else {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (e: Exception) { }
            Toast.makeText(this, "Bật quyền 'Truy cập dữ liệu sử dụng' cho X-Force Booster", Toast.LENGTH_LONG).show()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            requestAllFilesAccess()
        } else if (!hasLegacyStoragePermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQUEST_CODE_STORAGE
            )
        }
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    // ---------- HUD NỔI ----------

    private fun isHudServiceActuallyRunning(): Boolean {
        return try {
            @Suppress("DEPRECATION")
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            @Suppress("DEPRECATION")
            am.getRunningServices(Integer.MAX_VALUE).any { it.service.className == HudOverlayService::class.java.name }
        } catch (e: Exception) {
            false
        }
    }

    private fun updateHudButtonLabel() {
        binding.btnHud.text = if (isHudServiceActuallyRunning())
            "🎮 Tắt HUD nổi (đang bật)" else "🎮 Bật HUD nổi khi chơi game"
    }

    private fun toggleHud() {
        if (isHudServiceActuallyRunning()) {
            stopService(Intent(this, HudOverlayService::class.java))
            updateHudButtonLabel()
            log("Đã tắt HUD nổi")
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Cần cấp quyền 'Hiển thị trên ứng dụng khác' trước", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) { }
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_CODE_NOTIF)
            return
        }

        val intent = Intent(this, HudOverlayService::class.java)
        intent.putExtra("game_package", activeGamePackage)
        intent.putExtra("show_overlay", true)
        ContextCompat.startForegroundService(this, intent)
        updateHudButtonLabel()
        log("Đã bật HUD nổi - mở game để xem RAM/Pin/Ping đè trên màn hình")
        Toast.makeText(this, "Đã bật HUD nổi, mở game để xem", Toast.LENGTH_SHORT).show()
    }

    // ---------- KHÔNG LÀM PHIỀN ----------

    private fun updateDndButtonLabel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val isOn = nm.isNotificationPolicyAccessGranted &&
            nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE
        binding.btnDnd.text = if (isOn) "🔕 Không làm phiền: ĐANG BẬT" else "🔕 Không làm phiền: đang tắt"
    }

    private fun toggleDnd() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            Toast.makeText(this, "Cần cấp quyền 'Không làm phiền' trước", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            } catch (e: Exception) { }
            return
        }
        val turningOn = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_NONE
        nm.setInterruptionFilter(
            if (turningOn) NotificationManager.INTERRUPTION_FILTER_NONE
            else NotificationManager.INTERRUPTION_FILTER_ALL
        )
        updateDndButtonLabel()
        log(if (turningOn) "Đã bật Không làm phiền" else "Đã tắt Không làm phiền")
    }

    // ---------- ĐO PING MẠNG ----------

    private fun measureAndShowPing() {
        Toast.makeText(this, "Đang đo ping...", Toast.LENGTH_SHORT).show()
        binding.tvPingResult.text = "Đang đo..."
        Thread {
            val ping = NetworkPingHelper.measurePingMs()
            lastPingMs = ping
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val text = if (ping >= 0) "Độ trễ mạng (TCP/DNS): ${ping} ms" else "Không đo được độ trễ mạng (kiểm tra kết nối)"
                binding.tvPingResult.text = text
                log(text)
            }
        }.start()
    }

    // ---------- MẸO TĂNG HIỆU NĂNG THẬT ----------

    private fun openPerfTips() {
        Toast.makeText(
            this,
            "Mẹo thật: vào Tuỳ chọn nhà phát triển > tắt/giảm 'Tỷ lệ hiệu ứng cửa sổ, chuyển cảnh' xuống 0.5x hoặc Tắt",
            Toast.LENGTH_LONG
        ).show()
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
                Toast.makeText(
                    this,
                    "Vào 'Thông tin phần mềm' > bấm 7 lần vào 'Số hiệu bản dựng' để mở khoá Tuỳ chọn nhà phát triển",
                    Toast.LENGTH_LONG
                ).show()
            } catch (ignored: Exception) { }
        }
    }

    // ---------- BẢNG WIFI / DỮ LIỆU DI ĐỘNG ----------

    private fun openQuickInternetPanel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startActivity(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
                return
            } catch (e: Exception) { }
        }
        try {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (e: Exception) { }
    }


    private fun persistProfileForActiveGame() {
        val pkg = activeGamePackage ?: return
        GameProfileStore.save(
            this, pkg,
            GameOptimizationEngine.getDownscaleFactor(this),
            currentPerfMode.name
        )
    }

    private fun applyProfileForGame(gamePackage: String, silent: Boolean = true) {
        val profile = GameProfileStore.load(this, gamePackage) ?: return
        val mode = try { PerfMode.valueOf(profile.modeName) } catch (_: Throwable) { null }
        if (mode != null && mode != currentPerfMode) {
            currentPerfMode = mode
            // cập nhật UI mode buttons không toast
            binding.btnModeSave.background = ContextCompat.getDrawable(
                this, if (mode == PerfMode.TIET_KIEM) R.drawable.btn_mode_selected else R.drawable.btn_mode_unselected
            )
            binding.btnModeBalance.background = ContextCompat.getDrawable(
                this, if (mode == PerfMode.CAN_BANG) R.drawable.btn_mode_selected else R.drawable.btn_mode_unselected
            )
            binding.btnModeExtreme.background = ContextCompat.getDrawable(
                this, if (mode == PerfMode.CUC_MANH) R.drawable.btn_mode_selected else R.drawable.btn_mode_unselected
            )
            binding.btnModeAuto.background = ContextCompat.getDrawable(
                this, if (mode == PerfMode.TU_DONG) R.drawable.btn_mode_selected else R.drawable.btn_mode_unselected
            )
        }
        val curDs = GameOptimizationEngine.getDownscaleFactor(this)
        if (profile.downscale != curDs) {
            GameOptimizationEngine.setDownscaleFactor(this, profile.downscale)
            refreshDownscaleUi()
        }
        if (!silent) {
            log("Đã nạp profile game: mode=${profile.modeName}, downscale=${profile.downscale}")
            Toast.makeText(this, "Profile game: ${profile.modeName} · DS ${profile.downscale}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun softWarnBeforeBoost(): String? {
        val tips = mutableListOf<String>()
        val temp = TemperatureHelper.getBatteryTemperatureC(this)
            ?: TemperatureHelper.getCpuTemperatureC()
        if (temp != null && temp >= 42f) {
            tips += "Máy đang ấm (${"%.0f".format(temp)}°C) — nên Cân bằng, tránh Cực mạnh"
        }
        try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (pct in 1..20) tips += "Pin thấp ($pct%) — có thể giật khi sụt hiệu năng"
        } catch (_: Throwable) { }
        return tips.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    
    private fun hasUsageAccess(): Boolean {
        return try {
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (android.os.Build.VERSION.SDK_INT >= 29) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) { false }
    }


    private fun toggleDailySmooth() {
        Thread {
            val result = try {
                if (DailySmoothHelper.isEnabled(this)) {
                    DailySmoothHelper.restore(this)
                } else {
                    DailySmoothHelper.apply(this)
                }
            } catch (e: Throwable) {
                DailySmoothHelper.Result(false, listOf("Lỗi: ${e.javaClass.simpleName}"))
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                refreshDailySmoothUi()
                result.actions.forEach { log(it) }
                val on = DailySmoothHelper.isEnabled(this)
                Toast.makeText(
                    this,
                    if (on) "Đã BẬT mượt máy hằng ngày" else "Đã TẮT — khôi phục cài đặt cũ",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }.start()
    }

    private fun setupDailySmoothSwitches() {
        try {
            val map = listOf(
                binding.swSmoothAnim to DailySmoothHelper.Feature.ANIMATION,
                binding.swSmoothBlur to DailySmoothHelper.Feature.BLUR,
                binding.swSmoothSync to DailySmoothHelper.Feature.SYNC,
                binding.swSmoothTouch to DailySmoothHelper.Feature.TOUCH,
                binding.swSmoothNetwork to DailySmoothHelper.Feature.NETWORK,
                binding.swSmoothRam to DailySmoothHelper.Feature.RAM
            )
            map.forEach { (sw, feat) ->
                sw.setOnCheckedChangeListener(null)
                sw.isChecked = DailySmoothHelper.isFeatureOn(this, feat)
                sw.setOnCheckedChangeListener { _, isChecked ->
                    DailySmoothHelper.setFeature(this, feat, isChecked)
                }
            }
        } catch (_: Throwable) { }
    }

    private fun refreshDailySmoothUi() {
        try {
            val on = DailySmoothHelper.isEnabled(this)
            binding.btnDailySmooth.text = if (on) {
                "✨ ĐANG BẬT — bấm để TẮT & khôi phục"
            } else {
                "✨ 1 CHẠM — Mượt mọi app (hệ thống)"
            }
            binding.tvDailySmoothHint.text = if (on) {
                "Đang tối ưu toàn hệ thống cho mọi app. Bấm nút lớn để tắt & khôi phục."
            } else {
                "Chọn công tắc rồi 1 chạm. Áp cho toàn máy — Zalo, Chrome, Shopee, mail… Nên có Shizuku."
            }
            binding.swSmoothAnim.isChecked = DailySmoothHelper.isFeatureOn(this, DailySmoothHelper.Feature.ANIMATION)
            binding.swSmoothBlur.isChecked = DailySmoothHelper.isFeatureOn(this, DailySmoothHelper.Feature.BLUR)
            binding.swSmoothSync.isChecked = DailySmoothHelper.isFeatureOn(this, DailySmoothHelper.Feature.SYNC)
            binding.swSmoothTouch.isChecked = DailySmoothHelper.isFeatureOn(this, DailySmoothHelper.Feature.TOUCH)
            binding.swSmoothNetwork.isChecked = DailySmoothHelper.isFeatureOn(this, DailySmoothHelper.Feature.NETWORK)
            binding.swSmoothRam.isChecked = DailySmoothHelper.isFeatureOn(this, DailySmoothHelper.Feature.RAM)
        } catch (_: Throwable) { }
    }

    private fun toggleAutoBoost() {
        if (!AutoBoostPrefs.isEnabled(this)) {
            if (!hasUsageAccess()) {
                Toast.makeText(this, "Cần cấp quyền Usage Access", Toast.LENGTH_LONG).show()
                try {
                    startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                } catch (_: Throwable) { }
                return
            }
            AutoBoostPrefs.setEnabled(this, true)
            AutoBoostService.start(this)
            log("Auto-Boost: BẬT — sẽ tự tối ưu khi mở game đã biết")
            Toast.makeText(this, "Auto-Boost BẬT", Toast.LENGTH_SHORT).show()
        } else {
            AutoBoostPrefs.setEnabled(this, false)
            AutoBoostService.stop(this)
            log("Auto-Boost: TẮT")
            Toast.makeText(this, "Auto-Boost TẮT", Toast.LENGTH_SHORT).show()
        }
        refreshAutoBoostUi()
    }

    private fun refreshAutoBoostUi() {
        val on = AutoBoostPrefs.isEnabled(this)
        binding.btnAutoBoost.text = if (on) "🎯 Auto-Boost khi mở game: BẬT" else "🎯 Auto-Boost khi mở game: TẮT"
        binding.tvAutoBoostHint.text = if (on) {
            "Đang chạy nền. Mở FF/LQ/game đã BOOST → tự apply sau ~12s load."
        } else {
            "Bật để tự tối ưu khi mở FF/LQ/game đã BOOST. Cần quyền Usage Access."
        }
    }

    private fun restoreSystemSettings() {
        setOptimizingStatus("Đang khôi phục hệ thống...")
        showOptimizingUi(true)
        Thread {
            val ok = try {
                val restored = GameOptimizationEngine.forceFullRestore(this)
                GameOptimizationEngine.restoreNotificationsAndDnd(this)
                restored
            } catch (_: Throwable) {
                false
            }
            runOnUiThread {
                showOptimizingUi(false)
                log(if (ok) "✓ Đã khôi phục hệ thống (best-effort)" else "Khôi phục một phần / cần Shizuku")
                Toast.makeText(
                    this,
                    if (ok) "Đã khôi phục hệ thống" else "Khôi phục hạn chế — bật Shizuku để đủ lệnh",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    // ---------- CHẾ ĐỘ CHƠI GAME ----------


    private fun ensureWriteSettingsForNoShizuku() {
        if (ShizukuHelper.hasPermission()) return
        try {
            if (!android.provider.Settings.System.canWrite(this)) {
                log("No-Shizuku: cần quyền Sửa cài đặt hệ thống để max ổn định")
                Toast.makeText(this, "Cấp quyền Sửa cài đặt hệ thống để tối ưu không Shizuku", Toast.LENGTH_LONG).show()
                val i = android.content.Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS)
                i.data = android.net.Uri.parse("package:$packageName")
                startActivity(i)
            }
        } catch (_: Throwable) { }
    }

    private fun startGameMode(gamePackage: String, gameLabel: String) {
        activeGamePackage = gamePackage
        ensureWriteSettingsForNoShizuku()
        // Nạp profile đã lưu; nếu chưa có → áp preset theo máy (yếu = mạnh hơn)
        val hadProfile = GameProfileStore.load(this, gamePackage) != null
        if (hadProfile) {
            // Profile đã lưu (mode + downscale do USER chọn trước đó)
            applyProfileForGame(gamePackage, silent = false)
        } else {
            // Chỉ gợi ý chế độ theo máy — KHÔNG tự đổi downscale
            val rec = DeviceProfileHelper.recommendBoost(this, gamePackage)
            currentPerfMode = rec.perfMode
            setPerfMode(rec.perfMode)
            val ds = GameOptimizationEngine.getDownscaleFactor(this)
            log("Preset máy ${rec.tier.label}: mode=${rec.perfMode.label} · Downscale giữ nguyên ($ds)")
            Toast.makeText(
                this,
                "Preset ${rec.tier.label}: ${rec.perfMode.label} · DS theo lựa chọn của bạn",
                Toast.LENGTH_SHORT
            ).show()
        }
        GameProfileStore.markKnown(this, gamePackage)
        checkHealthAndWarnIfRegressed()
        softWarnBeforeBoost()?.let { w ->
            log("⚠ $w")
            Toast.makeText(this, w, Toast.LENGTH_LONG).show()
        }
        showOptimizingUi(true)
        val effectiveMode = resolveEffectiveMode()
        val special = if (gamePackage == LIEN_QUAN_PACKAGE) " + Liên Quân Performance" else ""
        log("Chuẩn bị $gameLabel: profile ${effectiveMode.label} + Adaptive Engine$special")
        // Lưu lại cấu hình hiện tại cho game này
        GameProfileStore.save(
            this, gamePackage,
            GameOptimizationEngine.getDownscaleFactor(this),
            currentPerfMode.name
        )

        setOptimizingStatus("Bước 1/3: Đang áp dụng tối ưu an toàn...")
        Thread {
            val engine = GameOptimizationEngine.prepare(this, gamePackage, effectiveMode)
            // Máy yếu (RAM thấp): dọn mạnh tay hơn hẳn trước trận vì đây là đòn bẩy #1
            // cho máy yếu (xem DeviceProfileHelper). Máy thường vẫn giữ nguyên mức thận
            // trọng cũ (tối đa 2 app) để không đụng chạm quá tay tới app khác.
            // AI học trên máy: trộn mượt giữa số mặc định này với kinh nghiệm đã học cho
            // đúng game+máy này (xem LearningProfileHelper) - độ tin cậy tăng dần tự nhiên
            // theo số phiên đã chơi, không cần chờ "đủ N phiên" cứng nhắc.
            val defaultCleanup = DeviceProfileHelper.recommendedCleanupCount(this)
            val strategy = LearningProfileHelper.pickStrategy(this, gamePackage)
            val maxCleanup = (
                LearningProfileHelper.getLearnedCleanupCount(this, gamePackage, defaultCleanup) +
                    LearningProfileHelper.strategyCleanupBonus(strategy)
                ).coerceIn(2, 8)
            val cleaned = BackgroundAppKiller.cleanBeforeGame(this, gamePackage, packageName, maxApps = maxCleanup)
            log("AI chiến lược: ${LearningProfileHelper.Strategy.label(strategy)} (học tiếp đến khi mượt)")

            // Combat Stability thật: bật Không làm phiền để thông báo không bật lên giữa
            // lúc giao tranh (hệ thống phải vẽ đè thông báo lên màn hình game, gây giật
            // hình đúng lúc quan trọng nhất). CHỈ bật nếu đã có sẵn quyền - không ép xin
            // quyền giữa luồng tối ưu, tránh làm gián đoạn trải nghiệm mở game.
            val dndEnabled = try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.isNotificationPolicyAccessGranted) {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
                    true
                } else false
            } catch (e: Exception) { false }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setOptimizingStatus("Bước 2/3: ${engine.profile} · ${engine.actions.size} mục · dọn $cleaned app nền")
                engine.actions.forEach { log("✓ $it") }
                if (cleaned > 0) log("✓ Đã dừng $cleaned app người dùng gần đây")
                if (dndEnabled) log("✓ Đã bật Không làm phiền - ổn định giao tranh, không bị thông báo cắt ngang")
                try {
                    log("✓ " + LearningProfileHelper.getLearningHint(this@MainActivity, gamePackage))
                } catch (_: Throwable) { }

                // Bảo vệ liên tục suốt phiên chơi (giảm nhiệt chủ động, dọn cache lúc
                // yên tĩnh) - chạy Ở CHẾ ĐỘ ẨN, không hiện widget, không cần quyền "Hiển
                // thị đè lên ứng dụng khác". Widget hiển thị (nếu người dùng có bật riêng)
                // vẫn hoạt động song song bình thường, không xung đột.
                try {
                    val hudIntent = Intent(this, HudOverlayService::class.java)
                    hudIntent.putExtra("game_package", gamePackage)
                    hudIntent.putExtra("show_overlay", false)
                    hudIntent.putExtra("ai_strategy", strategy)
                    hudIntent.putExtra("cleanup_count", cleaned) // để AI học ghi đúng số app đã thực sự dọn
                    hudIntent.putExtra("fixed_perf_enabled", engine.fixedPerfEnabled)
                    hudIntent.putExtra("defer_refresh_pin", true) // v2.5: ghim Hz sau load
                    // SỬA LỖI: mỗi lần người dùng bấm "Bắt đầu chơi" đều coi là 1 TRẬN MỚI,
                    // dù HUD Service có thể vẫn đang chạy liên tục từ trận trước (do vẫn ở
                    // trong game, chưa bị coi là "đã thoát"). Không có tín hiệu này, các cờ
                    // "chỉ chạy 1 lần cho cả phiên" của trận trước sẽ bị dùng ké sang trận
                    // mới - xem ghi chú đầy đủ ở HudOverlayService.onStartCommand().
                    hudIntent.putExtra("new_session", true)
                    ContextCompat.startForegroundService(this, hudIntent)
                    log("✓ Đã bật bảo vệ nền (giảm nhiệt tự động, dọn cache lúc yên tĩnh)")
                } catch (e: Exception) { }

                // Không xin Battery Optimization cho game: quyền này không phải cơ chế
                // tăng FPS đáng tin cậy và thường gây vòng lặp/hộp thoại trên OEM.
                // Chờ hệ thống ổn định sau force-stop + đổi setting trước khi mở game.
                // 250ms quá ngắn → dễ lag ngay đầu trận (I/O + CPU còn đang cao sau dọn app).
                // v2.4: chờ lâu hơn + tối ưu nặng (Fixed Perf) đã trì hoãn → vào game mượt hơn
                setOptimizingStatus("Bước 3/3: Chờ ổn định rồi mở game (tối ưu nặng sau khi load)...")
                mainHandler.postDelayed({
                    if (isFinishing || isDestroyed) return@postDelayed
                    showOptimizingUi(false)
                    launchGame(gamePackage, gameLabel)
                }, 2000)
            }
        }.start()
    }

    private fun launchGame(gamePackage: String, gameLabel: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(gamePackage)
        if (launchIntent != null) {
            log("Đã tối ưu xong, đang mở $gameLabel")
            startActivity(launchIntent)
        } else {
            log("Chưa tìm thấy $gameLabel trên máy")
            Toast.makeText(this, "Chưa cài đặt $gameLabel trên máy này", Toast.LENGTH_LONG).show()
        }
    }

    private fun showOptimizingUi(show: Boolean) {
        binding.cardOptimizing.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun setOptimizingStatus(text: String) {
        binding.tvOptimizingStatus.text = text
    }


    // ---------- NHẬT KÝ ----------

    private fun log(message: String) {
        val current = binding.tvLog.text
        binding.tvLog.text = "• $message\n$current"
    }
}
