package com.sentinel.console

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews

object SentinelWidgetEngine {

    const val ACTION_REFRESH = "com.sentinel.console.WIDGET_REFRESH"
    const val ACTION_BIO_TAP = "com.sentinel.console.WIDGET_BIO_TAP"
    const val ACTION_MIST_TOGGLE = "com.sentinel.console.WIDGET_MIST_TOGGLE"
    const val ACTION_CANCEL_BIO_CONFIRM = "com.sentinel.console.WIDGET_CANCEL_BIO_CONFIRM"
    const val ACTION_AUTO_TICK = "com.sentinel.console.WIDGET_AUTO_TICK"

    private const val BIO_CONFIRM_WINDOW_MS = 5000L
    private const val ACTIVE_TICK_MS = 60_000L     // 60s bar/ring sync during Break / Bio / Debt
    private const val STUDY_TICK_MS = 180_000L     // 3m silent sync during Studying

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

                    ACTION_BIO_TAP -> {
                        handleBioPassTapBlocking(appCtx)
                    }

                    ACTION_MIST_TOGGLE -> {
                        handleMistToggleBlocking(appCtx)
                    }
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

        // If Bio Pass is already live -> end it immediately
        if (snap.bioActive) {
            SentinelWidgetStore.setBioConfirmWindow(context, 0L)
            val res = SentinelNetClient.postCommandBlocking(context, "/api/bio/end")
            if (res.code == 200) {
                SentinelWidgetStore.setFeedbackMessage(context, "Bio Pass Ended")
            } else {
                SentinelWidgetStore.setFeedbackMessage(context, shortMsg(res.body, "End Failed"))
            }
            SentinelNetClient.syncNowBlocking(context, forceConfig = false, allowRetry = false)
            val updated = SentinelWidgetStore.loadSnapshot(context)
            updateAllWidgetsFromCache(context)
            scheduleSmartTick(context, updated)
            return
        }

        // If already used today -> show short notice
        if (snap.bioUsed) {
            SentinelWidgetStore.setFeedbackMessage(context, "Bio Pass Used (Resets 12AM)")
            updateAllWidgetsFromCache(context)
            return
        }

        // 2-Tap Accidental Guard: 1st tap arms 5-second amber CONFIRM window
        if (!SentinelWidgetStore.isBioConfirmPending(context)) {
            SentinelWidgetStore.setBioConfirmWindow(context, BIO_CONFIRM_WINDOW_MS)
            updateAllWidgetsFromCache(context)
            scheduleOneShotAction(context, ACTION_CANCEL_BIO_CONFIRM, 401, BIO_CONFIRM_WINDOW_MS)
            return
        }

        // 2nd tap within 5 seconds -> fire /api/bio/start
        SentinelWidgetStore.setBioConfirmWindow(context, 0L)
        val res = SentinelNetClient.postCommandBlocking(context, "/api/bio/start")
        if (res.code == 200) {
            SentinelWidgetStore.setFeedbackMessage(context, "Bio Pass Started (12m)")
        } else {
            val friendly = when {
                res.body.contains("seated", ignoreCase = true) -> "Sit at Desk first"
                res.body.contains("already used", ignoreCase = true) -> "Already used today"
                res.body.contains("active armed", ignoreCase = true) -> "Active slot required"
                else -> shortMsg(res.body, "Bio Blocked")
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
                if (targetState == 1) "Mist Started" else "Mist Stopped"
            )
        } else {
            val friendly = if (res.body.contains("Disarmed", ignoreCase = true)) {
                "Enable Atmosphere in app"
            } else {
                shortMsg(res.body, "Mist Failed")
            }
            SentinelWidgetStore.setFeedbackMessage(context, friendly)
        }
        SentinelNetClient.syncNowBlocking(context, forceConfig = false, allowRetry = false)
        val updated = SentinelWidgetStore.loadSnapshot(context)
        updateAllWidgetsFromCache(context)
        scheduleSmartTick(context, updated)
    }

    private fun shortMsg(raw: String, fallback: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return fallback
        return if (clean.length <= 28) clean else clean.substring(0, 27) + "…"
    }

    // --- ZERO-PERMISSION SMART ALARM SCHEDULER (SAFE ON ANDROID 14 / 15) ---

    fun scheduleSmartTick(context: Context, snap: SentinelSnapshot) {
        if (!hasAnyActiveWidgets(context)) {
            cancelScheduledAction(context, ACTION_AUTO_TICK, 402)
            return
        }
        val delayMs = when {
            !snap.online -> 0L // Don't drain battery when away from home Wi-Fi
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
            // Inexact ELAPSED_REALTIME alarm: zero SCHEDULE_EXACT_ALARM permission needed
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

    // --- MASTER RENDERER FOR ALL 4 WIDGET TYPES ---

    fun updateAllWidgetsFromCache(context: Context) {
        val mgr = AppWidgetManager.getInstance(context)
        val snap = SentinelWidgetStore.loadSnapshot(context)
        val slots = SentinelWidgetStore.loadSlots(context)
        val bioConfirm = SentinelWidgetStore.isBioConfirmPending(context)
        val feedback = SentinelWidgetStore.getActiveFeedbackMessage(context)

        val cmdIds = mgr.getAppWidgetIds(ComponentName(context, CommandWidgetProvider::class.java))
        if (cmdIds.isNotEmpty()) {
            val views = buildCommandViews(context, snap, slots, bioConfirm, feedback)
            mgr.updateAppWidget(cmdIds, views)
        }

        val brkIds = mgr.getAppWidgetIds(ComponentName(context, BreakRingWidgetProvider::class.java))
        if (brkIds.isNotEmpty()) {
            val views = buildBreakRingViews(context, snap, bioConfirm, feedback)
            mgr.updateAppWidget(brkIds, views)
        }

        val difIds = mgr.getAppWidgetIds(ComponentName(context, DiffuserWidgetProvider::class.java))
        if (difIds.isNotEmpty()) {
            val views = buildDiffuserViews(context, snap, feedback)
            mgr.updateAppWidget(difIds, views)
        }

        val slimIds = mgr.getAppWidgetIds(ComponentName(context, SlimDockWidgetProvider::class.java))
        if (slimIds.isNotEmpty()) {
            val views = buildSlimDockViews(context, snap, slots, bioConfirm)
            mgr.updateAppWidget(slimIds, views)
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

    private fun resolveStatusDotColor(snap: SentinelSnapshot): Int {
        return when {
            !snap.online -> Color.parseColor("#64748B")
            snap.sensorFault || snap.state == "ALARM_TRIGGERED" -> Color.parseColor("#EF4444")
            snap.pcPenSec > 0L -> Color.parseColor(if (snap.pcRepay) "#10B981" else "#EF4444")
            snap.bioActive || snap.state == "ON_BREAK" -> Color.parseColor("#06B6D4")
            snap.pwr == 2 || snap.emActive -> Color.parseColor("#F59E0B")
            snap.radarPresent -> Color.parseColor("#10B981")
            else -> Color.parseColor("#F59E0B")
        }
    }

    // 1) 4x2 MASTER COMMAND WIDGET
    private fun buildCommandViews(
        context: Context,
        snap: SentinelSnapshot,
        slots: List<SlotConfig>,
        bioConfirm: Boolean,
        feedback: String?
    ): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_command)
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

        v.setImageViewBitmap(R.id.w_cmd_dot, SentinelRingRenderer.renderStatusDot(resolveStatusDotColor(snap)))

        val headerTitle = when {
            !snap.hasData -> "SENTINEL • SYNCING"
            !snap.online -> "SENTINEL • OFFLINE"
            snap.pcPenSec > 0L -> if (snap.pcRepay) "STUDY DEBT • REPAYING" else "STUDY DEBT • AWAY"
            snap.bioActive -> "BIO PASS • LIVE"
            snap.state == "ALARM_TRIGGERED" -> "ALARM • RETURN NOW"
            snap.state == "ON_BREAK" -> if (snap.graceActive) "GRACE BREAK • LIVE" else "ON BREAK • LIVE"
            snap.emActive -> "EMERGENCY PASS"
            snap.pwr == 2 -> "SCHEDULED PAUSE"
            snap.slotIdx >= 0 -> "SLOT ${snap.slotIdx + 1} • STUDYING"
            else -> "STANDBY • OFF-SLOT"
        }
        v.setTextViewText(R.id.w_cmd_header, headerTitle)
        v.setTextViewText(
            R.id.w_cmd_timing,
            if (snap.online) SentinelWidgetStore.computeSlotTimingLabel(slots, snap) else "Wi-Fi?"
        )

        // Bar 1: Duty Block (or Study Debt repayment progress)
        if (snap.pcPenSec > 0L) {
            val tot = snap.activeCountdownMaxSec()
            val rem = snap.activeCountdownRemSec()
            val doneFrac = ((tot - rem).toFloat() / tot.toFloat()).coerceIn(0f, 1f)
            v.setTextViewText(R.id.w_cmd_duty_lbl, "STUDY DEBT")
            v.setTextViewText(R.id.w_cmd_duty_val, SentinelWidgetStore.formatMMSS(rem))
            v.setImageViewBitmap(
                R.id.w_cmd_duty_bar,
                SentinelRingRenderer.renderCapsuleBar(
                    doneFrac,
                    Color.parseColor(if (snap.pcRepay) "#10B981" else "#DC2626"),
                    Color.parseColor(if (snap.pcRepay) "#34D399" else "#EF4444")
                )
            )
        } else {
            val dutyFrac = if (snap.targetSec > 0L) {
                (snap.studySec.toFloat() / snap.targetSec.toFloat()).coerceIn(0f, 1f)
            } else 0f
            v.setTextViewText(R.id.w_cmd_duty_lbl, "DUTY BLOCK")
            v.setTextViewText(
                R.id.w_cmd_duty_val,
                "${SentinelWidgetStore.formatMinOnly(snap.studySec)} / ${SentinelWidgetStore.formatMinOnly(snap.targetSec)}"
            )
            v.setImageViewBitmap(
                R.id.w_cmd_duty_bar,
                SentinelRingRenderer.renderCapsuleBar(
                    dutyFrac,
                    Color.parseColor("#059669"),
                    Color.parseColor("#34D399")
                )
            )
        }

        // Bar 2: Break Bank / Live Break / Bio Pass Draining Capsule
        val liveCount = snap.isLiveCountdownMode() && snap.online
        if (liveCount) {
            val rem = snap.activeCountdownRemSec()
            val maxSec = snap.activeCountdownMaxSec()
            val frac = (rem.toFloat() / maxSec.toFloat()).coerceIn(0f, 1f)
            val label = when {
                snap.pcPenSec > 0L -> "DEBT LEFT"
                snap.bioActive -> "BIO PASS"
                snap.emActive -> "EMERG PASS"
                snap.graceActive -> "GRACE BREAK"
                else -> "ON BREAK"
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

            val barStart = when {
                snap.pcPenSec > 0L -> Color.parseColor("#EF4444")
                snap.bioActive -> Color.parseColor("#06B6D4")
                frac <= 0.25f -> Color.parseColor("#EF4444")
                frac <= 0.50f -> Color.parseColor("#F59E0B")
                else -> Color.parseColor("#06B6D4")
            }
            val barEnd = when {
                snap.pcPenSec > 0L -> Color.parseColor("#F97316")
                snap.bioActive -> Color.parseColor("#8B5CF6")
                frac <= 0.25f -> Color.parseColor("#F87171")
                frac <= 0.50f -> Color.parseColor("#FBBF24")
                else -> Color.parseColor("#38BDF8")
            }
            v.setImageViewBitmap(
                R.id.w_cmd_break_bar,
                SentinelRingRenderer.renderCapsuleBar(frac, barStart, barEnd)
            )
        } else {
            val bankFrac = if (snap.quotaTotSec > 0L) {
                (snap.quotaRemSec.toFloat() / snap.quotaTotSec.toFloat()).coerceIn(0f, 1f)
            } else 0f
            val lbl = if (snap.exitLocked && snap.state == "STUDYING") "BREAK LOCKED" else "BREAK BANK"
            v.setTextViewText(R.id.w_cmd_break_lbl, lbl)
            v.setViewVisibility(R.id.w_cmd_break_chrono, View.GONE)
            v.setChronometer(R.id.w_cmd_break_chrono, SystemClock.elapsedRealtime(), null, false)
            v.setViewVisibility(R.id.w_cmd_break_val, View.VISIBLE)
            v.setTextViewText(
                R.id.w_cmd_break_val,
                "${SentinelWidgetStore.formatMinOnly(snap.curBreakSec)} • ${SentinelWidgetStore.formatMinOnly(snap.quotaRemSec)}"
            )
            val sCol = if (snap.exitLocked) Color.parseColor("#B91C1C") else Color.parseColor("#06B6D4")
            val eCol = if (snap.exitLocked) Color.parseColor("#EF4444") else Color.parseColor("#8B5CF6")
            v.setImageViewBitmap(
                R.id.w_cmd_break_bar,
                SentinelRingRenderer.renderCapsuleBar(bankFrac, sCol, eCol)
            )
        }

        // Bottom Row: Today Focus Strip (or temporary action feedback) + Bio + Mist buttons
        if (!feedback.isNullOrBlank()) {
            v.setTextViewText(R.id.w_cmd_focus, feedback)
            v.setTextColor(R.id.w_cmd_focus, Color.parseColor("#38BDF8"))
        } else {
            val eff = snap.focusPercent()
            val effStr = if (eff >= 0) "$eff% Focus" else "--%"
            v.setTextViewText(
                R.id.w_cmd_focus,
                "${SentinelWidgetStore.formatHM(snap.todayStudySec)} • $effStr"
            )
            v.setTextColor(R.id.w_cmd_focus, Color.parseColor("#CBD5E1"))
        }

        applyBioButtonStyle(v, R.id.w_cmd_btn_bio, snap, bioConfirm, compact = false)

        if (snap.diffRunning) {
            v.setTextViewText(R.id.w_cmd_btn_mist, "MIST ON")
            v.setInt(R.id.w_cmd_btn_mist, "setBackgroundResource", R.drawable.widget_pill_active)
            v.setTextColor(R.id.w_cmd_btn_mist, Color.parseColor("#6EE7B7"))
        } else {
            v.setTextViewText(R.id.w_cmd_btn_mist, "MIST")
            v.setInt(R.id.w_cmd_btn_mist, "setBackgroundResource", R.drawable.widget_pill_neutral)
            v.setTextColor(R.id.w_cmd_btn_mist, Color.parseColor("#CBD5E1"))
        }

        return v
    }

    // 2) 2x2 APPLE-STYLE BREAK GAUGE RING WIDGET
    private fun buildBreakRingViews(
        context: Context,
        snap: SentinelSnapshot,
        bioConfirm: Boolean,
        feedback: String?
    ): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_break_ring)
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
        val startCol: Int
        val endCol: Int
        val subText: String

        if (liveCount) {
            val rem = snap.activeCountdownRemSec()
            val maxSec = snap.activeCountdownMaxSec()
            frac = (rem.toFloat() / maxSec.toFloat()).coerceIn(0f, 1f)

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

            when {
                snap.pcPenSec > 0L -> {
                    startCol = Color.parseColor(if (snap.pcRepay) "#10B981" else "#EF4444")
                    endCol = Color.parseColor(if (snap.pcRepay) "#34D399" else "#F97316")
                    subText = if (snap.pcRepay) "REPAYING" else "DEBT AWAY"
                }
                snap.bioActive -> {
                    startCol = Color.parseColor("#06B6D4")
                    endCol = Color.parseColor("#8B5CF6")
                    subText = "BIO LIVE"
                }
                else -> {
                    startCol = when {
                        frac <= 0.25f -> Color.parseColor("#EF4444")
                        frac <= 0.50f -> Color.parseColor("#F59E0B")
                        else -> Color.parseColor("#06B6D4")
                    }
                    endCol = when {
                        frac <= 0.25f -> Color.parseColor("#F87171")
                        frac <= 0.50f -> Color.parseColor("#FBBF24")
                        else -> Color.parseColor("#10B981")
                    }
                    subText = if (snap.graceActive) "GRACE LEFT" else "BREAK LEFT"
                }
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

            if (snap.exitLocked && snap.state == "STUDYING") {
                startCol = Color.parseColor("#EF4444")
                endCol = Color.parseColor("#B91C1C")
                subText = "LOCKED"
            } else {
                startCol = Color.parseColor("#06B6D4")
                endCol = Color.parseColor("#10B981")
                subText = if (snap.curBreakSec > 0L) "EARNED BRK" else "BANK LEFT"
            }
        }

        v.setImageViewBitmap(
            R.id.w_brk_ring,
            SentinelRingRenderer.renderCircularRing(frac, startCol, endCol)
        )
        v.setTextViewText(R.id.w_brk_sub, feedback ?: subText)
        applyBioButtonStyle(v, R.id.w_brk_btn_bio, snap, bioConfirm, compact = false)

        return v
    }

    // 3) 2x2 AROMA DIFFUSER WIDGET
    private fun buildDiffuserViews(
        context: Context,
        snap: SentinelSnapshot,
        feedback: String?
    ): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_diffuser)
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
        val sCol = when {
            ml <= 20f -> Color.parseColor("#EF4444")
            ml <= 45f -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#06B6D4")
        }
        val eCol = when {
            ml <= 20f -> Color.parseColor("#F87171")
            ml <= 45f -> Color.parseColor("#FBBF24")
            else -> Color.parseColor("#38BDF8")
        }

        v.setImageViewBitmap(R.id.w_dif_ring, SentinelRingRenderer.renderCircularRing(frac, sCol, eCol))
        v.setTextViewText(R.id.w_dif_ml, "${ml.toInt()} ml")

        val statusTxt = feedback ?: when {
            !snap.online -> "OFFLINE"
            !snap.diffMaster -> "DISARMED"
            ml <= 20f -> "LOW WATER"
            snap.diffRunning -> "MIST ${snap.diffRemSec}s"
            snap.diffMode == 1 -> "AUTO READY"
            else -> "MANUAL"
        }
        v.setTextViewText(R.id.w_dif_status, statusTxt)

        if (snap.diffRunning) {
            v.setTextViewText(R.id.w_dif_btn_mist, "STOP MIST")
            v.setInt(R.id.w_dif_btn_mist, "setBackgroundResource", R.drawable.widget_pill_danger)
            v.setTextColor(R.id.w_dif_btn_mist, Color.parseColor("#FCA5A5"))
        } else {
            v.setTextViewText(R.id.w_dif_btn_mist, "START MIST")
            v.setInt(R.id.w_dif_btn_mist, "setBackgroundResource", R.drawable.widget_pill_bio)
            v.setTextColor(R.id.w_dif_btn_mist, Color.parseColor("#A5F3FC"))
        }

        return v
    }

    // 4) 4x1 ULTRA-SLIM CONTROL DOCK
    private fun buildSlimDockViews(
        context: Context,
        snap: SentinelSnapshot,
        slots: List<SlotConfig>,
        bioConfirm: Boolean
    ): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_slim_dock)
        v.setOnClickPendingIntent(R.id.w_slim_root, openAppPendingIntent(context))
        v.setOnClickPendingIntent(
            R.id.w_slim_btn_bio,
            buildActionPendingIntent(context, SlimDockWidgetProvider::class.java, ACTION_BIO_TAP, 231)
        )
        v.setOnClickPendingIntent(
            R.id.w_slim_refresh,
            buildActionPendingIntent(context, SlimDockWidgetProvider::class.java, ACTION_REFRESH, 232)
        )

        v.setImageViewBitmap(R.id.w_slim_dot, SentinelRingRenderer.renderStatusDot(resolveStatusDotColor(snap)))

        val stateTxt = when {
            !snap.online -> "OFFLINE"
            snap.pcPenSec > 0L -> "DEBT"
            snap.bioActive -> "BIO PASS"
            snap.state == "ALARM_TRIGGERED" -> "ALARM"
            snap.state == "ON_BREAK" -> "ON BREAK"
            snap.radarPresent -> "AT DESK"
            else -> "AWAY"
        }
        v.setTextViewText(R.id.w_slim_state, stateTxt)
        v.setTextColor(R.id.w_slim_state, resolveStatusDotColor(snap))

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
            v.setTextViewText(R.id.w_slim_break, "Brk ${SentinelWidgetStore.formatMinOnly(snap.curBreakSec)}")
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
                v.setTextColor(viewId, Color.parseColor("#6EE7B7"))
            }
            bioConfirm -> {
                v.setTextViewText(viewId, if (compact) "OK?" else "CONFIRM BIO?")
                v.setInt(viewId, "setBackgroundResource", R.drawable.widget_pill_confirm)
                v.setTextColor(viewId, Color.parseColor("#FDE68A"))
            }
            snap.bioUsed -> {
                v.setTextViewText(viewId, if (compact) "USED" else "BIO USED")
                v.setInt(viewId, "setBackgroundResource", R.drawable.widget_pill_neutral)
                v.setTextColor(viewId, Color.parseColor("#64748B"))
            }
            else -> {
                v.setTextViewText(viewId, if (compact) "BIO" else "BIO PASS 12m")
                v.setInt(viewId, "setBackgroundResource", R.drawable.widget_pill_bio)
                v.setTextColor(viewId, Color.parseColor("#A5F3FC"))
            }
        }
    }
}
