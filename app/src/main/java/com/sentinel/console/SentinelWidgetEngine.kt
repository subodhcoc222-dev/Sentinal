package com.sentinel.console

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews

object SentinelWidgetEngine {

    const val ACTION_REFRESH = "com.sentinel.console.WIDGET_REFRESH"
    const val ACTION_BIO_TAP = "com.sentinel.console.WIDGET_BIO_TAP"
    const val ACTION_MIST_TOGGLE = "com.sentinel.console.WIDGET_MIST_TOGGLE"
    const val ACTION_CANCEL_BIO_CONFIRM = "com.sentinel.console.WIDGET_CANCEL_BIO_CONFIRM"
    const val ACTION_AUTO_TICK = "com.sentinel.console.WIDGET_AUTO_TICK"

    private const val BIO_CONFIRM_WINDOW_MS = 5000L
    private const val ACTIVE_TICK_MS = 60_000L
    private const val STUDY_TICK_MS = 180_000L

    // Pure Dual-Tone Monochrome Palette
    private val COLOR_PURE_WHITE = Color.parseColor("#FFFFFF")
    private val COLOR_SOFT_WHITE = Color.parseColor("#E4E4E7")
    private val COLOR_SILVER = Color.parseColor("#A1A1AA")
    private val COLOR_MUTED_GRAY = Color.parseColor("#71717A")
    private val COLOR_DIM_GRAY = Color.parseColor("#52525B")
    private val COLOR_JET_BLACK = Color.parseColor("#09090B")

    fun hasAnyActiveWidgets(context: Context): Boolean {
        val mgr = AppWidgetManager.getInstance(context)
        val providers = arrayOf(
            CommandWidgetProvider::class.java,
            BreakRingWidgetProvider::class.java,
            DiffuserWidgetProvider::class.java,
            SlimDockWidgetProvider::class.java
        )
        return providers.any { cls ->
            mgr.getAppWidgetIds(ComponentName(context, cls)).isNotEmpty()
        }
    }

    fun handleBroadcastAction(
        context: Context,
        action: String,
        pendingResult: BroadcastReceiver.PendingResult
    ) {
        val appCtx = context.applicationContext
        SentinelNetClient.executor.execute {
            try {
                when (action) {
                    ACTION_CANCEL_BIO_CONFIRM -> {
                        SentinelWidgetStore.setBioConfirmWindow(appCtx, 0L)
                        updateAllWidgetsFromCache(appCtx)
                    }

                    ACTION_REFRESH, ACTION_AUTO_TICK -> {
                        val forceCfg = (action == ACTION_REFRESH)
                        SentinelNetClient.syncNowBlocking(
                            appCtx,
                            forceConfig = forceCfg,
                            allowRetry = (action == ACTION_REFRESH)
                        )
                        val snap = SentinelWidgetStore.loadSnapshot(appCtx)
                        updateAllWidgetsFromCache(appCtx)
                        scheduleSmartTick(appCtx, snap)
                    }

                    ACTION_BIO_TAP -> handleBioPassTapBlocking(appCtx)
                    ACTION_MIST_TOGGLE -> handleMistToggleBlocking(appCtx)
                }
            } catch (_: Exception) {
                try {
                    updateAllWidgetsFromCache(appCtx)
                } catch (_: Exception) {
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    fun refreshAllAsync(context: Context, forceConfig: Boolean = false) {
        val appCtx = context.applicationContext
        if (!hasAnyActiveWidgets(appCtx)) return
        SentinelNetClient.executor.execute {
            try {
                SentinelNetClient.syncNowBlocking(appCtx, forceConfig = forceConfig, allowRetry = false)
                val snap = SentinelWidgetStore.loadSnapshot(appCtx)
                updateAllWidgetsFromCache(appCtx)
                scheduleSmartTick(appCtx, snap)
            } catch (_: Exception) {
            }
        }
    }

    private fun handleBioPassTapBlocking(context: Context) {
        val snap = SentinelWidgetStore.loadSnapshot(context)

        if (snap.bioActive) {
            SentinelWidgetStore.setBioConfirmWindow(context, 0L)
            val res = SentinelNetClient.postCommandBlocking(context, "/api/bio/end")
            if (res.code == 200) {
                SentinelWidgetStore.setFeedbackMessage(context, "BIO ENDED")
            } else {
                SentinelWidgetStore.setFeedbackMessage(context, shortMsg(res.body, "END FAILED"))
            }
            SentinelNetClient.syncNowBlocking(context, forceConfig = false, allowRetry = false)
            val updated = SentinelWidgetStore.loadSnapshot(context)
            updateAllWidgetsFromCache(context)
            scheduleSmartTick(context, updated)
            return
        }

        if (snap.bioUsed) {
            SentinelWidgetStore.setFeedbackMessage(context, "USED • 12AM RESET")
            updateAllWidgetsFromCache(context)
            return
        }

        if (!SentinelWidgetStore.isBioConfirmPending(context)) {
            SentinelWidgetStore.setBioConfirmWindow(context, BIO_CONFIRM_WINDOW_MS)
            updateAllWidgetsFromCache(context)
            scheduleOneShotAction(context, ACTION_CANCEL_BIO_CONFIRM, 401, BIO_CONFIRM_WINDOW_MS)
            return
        }

        SentinelWidgetStore.setBioConfirmWindow(context, 0L)
        val res = SentinelNetClient.postCommandBlocking(context, "/api/bio/start")
        if (res.code == 200) {
            SentinelWidgetStore.setFeedbackMessage(context, "BIO LIVE (12M)")
        } else {
            val friendly = when {
                res.body.contains("seated", ignoreCase = true) -> "SIT AT DESK"
                res.body.contains("already used", ignoreCase = true) -> "USED TODAY"
                res.body.contains("active armed", ignoreCase = true) -> "NO ACTIVE SLOT"
                else -> shortMsg(res.body, "BIO BLOCKED")
            }
            SentinelWidgetStore.setFeedbackMessage(context, friendly)
        }
        SentinelNetClient.syncNowBlocking(context, forceConfig = false, allowRetry = false)
        val updated = SentinelWidgetStore.loadSnapshot(context)
        updateAllWidgetsFromCache(context)
        scheduleSmartTick(context, updated)
    }

    private fun handleMistToggleBlocking(context: Context) {
        val snap = SentinelWidgetStore.loadSnapshot(context)
        val targetState = if (snap.diffRunning) 0 else 1
        val res = SentinelNetClient.postCommandBlocking(
            context,
            "/api/diffuser/manual",
            "state=$targetState"
        )
        if (res.code == 200) {
            SentinelWidgetStore.setFeedbackMessage(
                context,
                if (targetState == 1) "MIST ON" else "MIST OFF"
            )
        } else {
            val friendly = if (res.body.contains("Disarmed", ignoreCase = true)) {
                "ARM IN APP"
            } else {
                shortMsg(res.body, "MIST FAILED")
            }
            SentinelWidgetStore.setFeedbackMessage(context, friendly)
        }
        SentinelNetClient.syncNowBlocking(context, forceConfig = false, allowRetry = false)
        val updated = SentinelWidgetStore.loadSnapshot(context)
        updateAllWidgetsFromCache(context)
        scheduleSmartTick(context, updated)
    }

    private fun shortMsg(raw: String, fallback: String): String {
        val clean = raw.trim().uppercase()
        if (clean.isEmpty()) return fallback
        return if (clean.length <= 20) clean else clean.substring(0, 19) + "…"
    }

    // --- ZERO-PERMISSION SMART ALARM SCHEDULER ---

    fun scheduleSmartTick(context: Context, snap: SentinelSnapshot) {
        if (!hasAnyActiveWidgets(context)) {
            cancelScheduledAction(context, ACTION_AUTO_TICK, 402)
            return
        }
        val delayMs = when {
            !snap.online -> 0L
            snap.isLiveCountdownMode() || snap.state == "ALARM_TRIGGERED" -> ACTIVE_TICK_MS
            snap.state == "STUDYING" || snap.diffRunning -> STUDY_TICK_MS
            else -> 0L
        }
        if (delayMs > 0L) {
            scheduleOneShotAction(context, ACTION_AUTO_TICK, 402, delayMs)
        } else {
            cancelScheduledAction(context, ACTION_AUTO_TICK, 402)
        }
    }

    private fun scheduleOneShotAction(
        context: Context,
        action: String,
        reqCode: Int,
        delayMs: Long
    ) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = buildActionPendingIntent(context, CommandWidgetProvider::class.java, action, reqCode)
            am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + delayMs, pi)
        } catch (_: Exception) {
        }
    }

    private fun cancelScheduledAction(context: Context, action: String, reqCode: Int) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = buildActionPendingIntent(context, CommandWidgetProvider::class.java, action, reqCode)
            am.cancel(pi)
        } catch (_: Exception) {
        }
    }

    // --- PER-INSTANCE ADAPTIVE RENDERER (SUPPORTS COMPACT RESIZING) ---

    fun updateAllWidgetsFromCache(context: Context) {
        val mgr = AppWidgetManager.getInstance(context)
        val snap = SentinelWidgetStore.loadSnapshot(context)
        val slots = SentinelWidgetStore.loadSlots(context)
        val bioConfirm = SentinelWidgetStore.isBioConfirmPending(context)
        val feedback = SentinelWidgetStore.getActiveFeedbackMessage(context)

        val cmdIds = mgr.getAppWidgetIds(ComponentName(context, CommandWidgetProvider::class.java))
        for (id in cmdIds) {
            val opts = mgr.getAppWidgetOptions(id)
            val views = buildCommandViews(context, snap, slots, bioConfirm, feedback, opts)
            mgr.updateAppWidget(id, views)
        }

        val brkIds = mgr.getAppWidgetIds(ComponentName(context, BreakRingWidgetProvider::class.java))
        for (id in brkIds) {
            val opts = mgr.getAppWidgetOptions(id)
            val views = buildBreakRingViews(context, snap, bioConfirm, feedback, opts)
            mgr.updateAppWidget(id, views)
        }

        val difIds = mgr.getAppWidgetIds(ComponentName(context, DiffuserWidgetProvider::class.java))
        for (id in difIds) {
            val opts = mgr.getAppWidgetOptions(id)
            val views = buildDiffuserViews(context, snap, feedback, opts)
            mgr.updateAppWidget(id, views)
        }

        val slimIds = mgr.getAppWidgetIds(ComponentName(context, SlimDockWidgetProvider::class.java))
        for (id in slimIds) {
            val opts = mgr.getAppWidgetOptions(id)
            val views = buildSlimDockViews(context, snap, slots, bioConfirm, opts)
            mgr.updateAppWidget(id, views)
        }
    }

    private fun openAppPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            100,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildActionPendingIntent(
        context: Context,
        receiverClass: Class<*>,
        action: String,
        reqCode: Int
    ): PendingIntent {
        val intent = Intent(context, receiverClass).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun isLiveSignal(snap: SentinelSnapshot): Boolean {
        return snap.online && !snap.sensorFault && (
            snap.radarPresent || snap.bioActive || snap.state == "ON_BREAK" || snap.pcRepay
            )
    }

    private fun isAlertSignal(snap: SentinelSnapshot): Boolean {
        return snap.online && (
            snap.sensorFault || snap.state == "ALARM_TRIGGERED" || (snap.pcPenSec > 0L && !snap.pcRepay)
            )
    }

    // 1) MONOCHROME COMMAND CARD (RESIZABLE 4x2 -> 3x1)
    private fun buildCommandViews(
        context: Context,
        snap: SentinelSnapshot,
        slots: List<SlotConfig>,
        bioConfirm: Boolean,
        feedback: String?,
        opts: Bundle
    ): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_command)
        val minH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 120)
        val isCompactHeight = minH in 1..104

        v.setViewVisibility(R.id.w_cmd_footer, if (isCompactHeight) View.GONE else View.VISIBLE)

        v.setOnClickPendingIntent(R.id.w_cmd_root, openAppPendingIntent(context))
        v.setOnClickPendingIntent(
            R.id.w_cmd_refresh,
            buildActionPendingIntent(context, CommandWidgetProvider::class.java, ACTION_REFRESH, 201)
        )
        v.setOnClickPendingIntent(
            R.id.w_cmd_btn_bio,
            buildActionPendingIntent(context, CommandWidgetProvider::class.java, ACTION_BIO_TAP, 202)
        )
        v.setOnClickPendingIntent(
            R.id.w_cmd_btn_mist,
            buildActionPendingIntent(context, CommandWidgetProvider::class.java, ACTION_MIST_TOGGLE, 203)
        )

        v.setImageViewBitmap(
            R.id.w_cmd_dot,
            SentinelRingRenderer.renderStatusDot(isLiveSignal(snap), isAlertSignal(snap))
        )

        val headerTitle = when {
            !snap.hasData -> "SENTINEL • SYNC"
            !snap.online -> "SENTINEL • OFFLINE"
            snap.pcPenSec > 0L -> if (snap.pcRepay) "DEBT • REPAYING" else "DEBT • AWAY"
            snap.bioActive -> "BIO PASS • LIVE"
            snap.state == "ALARM_TRIGGERED" -> "ALARM • RETURN"
            snap.state == "ON_BREAK" -> if (snap.graceActive) "GRACE • LIVE" else "ON BREAK"
            snap.emActive -> "EMERGENCY PASS"
            snap.pwr == 2 -> "PAUSED"
            snap.slotIdx >= 0 -> "SLOT ${snap.slotIdx + 1} • ACTIVE"
            else -> "STANDBY"
        }
        v.setTextViewText(R.id.w_cmd_header, headerTitle)
        v.setTextViewText(
            R.id.w_cmd_timing,
            if (snap.online) SentinelWidgetStore.computeSlotTimingLabel(slots, snap) else "NO WI-FI"
        )

        // Bar 1: Duty Block (or Debt Repayment) — Pure White/Silver Gradient
        if (snap.pcPenSec > 0L) {
            val tot = snap.activeCountdownMaxSec()
            val rem = snap.activeCountdownRemSec()
            val doneFrac = ((tot - rem).toFloat() / tot.toFloat()).coerceIn(0f, 1f)
            v.setTextViewText(R.id.w_cmd_duty_lbl, "STUDY DEBT")
            v.setTextViewText(R.id.w_cmd_duty_val, SentinelWidgetStore.formatMMSS(rem))
            v.setImageViewBitmap(
                R.id.w_cmd_duty_bar,
                SentinelRingRenderer.renderCapsuleBar(doneFrac, COLOR_SILVER, COLOR_PURE_WHITE)
            )
        } else {
            val dutyFrac = if (snap.targetSec > 0L) {
                (snap.studySec.toFloat() / snap.targetSec.toFloat()).coerceIn(0f, 1f)
            } else 0f
            v.setTextViewText(R.id.w_cmd_duty_lbl, "DUTY")
            v.setTextViewText(
                R.id.w_cmd_duty_val,
                "${SentinelWidgetStore.formatMinOnly(snap.studySec)} / ${SentinelWidgetStore.formatMinOnly(snap.targetSec)}"
            )
            v.setImageViewBitmap(
                R.id.w_cmd_duty_bar,
                SentinelRingRenderer.renderCapsuleBar(dutyFrac, COLOR_SILVER, COLOR_PURE_WHITE)
            )
        }

        // Bar 2: Break Bank / Live Countdown
        val liveCount = snap.isLiveCountdownMode() && snap.online
        if (liveCount) {
            val rem = snap.activeCountdownRemSec()
            val maxSec = snap.activeCountdownMaxSec()
            val frac = (rem.toFloat() / maxSec.toFloat()).coerceIn(0f, 1f)
            val label = when {
                snap.pcPenSec > 0L -> "REMAINING"
                snap.bioActive -> "BIO PASS"
                snap.emActive -> "EMERG"
                snap.graceActive -> "GRACE"
                else -> "BREAK"
            }
            v.setTextViewText(R.id.w_cmd_break_lbl, label)
            v.setViewVisibility(R.id.w_cmd_break_val, View.GONE)
            v.setViewVisibility(R.id.w_cmd_break_chrono, View.VISIBLE)
            val ticking = (snap.pcPenSec > 0L && snap.pcRepay) || snap.bioActive || snap.emActive || (snap.state == "ON_BREAK" && !snap.radarPresent)
            v.setChronometer(
                R.id.w_cmd_break_chrono,
                SystemClock.elapsedRealtime() + rem * 1000L,
                null,
                ticking
            )
            v.setChronometerCountDown(R.id.w_cmd_break_chrono, true)
            v.setImageViewBitmap(
                R.id.w_cmd_break_bar,
                SentinelRingRenderer.renderCapsuleBar(frac, COLOR_MUTED_GRAY, COLOR_PURE_WHITE)
            )
        } else {
            val bankFrac = if (snap.quotaTotSec > 0L) {
                (snap.quotaRemSec.toFloat() / snap.quotaTotSec.toFloat()).coerceIn(0f, 1f)
            } else 0f
            val lbl = if (snap.exitLocked && snap.state == "STUDYING") "LOCKED" else "BREAK"
            v.setTextViewText(R.id.w_cmd_break_lbl, lbl)
            v.setViewVisibility(R.id.w_cmd_break_chrono, View.GONE)
            v.setChronometer(R.id.w_cmd_break_chrono, SystemClock.elapsedRealtime(), null, false)
            v.setViewVisibility(R.id.w_cmd_break_val, View.VISIBLE)
            v.setTextViewText(
                R.id.w_cmd_break_val,
                "${SentinelWidgetStore.formatMinOnly(snap.curBreakSec)} • ${SentinelWidgetStore.formatMinOnly(snap.quotaRemSec)}"
            )
            val sCol = if (snap.exitLocked) COLOR_DIM_GRAY else COLOR_MUTED_GRAY
            val eCol = if (snap.exitLocked) COLOR_SILVER else COLOR_PURE_WHITE
            v.setImageViewBitmap(
                R.id.w_cmd_break_bar,
                SentinelRingRenderer.renderCapsuleBar(bankFrac, sCol, eCol)
            )
        }

        // Footer: Today Focus + Monochrome Action Pills
        if (!feedback.isNullOrBlank()) {
            v.setTextViewText(R.id.w_cmd_focus, feedback)
            v.setTextColor(R.id.w_cmd_focus, COLOR_PURE_WHITE)
        } else {
            val eff = snap.focusPercent()
            val effStr = if (eff >= 0) "$eff%" else "--%"
            v.setTextViewText(
                R.id.w_cmd_focus,
                "${SentinelWidgetStore.formatHM(snap.todayStudySec)} • $effStr"
            )
            v.setTextColor(R.id.w_cmd_focus, COLOR_SILVER)
        }

        applyBioButtonStyle(v, R.id.w_cmd_btn_bio, snap, bioConfirm, compact = false)

        if (snap.diffRunning) {
            v.setTextViewText(R.id.w_cmd_btn_mist, "MIST ON")
            v.setInt(R.id.w_cmd_btn_mist, "setBackgroundResource", R.drawable.widget_pill_active)
            v.setTextColor(R.id.w_cmd_btn_mist, COLOR_JET_BLACK)
        } else {
            v.setTextViewText(R.id.w_cmd_btn_mist, "MIST")
            v.setInt(R.id.w_cmd_btn_mist, "setBackgroundResource", R.drawable.widget_pill_neutral)
            v.setTextColor(R.id.w_cmd_btn_mist, COLOR_SOFT_WHITE)
        }

        return v
    }

    // 2) ARTISTIC MONOCHROME BREAK RING (RESIZABLE DOWN TO 1x1 / COMPACT 2x2)
    private fun buildBreakRingViews(
        context: Context,
        snap: SentinelSnapshot,
        bioConfirm: Boolean,
        feedback: String?,
        opts: Bundle
    ): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_break_ring)
        val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 140)
        val minH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 140)
        val ultraTiny = (minH in 1..89) || (minW in 1..89)
        val compact = (minH in 1..126)

        v.setViewVisibility(R.id.w_brk_top_bar, if (ultraTiny) View.GONE else View.VISIBLE)
        v.setViewVisibility(R.id.w_brk_btn_bio, if (compact) View.GONE else View.VISIBLE)
        v.setTextViewTextSize(
            R.id.w_brk_value,
            TypedValue.COMPLEX_UNIT_SP,
            if (ultraTiny) 13f else if (compact) 15f else 17f
        )
        v.setTextViewTextSize(
            R.id.w_brk_chrono,
            TypedValue.COMPLEX_UNIT_SP,
            if (ultraTiny) 13f else if (compact) 15f else 17f
        )

        v.setOnClickPendingIntent(R.id.w_brk_root, openAppPendingIntent(context))
        v.setOnClickPendingIntent(
            R.id.w_brk_refresh,
            buildActionPendingIntent(context, BreakRingWidgetProvider::class.java, ACTION_REFRESH, 211)
        )
        v.setOnClickPendingIntent(
            R.id.w_brk_btn_bio,
            buildActionPendingIntent(context, BreakRingWidgetProvider::class.java, ACTION_BIO_TAP, 212)
        )

        val tag = when {
            !snap.online -> "OFFLINE"
            snap.pcPenSec > 0L -> "DEBT"
            snap.bioActive -> "BIO"
            snap.slotIdx >= 0 -> "SLOT ${snap.slotIdx + 1}"
            else -> "STANDBY"
        }
        v.setTextViewText(R.id.w_brk_slot_tag, tag)

        val liveCount = snap.isLiveCountdownMode() && snap.online
        val frac: Float
        val subText: String
        val isDim: Boolean

        if (liveCount) {
            val rem = snap.activeCountdownRemSec()
            val maxSec = snap.activeCountdownMaxSec()
            frac = (rem.toFloat() / maxSec.toFloat()).coerceIn(0f, 1f)
            isDim = false

            v.setViewVisibility(R.id.w_brk_value, View.GONE)
            v.setViewVisibility(R.id.w_brk_chrono, View.VISIBLE)
            val ticking = (snap.pcPenSec > 0L && snap.pcRepay) || snap.bioActive || snap.emActive || (snap.state == "ON_BREAK" && !snap.radarPresent)
            v.setChronometer(
                R.id.w_brk_chrono,
                SystemClock.elapsedRealtime() + rem * 1000L,
                null,
                ticking
            )
            v.setChronometerCountDown(R.id.w_brk_chrono, true)

            subText = when {
                snap.pcPenSec > 0L -> if (snap.pcRepay) "REPAYING" else "DEBT AWAY"
                snap.bioActive -> "BIO LIVE"
                snap.graceActive -> "GRACE"
                else -> "BREAK LEFT"
            }
        } else {
            v.setViewVisibility(R.id.w_brk_chrono, View.GONE)
            v.setChronometer(R.id.w_brk_chrono, SystemClock.elapsedRealtime(), null, false)
            v.setViewVisibility(R.id.w_brk_value, View.VISIBLE)

            frac = if (snap.quotaTotSec > 0L) {
                (snap.quotaRemSec.toFloat() / snap.quotaTotSec.toFloat()).coerceIn(0f, 1f)
            } else 0f

            val displaySec = if (snap.curBreakSec > 0L) snap.curBreakSec else snap.quotaRemSec
            v.setTextViewText(R.id.w_brk_value, SentinelWidgetStore.formatMMSS(displaySec))

            isDim = !snap.online || (snap.exitLocked && snap.state == "STUDYING")
            subText = when {
                !snap.online -> "OFFLINE"
                snap.exitLocked && snap.state == "STUDYING" -> "LOCKED"
                snap.curBreakSec > 0L -> "EARNED"
                else -> "BANK LEFT"
            }
        }

        v.setImageViewBitmap(
            R.id.w_brk_ring,
            SentinelRingRenderer.renderCircularRing(
                progress = frac,
                startColor = if (isDim) COLOR_DIM_GRAY else COLOR_SILVER,
                endColor = if (isDim) COLOR_SILVER else COLOR_PURE_WHITE,
                isDimmed = isDim
            )
        )
        v.setTextViewText(R.id.w_brk_sub, feedback ?: subText)
        applyBioButtonStyle(v, R.id.w_brk_btn_bio, snap, bioConfirm, compact = false)

        return v
    }

    // 3) ARTISTIC MONOCHROME DIFFUSER RING (RESIZABLE DOWN TO 1x1 / COMPACT 2x2)
    private fun buildDiffuserViews(
        context: Context,
        snap: SentinelSnapshot,
        feedback: String?,
        opts: Bundle
    ): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_diffuser)
        val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 140)
        val minH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 140)
        val ultraTiny = (minH in 1..89) || (minW in 1..89)
        val compact = (minH in 1..126)

        v.setViewVisibility(R.id.w_dif_top_bar, if (ultraTiny) View.GONE else View.VISIBLE)
        v.setViewVisibility(R.id.w_dif_btn_mist, if (compact) View.GONE else View.VISIBLE)
        v.setTextViewTextSize(
            R.id.w_dif_ml,
            TypedValue.COMPLEX_UNIT_SP,
            if (ultraTiny) 12.5f else if (compact) 14.5f else 16f
        )

        v.setOnClickPendingIntent(R.id.w_dif_root, openAppPendingIntent(context))
        v.setOnClickPendingIntent(
            R.id.w_dif_refresh,
            buildActionPendingIntent(context, DiffuserWidgetProvider::class.java, ACTION_REFRESH, 221)
        )
        v.setOnClickPendingIntent(
            R.id.w_dif_btn_mist,
            buildActionPendingIntent(context, DiffuserWidgetProvider::class.java, ACTION_MIST_TOGGLE, 222)
        )

        val ml = snap.diffMl.coerceIn(0f, 200f)
        val frac = (ml / 200f).coerceIn(0f, 1f)
        val isDim = !snap.online || !snap.diffMaster || ml <= 20f

        v.setImageViewBitmap(
            R.id.w_dif_ring,
            SentinelRingRenderer.renderCircularRing(
                progress = frac,
                startColor = if (isDim) COLOR_DIM_GRAY else COLOR_SILVER,
                endColor = if (isDim) COLOR_SILVER else COLOR_PURE_WHITE,
                isDimmed = isDim
            )
        )
        v.setTextViewText(R.id.w_dif_ml, "${ml.toInt()} ml")

        val statusTxt = feedback ?: when {
            !snap.online -> "OFFLINE"
            !snap.diffMaster -> "DISARMED"
            ml <= 20f -> "LOW WATER"
            snap.diffRunning -> "MIST ${snap.diffRemSec}s"
            snap.diffMode == 1 -> "AUTO"
            else -> "MANUAL"
        }
        v.setTextViewText(R.id.w_dif_status, statusTxt)

        if (snap.diffRunning) {
            v.setTextViewText(R.id.w_dif_btn_mist, "STOP MIST")
            v.setInt(R.id.w_dif_btn_mist, "setBackgroundResource", R.drawable.widget_pill_active)
            v.setTextColor(R.id.w_dif_btn_mist, COLOR_JET_BLACK)
        } else {
            v.setTextViewText(R.id.w_dif_btn_mist, "START MIST")
            v.setInt(R.id.w_dif_btn_mist, "setBackgroundResource", R.drawable.widget_pill_neutral)
            v.setTextColor(R.id.w_dif_btn_mist, COLOR_SOFT_WHITE)
        }

        return v
    }

    // 4) ULTRA-SLIM MONOCHROME DOCK (RESIZABLE 4x1 -> 2x1)
    private fun buildSlimDockViews(
        context: Context,
        snap: SentinelSnapshot,
        slots: List<SlotConfig>,
        bioConfirm: Boolean,
        opts: Bundle
    ): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_slim_dock)
        val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
        val narrow = minW in 1..185

        v.setViewVisibility(R.id.w_slim_slot, if (narrow) View.GONE else View.VISIBLE)

        v.setOnClickPendingIntent(R.id.w_slim_root, openAppPendingIntent(context))
        v.setOnClickPendingIntent(
            R.id.w_slim_btn_bio,
            buildActionPendingIntent(context, SlimDockWidgetProvider::class.java, ACTION_BIO_TAP, 231)
        )
        v.setOnClickPendingIntent(
            R.id.w_slim_refresh,
            buildActionPendingIntent(context, SlimDockWidgetProvider::class.java, ACTION_REFRESH, 232)
        )

        v.setImageViewBitmap(
            R.id.w_slim_dot,
            SentinelRingRenderer.renderStatusDot(isLiveSignal(snap), isAlertSignal(snap))
        )

        val stateTxt = when {
            !snap.online -> "OFFLINE"
            snap.pcPenSec > 0L -> "DEBT"
            snap.bioActive -> "BIO"
            snap.state == "ALARM_TRIGGERED" -> "ALARM"
            snap.state == "ON_BREAK" -> "BREAK"
            snap.radarPresent -> "AT DESK"
            else -> "AWAY"
        }
        v.setTextViewText(R.id.w_slim_state, stateTxt)
        v.setTextColor(
            R.id.w_slim_state,
            if (isLiveSignal(snap) || isAlertSignal(snap)) COLOR_PURE_WHITE else COLOR_SILVER
        )

        val slotTxt = if (snap.slotIdx >= 0) {
            "S${snap.slotIdx + 1} • ${SentinelWidgetStore.computeSlotTimingLabel(slots, snap).replace("Ends ", "")}"
        } else {
            SentinelWidgetStore.computeSlotTimingLabel(slots, snap)
        }
        v.setTextViewText(R.id.w_slim_slot, slotTxt)

        if (snap.isLiveCountdownMode() && snap.online) {
            val rem = snap.activeCountdownRemSec()
            v.setViewVisibility(R.id.w_slim_break, View.GONE)
            v.setViewVisibility(R.id.w_slim_chrono, View.VISIBLE)
            val ticking = (snap.pcPenSec > 0L && snap.pcRepay) || snap.bioActive || snap.emActive || (snap.state == "ON_BREAK" && !snap.radarPresent)
            v.setChronometer(
                R.id.w_slim_chrono,
                SystemClock.elapsedRealtime() + rem * 1000L,
                null,
                ticking
            )
            v.setChronometerCountDown(R.id.w_slim_chrono, true)
        } else {
            v.setViewVisibility(R.id.w_slim_chrono, View.GONE)
            v.setChronometer(R.id.w_slim_chrono, SystemClock.elapsedRealtime(), null, false)
            v.setViewVisibility(R.id.w_slim_break, View.VISIBLE)
            v.setTextViewText(R.id.w_slim_break, SentinelWidgetStore.formatMinOnly(snap.curBreakSec))
        }

        applyBioButtonStyle(v, R.id.w_slim_btn_bio, snap, bioConfirm, compact = true)
        return v
    }

    private fun applyBioButtonStyle(
        v: RemoteViews,
        viewId: Int,
        snap: SentinelSnapshot,
        bioConfirm: Boolean,
        compact: Boolean
    ) {
        when {
            snap.bioActive -> {
                v.setTextViewText(viewId, if (compact) "END" else "END PASS")
                v.setInt(viewId, "setBackgroundResource", R.drawable.widget_pill_active)
                v.setTextColor(viewId, COLOR_JET_BLACK)
            }
            bioConfirm -> {
                v.setTextViewText(viewId, if (compact) "YES?" else "CONFIRM?")
                v.setInt(viewId, "setBackgroundResource", R.drawable.widget_pill_confirm)
                v.setTextColor(viewId, COLOR_JET_BLACK)
            }
            snap.bioUsed -> {
                v.setTextViewText(viewId, if (compact) "USED" else "BIO USED")
                v.setInt(viewId, "setBackgroundResource", R.drawable.widget_pill_danger)
                v.setTextColor(viewId, COLOR_DIM_GRAY)
            }
            else -> {
                v.setTextViewText(viewId, if (compact) "BIO" else "BIO PASS")
                v.setInt(viewId, "setBackgroundResource", R.drawable.widget_pill_bio)
                v.setTextColor(viewId, COLOR_SOFT_WHITE)
            }
        }
    }
}
