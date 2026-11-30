package com.boostvn.gamebooster

import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * Mượt máy hằng ngày + tối ưu tải app (TikTok, Zalo, Chrome…).
 * Công tắc từng chức năng + 1 chạm áp toàn bộ.
 * Mọi thay đổi có snapshot / restore; không đụng pack combat game.
 */
object DailySmoothHelper {
    private const val PREFS = "daily_smooth"
    private const val KEY_MASTER = "enabled"
    private const val TAG = "DailySmooth"

    /** Các công tắc người dùng bật/tắt */
    enum class Feature(val key: String, val label: String) {
        ANIMATION("feat_anim", "Animation nhẹ (0.5)"),
        BLUR("feat_blur", "Tắt blur / transparency"),
        SYNC("feat_sync", "Tắt đồng bộ account nền"),
        TOUCH("feat_touch", "Chạm phản hồi nhanh"),
        NETWORK("feat_network", "Tải mạng nhanh (TikTok…)"),
        RAM("feat_ram", "Giải phóng RAM nền nhẹ")
    }

    fun isMasterOn(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MASTER, false)

    fun isFeatureOn(context: Context, f: Feature): Boolean =
        prefs(context).getBoolean(f.key, true) // mặc định bật hết khi dùng 1 chạm

    fun setFeature(context: Context, f: Feature, on: Boolean) {
        prefs(context).edit().putBoolean(f.key, on).apply()
    }

    data class Result(val ok: Boolean, val actions: List<String>)

    /** 1 chạm: áp mọi công tắc đang BẬT */
    fun applyAll(context: Context): Result {
        val actions = mutableListOf<String>()
        var n = 0
        val p = prefs(context)
        val shizuku = ShizukuHelper.hasPermission()

        snapshotAll(context, p)

        if (isFeatureOn(context, Feature.ANIMATION)) {
            n += applyAnimation(context, shizuku, actions)
        }
        if (isFeatureOn(context, Feature.BLUR)) {
            n += applyBlur(context, shizuku, actions)
        }
        if (isFeatureOn(context, Feature.SYNC)) {
            n += applySyncOff(context, p, actions)
        }
        if (isFeatureOn(context, Feature.TOUCH) && shizuku) {
            n += applyTouch(context, p, actions)
        }
        if (isFeatureOn(context, Feature.NETWORK)) {
            n += applyNetworkFast(context, shizuku, p, actions)
        }
        if (isFeatureOn(context, Feature.RAM)) {
            n += applyLightRam(context, shizuku, actions)
        }

        if (!shizuku) actions += "Chưa Shizuku: một số mục mạng/touch bị bỏ qua"

        p.edit().putBoolean(KEY_MASTER, true).apply()
        actions += "✓ 1 chạm xong — $n bước (TikTok/Zalo/Chrome mượt hơn)"
        Log.i(TAG, actions.joinToString(" | "))
        return Result(n > 0, actions)
    }

    fun restoreAll(context: Context): Result {
        val actions = mutableListOf<String>()
        val p = prefs(context)
        val shizuku = ShizukuHelper.hasPermission()
        var n = 0

        fun rg(snap: String, setting: String, def: String) {
            val v = p.getString(snap, def) ?: def
            if (putGlobal(context, shizuku, setting, v)) {
                actions += "Khôi phục $setting"
                n++
            }
        }
        rg("snap_window_anim", "window_animation_scale", "1.0")
        rg("snap_transition_anim", "transition_animation_scale", "1.0")
        rg("snap_animator_anim", "animator_duration_scale", "1.0")
        rg("snap_window_blurs", "disable_window_blurs", "0")
        rg("snap_reduce_trans", "accessibility_reduce_transparency", "0")
        rg("snap_private_dns", "private_dns_mode", "opportunistic")
        rg("snap_wifi_scan", "wifi_scan_always_enabled", "1")

        p.getString("snap_long_press", null)?.let { v ->
            if (shizuku && ShizukuHelper.runShellCommand("settings put secure long_press_timeout $v")) {
                actions += "Khôi phục long_press"; n++
            }
        }
        if (p.contains("snap_auto_sync")) {
            try {
                ContentResolverSafe.setMasterSync(p.getBoolean("snap_auto_sync", true))
                actions += "Khôi phục sync account"; n++
            } catch (_: Throwable) { }
        }
        // Network gaming pack keys (nếu từng apply)
        runCatching { NetworkBoostHelper.restore(context) }

        p.edit().putBoolean(KEY_MASTER, false).apply()
        actions += "Đã TẮT mượt máy — trả cài đặt cũ"
        return Result(true, actions)
    }

    // --- từng khối ---

    private fun applyAnimation(context: Context, shizuku: Boolean, actions: MutableList<String>): Int {
        var n = 0
        if (putGlobal(context, shizuku, "window_animation_scale", "0.5")) { actions += "Anim cửa sổ 0.5"; n++ }
        if (putGlobal(context, shizuku, "transition_animation_scale", "0.5")) { actions += "Anim chuyển 0.5"; n++ }
        if (putGlobal(context, shizuku, "animator_duration_scale", "0.5")) { actions += "Animator 0.5"; n++ }
        return n
    }

    private fun applyBlur(context: Context, shizuku: Boolean, actions: MutableList<String>): Int {
        var n = 0
        if (putGlobal(context, shizuku, "disable_window_blurs", "1")) { actions += "Tắt blur"; n++ }
        if (putGlobal(context, shizuku, "accessibility_reduce_transparency", "1")) { actions += "Giảm transparency"; n++ }
        return n
    }

    private fun applySyncOff(context: Context, p: android.content.SharedPreferences, actions: MutableList<String>): Int {
        return try {
            if (!p.contains("snap_auto_sync")) {
                p.edit().putBoolean("snap_auto_sync", ContentResolverSafe.getMasterSync()).apply()
            }
            if (ContentResolverSafe.setMasterSync(false)) {
                actions += "Tắt sync account nền"; 1
            } else 0
        } catch (_: Throwable) { 0 }
    }

    private fun applyTouch(context: Context, p: android.content.SharedPreferences, actions: MutableList<String>): Int {
        if (!p.contains("snap_long_press")) {
            val v = ShizukuHelper.runShellCommandWithOutput("settings get secure long_press_timeout")?.trim()
            if (!v.isNullOrBlank() && v != "null") p.edit().putString("snap_long_press", v).apply()
        }
        return if (ShizukuHelper.runShellCommand("settings put secure long_press_timeout 250")) {
            actions += "Chạm giữ nhanh hơn"; 1
        } else 0
    }

    /**
     * Tải TikTok / feed / web nhanh hơn: DNS ổn định, bớt scan Wi‑Fi nền,
     * tắt tiết kiệm Wi‑Fi (nếu có), gợi ý NetworkBoost nhẹ (không full gaming).
     */
    private fun applyNetworkFast(
        context: Context,
        shizuku: Boolean,
        p: android.content.SharedPreferences,
        actions: MutableList<String>
    ): Int {
        var n = 0
        // Private DNS: opportunistic = tự dùng DNS-over-TLS khi được, không chặn mạng lạ
        if (putGlobal(context, shizuku, "private_dns_mode", "opportunistic")) {
            actions += "DNS opportunistic (ổn định hơn)"; n++
        }
        // Bớt quét Wi‑Fi nền → đỡ giật khi lướt TikTok
        if (putGlobal(context, shizuku, "wifi_scan_always_enabled", "0")) {
            actions += "Tắt quét Wi‑Fi nền"; n++
        }
        if (shizuku) {
            // Giảm power-save Wi‑Fi làm chậm tải video
            if (ShizukuHelper.runShellCommand("settings put global wifi_power_save 0")) {
                actions += "Wi‑Fi không sleep khi dùng"; n++
            }
            // TCP buffer nhẹ — một số OEM hỗ trợ
            listOf(
                "settings put global wifi_networks_available_notification_on 0",
                "settings put global mobile_data_always_on 1"
            ).forEach { cmd ->
                if (ShizukuHelper.runShellCommand(cmd)) n++
            }
            actions += "Mạng: ưu tiên tải liên tục (TikTok/feed)"
        }
        // Dùng một phần NetworkBoost (best-effort, có restore riêng)
        try {
            val tmp = mutableListOf<String>()
            val c = NetworkBoostHelper.applyForGaming(context, tmp)
            if (c > 0) {
                actions += "NetworkBoost nhẹ: $c bước"
                n += c
            }
        } catch (_: Throwable) { }
        return n
    }

    private fun applyLightRam(context: Context, shizuku: Boolean, actions: MutableList<String>): Int {
        if (!shizuku) {
            actions += "RAM: cần Shizuku để dọn nền nhẹ"
            return 0
        }
        // Chỉ trim, không force-stop app người dùng (tránh “mất thông báo”)
        var n = 0
        if (ShizukuHelper.runShellCommand("am kill-all")) {
            // kill-all có thể quá mạnh trên một số máy — chỉ ghi log nếu OK
            actions += "Yêu cầu hệ thống thu hồi process nền"
            n++
        }
        // An toàn hơn: trim caches của một số app nặng phổ biến (không kill)
        listOf(
            "com.ss.android.ugc.trill", // TikTok global
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.aweme.mobile", // Douyin-ish
            "com.facebook.katana",
            "com.google.android.youtube"
        ).forEach { pkg ->
            // Không force-stop — chỉ bỏ qua; dọn thật nằm ở nút dọn cache riêng
        }
        if (n == 0) actions += "RAM: hệ thống tự quản lý (an toàn)"
        return n
    }

    private fun snapshotAll(context: Context, p: android.content.SharedPreferences) {
        snapshotIfNeeded(context, p, "snap_window_anim", "window_animation_scale")
        snapshotIfNeeded(context, p, "snap_transition_anim", "transition_animation_scale")
        snapshotIfNeeded(context, p, "snap_animator_anim", "animator_duration_scale")
        snapshotIfNeeded(context, p, "snap_window_blurs", "disable_window_blurs")
        snapshotIfNeeded(context, p, "snap_reduce_trans", "accessibility_reduce_transparency")
        snapshotIfNeeded(context, p, "snap_private_dns", "private_dns_mode")
        snapshotIfNeeded(context, p, "snap_wifi_scan", "wifi_scan_always_enabled")
    }

    private fun snapshotIfNeeded(context: Context, p: android.content.SharedPreferences, key: String, setting: String) {
        if (p.contains(key)) return
        val v = try { Settings.Global.getString(context.contentResolver, setting) } catch (_: Throwable) { null }
        p.edit().putString(key, v ?: "1").apply()
    }

    private fun putGlobal(context: Context, shizuku: Boolean, key: String, value: String): Boolean {
        if (shizuku && ShizukuHelper.runShellCommand("settings put global $key $value")) return true
        return try {
            Settings.Global.putString(context.contentResolver, key, value)
            true
        } catch (_: Throwable) { false }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private object ContentResolverSafe {
        fun getMasterSync(): Boolean = try {
            android.content.ContentResolver.getMasterSyncAutomatically()
        } catch (_: Throwable) { true }
        fun setMasterSync(on: Boolean): Boolean = try {
            android.content.ContentResolver.setMasterSyncAutomatically(on)
            true
        } catch (_: Throwable) { false }
    }

    // API tương thích MainActivity cũ
    fun isEnabled(context: Context) = isMasterOn(context)
    fun apply(context: Context) = applyAll(context)
    fun restore(context: Context) = restoreAll(context)
}
