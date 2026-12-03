package com.sentinel.console

import android.content.Context
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

data class SlotConfig(
    val enabled: Boolean,
    val startH: Int,
    val startM: Int,
    val endH: Int,
    val endM: Int,
    val targetSec: Long,
    val rewardSec: Long,
    val walletTotSec: Long,
    val days: BooleanArray
)

data class SentinelSnapshot(
    val online: Boolean = false,
    val hasData: Boolean = false,
    val host: String = "192.168.1.222",
    val syncEpochMs: Long = 0L,
    val radarPresent: Boolean = false,
    val pwr: Int = 1,
    val state: String = "OFF-SLOT",
    val slotIdx: Int = -1,
    val sensorFault: Boolean = false,
    val totpLocked: Boolean = true,
    val pcPenSec: Long = 0L,
    val pcTotSec: Long = 0L,
    val pcRepay: Boolean = false,
    val emActive: Boolean = false,
    val emRemSec: Long = 0L,
    val bioActive: Boolean = false,
    val bioUsed: Boolean = false,
    val bioRemSec: Long = 0L,
    val bioLeftDesk: Boolean = false,
    val todayStudySec: Long = 0L,
    val todayAwaySec: Long = 0L,
    val todayAlarms: Int = 0,
    val testOverride: Boolean = false,
    val studySec: Long = 0L,
    val targetSec: Long = 0L,
    val curBreakSec: Long = 0L,
    val quotaRemSec: Long = 0L,
    val quotaTotSec: Long = 0L,
    val exitLocked: Boolean = false,
    val graceActive: Boolean = false,
    val graceRemSec: Long = 0L,
    val diffMaster: Boolean = false,
    val diffMl: Float = 0f,
    val diffMode: Int = 0,
    val diffRunning: Boolean = false,
    val diffRemSec: Long = 0L
) {
    fun focusPercent(): Int {
        val total = todayStudySec + todayAwaySec
        return if (total > 0L) ((todayStudySec * 100.0) / total).roundToInt() else -1
    }

    fun isLiveCountdownMode(): Boolean {
        return bioActive || pcPenSec > 0L || emActive || (state == "ON_BREAK")
    }

    fun activeCountdownRemSec(): Long {
        val raw = when {
            pcPenSec > 0L -> pcPenSec
            bioActive -> bioRemSec
            emActive -> emRemSec
            state == "ON_BREAK" -> if (graceActive) graceRemSec else curBreakSec
            else -> 0L
        }
        if (raw <= 0L || syncEpochMs <= 0L) return raw
        val elapsedSec = max(0L, (System.currentTimeMillis() - syncEpochMs) / 1000L)
        val shouldTick = (pcPenSec > 0L && pcRepay) || bioActive || emActive || (state == "ON_BREAK" && !radarPresent)
        return if (shouldTick) max(0L, raw - elapsedSec) else raw
    }

    fun activeCountdownMaxSec(): Long {
        return when {
            pcPenSec > 0L -> max(1L, max(pcTotSec, pcPenSec))
            bioActive -> 720L
            emActive -> 10800L
            state == "ON_BREAK" -> if (graceActive) 300L else max(1L, max(quotaTotSec, curBreakSec))
            else -> max(1L, quotaTotSec)
        }
    }

    fun canStartBioPass(): Boolean {
        return online &&
            totpLocked &&
            pwr == 1 &&
            slotIdx >= 0 &&
            !bioActive &&
            !bioUsed &&
            !emActive &&
            pcPenSec == 0L &&
            !testOverride &&
            !sensorFault &&
            state != "ALARM_TRIGGERED"
    }
}

object SentinelWidgetStore {
    private const val PREFS = "sentinel_widget_cache"
    private const val K_STATUS_JSON = "status_json"
    private const val K_CONFIG_JSON = "config_json"
    private const val K_STATUS_TS = "status_ts"
    private const val K_CONFIG_TS = "config_ts"
    private const val K_ONLINE = "online"
    private const val K_FAIL_STRIKES = "fail_strikes"
    private const val K_HOST = "host"
    private const val K_BIO_CONFIRM_EXP = "bio_confirm_exp"
    private const val K_FEEDBACK_MSG = "feedback_msg"
    private const val K_FEEDBACK_EXP = "feedback_exp"

    private const val CONFIG_STALE_MS = 15L * 60L * 1000L
    private const val OFFLINE_STRIKE_THRESHOLD = 3

    fun saveStatus(context: Context, json: String, host: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_STATUS_JSON, json)
            .putLong(K_STATUS_TS, System.currentTimeMillis())
            .putBoolean(K_ONLINE, true)
            .putInt(K_FAIL_STRIKES, 0)
            .putString(K_HOST, host)
            .apply()
    }

    /**
     * 3-Strike Offline Shield: brief 1-2s Wi-Fi/router blips never flash OFFLINE.
     * Only marks offline after 3 consecutive failed sync cycles.
     */
    fun recordSyncFailure(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val strikes = prefs.getInt(K_FAIL_STRIKES, 0) + 1
        val editor = prefs.edit().putInt(K_FAIL_STRIKES, strikes)
        if (strikes >= OFFLINE_STRIKE_THRESHOLD) {
            editor.putBoolean(K_ONLINE, false)
        }
        editor.apply()
    }

    fun markOffline(context: Context) {
        recordSyncFailure(context)
    }

    /**
     * Immediate offline marker used ONLY when Wi-Fi interface is completely disconnected.
     */
    fun markOfflineHard(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(K_FAIL_STRIKES, OFFLINE_STRIKE_THRESHOLD)
            .putBoolean(K_ONLINE, false)
            .apply()
    }

    fun saveConfig(context: Context, json: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_CONFIG_JSON, json)
            .putLong(K_CONFIG_TS, System.currentTimeMillis())
            .apply()
    }

    fun isConfigStale(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(K_CONFIG_JSON, null)
        val ts = prefs.getLong(K_CONFIG_TS, 0L)
        return raw.isNullOrBlank() || (System.currentTimeMillis() - ts) > CONFIG_STALE_MS
    }

    fun setBioConfirmWindow(context: Context, durationMs: Long) {
        val exp = if (durationMs > 0L) System.currentTimeMillis() + durationMs else 0L
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(K_BIO_CONFIRM_EXP, exp)
            .apply()
    }

    fun isBioConfirmPending(context: Context): Boolean {
        val exp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(K_BIO_CONFIRM_EXP, 0L)
        return exp > System.currentTimeMillis()
    }

    fun setFeedbackMessage(context: Context, msg: String, durationMs: Long = 4500L) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_FEEDBACK_MSG, msg)
            .putLong(K_FEEDBACK_EXP, System.currentTimeMillis() + durationMs)
            .apply()
    }

    fun getActiveFeedbackMessage(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val exp = prefs.getLong(K_FEEDBACK_EXP, 0L)
        if (exp <= System.currentTimeMillis()) return null
        return prefs.getString(K_FEEDBACK_MSG, null)
    }

    fun loadSnapshot(context: Context): SentinelSnapshot {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(K_STATUS_JSON, null) ?: return SentinelSnapshot(
            online = false,
            hasData = false
        )
        val online = prefs.getBoolean(K_ONLINE, false)
        val syncTs = prefs.getLong(K_STATUS_TS, 0L)
        val host = prefs.getString(K_HOST, "192.168.1.222") ?: "192.168.1.222"

        return try {
            val j = JSONObject(raw)
            SentinelSnapshot(
                online = online,
                hasData = true,
                host = host,
                syncEpochMs = syncTs,
                radarPresent = j.optInt("radar", 0) == 1,
                pwr = j.optInt("pwr", 1),
                state = j.optString("state", "OFF-SLOT"),
                slotIdx = j.optInt("slot_idx", -1),
                sensorFault = j.optInt("sensor_fault", 0) == 1,
                totpLocked = j.optInt("totp_lock", 1) == 1,
                pcPenSec = j.optLong("pc_pen", 0L),
                pcTotSec = j.optLong("pc_tot", 0L),
                pcRepay = j.optInt("pc_repay", 0) == 1,
                emActive = j.optInt("em_act", 0) == 1,
                emRemSec = j.optLong("em_rem", 0L),
                bioActive = j.optInt("bio_act", 0) == 1,
                bioUsed = j.optInt("bio_used", 0) == 1,
                bioRemSec = j.optLong("bio_rem", 0L),
                bioLeftDesk = j.optInt("bio_left", 0) == 1,
                todayStudySec = j.optLong("t_std", 0L),
                todayAwaySec = j.optLong("t_awy", 0L),
                todayAlarms = j.optInt("t_alm", 0),
                testOverride = j.optInt("test_ovr", 0) == 1,
                studySec = j.optLong("study", 0L),
                targetSec = j.optLong("target", 0L),
                curBreakSec = j.optLong("cur_break", 0L),
                quotaRemSec = j.optLong("quota_rem", 0L),
                quotaTotSec = j.optLong("quota_tot", 0L),
                exitLocked = j.optBoolean("exit_locked", false),
                graceActive = j.optInt("grace_act", 0) == 1,
                graceRemSec = j.optLong("grace_rem", 0L),
                diffMaster = j.optInt("df_master", 0) == 1,
                diffMl = j.optDouble("df_ml", 0.0).toFloat(),
                diffMode = j.optInt("df_mode", 0),
                diffRunning = j.optInt("df_running", 0) == 1,
                diffRemSec = j.optLong("df_rem", 0L)
            )
        } catch (_: Exception) {
            SentinelSnapshot(online = false, hasData = false)
        }
    }

    fun loadSlots(context: Context): List<SlotConfig> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(K_CONFIG_JSON, null) ?: return emptyList()
        return try {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("slots") ?: return emptyList()
            val list = ArrayList<SlotConfig>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val dArr = obj.optJSONArray("days")
                val days = BooleanArray(7) { idx -> dArr?.optBoolean(idx, false) ?: false }
                list.add(
                    SlotConfig(
                        enabled = obj.optBoolean("en", false),
                        startH = obj.optInt("sh", 0),
                        startM = obj.optInt("sm", 0),
                        endH = obj.optInt("eh", 0),
                        endM = obj.optInt("em", 0),
                        targetSec = obj.optLong("tg", 2700L),
                        rewardSec = obj.optLong("rw", 300L),
                        walletTotSec = obj.optLong("wl", 3600L),
                        days = days
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun computeSlotTimingLabel(slots: List<SlotConfig>, snap: SentinelSnapshot): String {
        if (!snap.hasData) return "Tap sync"
        if (snap.pwr == 2) return "Paused"
        if (slots.isEmpty()) {
            return if (snap.slotIdx >= 0) "Slot ${snap.slotIdx + 1}" else "Off-Slot"
        }

        val cal = Calendar.getInstance()
        val wday = cal.get(Calendar.DAY_OF_WEEK) - 1
        val curMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

        if (snap.slotIdx in slots.indices) {
            val sl = slots[snap.slotIdx]
            val remMin = max(0, (sl.endH * 60 + sl.endM) - curMin)
            return "Ends ${formatMinutesCompact(remMin)}"
        }

        var bestDiff = Int.MAX_VALUE
        var bestSlotNum = -1
        for (i in slots.indices) {
            val sl = slots[i]
            if (!sl.enabled || !sl.days[wday]) continue
            val sMin = sl.startH * 60 + sl.startM
            if (sMin > curMin && (sMin - curMin) < bestDiff) {
                bestDiff = sMin - curMin
                bestSlotNum = i + 1
            }
        }
        if (bestSlotNum != -1) {
            return "S$bestSlotNum in ${formatMinutesCompact(bestDiff)}"
        }

        val tomDay = (wday + 1) % 7
        for (i in slots.indices) {
            val sl = slots[i]
            if (!sl.enabled || !sl.days[tomDay]) continue
            val diff = (1440 - curMin) + (sl.startH * 60 + sl.startM)
            if (diff < bestDiff) {
                bestDiff = diff
                bestSlotNum = i + 1
            }
        }
        return if (bestSlotNum != -1) {
            "S$bestSlotNum in ${formatMinutesCompact(bestDiff)}"
        } else {
            "No Slots"
        }
    }

    fun formatMinutesCompact(totalMin: Int): String {
        val h = totalMin / 60
        val m = totalMin % 60
        return if (h > 0) "${h}h ${m}m" else "${m}m"
    }

    fun formatMinOnly(sec: Long): String {
        val m = max(0L, sec) / 60L
        val s = max(0L, sec) % 60L
        return if (m == 0L && s > 0L) "${s}s" else "${m}m"
    }

    fun formatHM(sec: Long): String {
        val h = max(0L, sec) / 3600L
        val m = (max(0L, sec) % 3600L) / 60L
        return String.format(Locale.US, "%dh %02dm", h, m)
    }

    fun formatMMSS(sec: Long): String {
        val s = max(0L, sec)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val r = s % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, r)
        } else {
            String.format(Locale.US, "%02d:%02d", m, r)
        }
    }
}
