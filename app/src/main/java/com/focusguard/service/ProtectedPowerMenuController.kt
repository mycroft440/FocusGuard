package com.focusguard.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.focusguard.R
import com.focusguard.admin.FocusGuardDeviceAdminReceiver
import com.focusguard.security.PowerMenuProtectionPolicy
import com.focusguard.security.PowerMenuProtectionPolicy.Action
import com.focusguard.security.PowerMenuProtectionPolicy.DirectDecision
import com.focusguard.utils.FocusGuardLogger
import java.io.File

private object HardBlockPowerMenuColors {
    val backgroundTop = Color.rgb(13, 13, 13)
    val backgroundBottom = Color.rgb(8, 9, 11)
    val surface = Color.rgb(22, 22, 22)
    val card = Color.rgb(28, 28, 30)
    val cardPressed = Color.rgb(37, 37, 40)
    val accent = Color.rgb(0, 188, 212)
    val danger = Color.rgb(229, 57, 53)
    val textPrimary = Color.rgb(250, 250, 250)
    val textSecondary = Color.rgb(176, 176, 176)
    val border = Color.rgb(48, 48, 53)
}

/**
 * Visible accessibility overlay that shields the native power menu during an
 * active HardBlock session.
 *
 * System UI stays underneath so OEM shutdown/restart/emergency behavior is kept.
 * The user never touches those native controls: this overlay consumes touch and
 * forwards only a single short press (ACTION_CLICK or a short tap), never a long
 * press.
 */
class ProtectedPowerMenuController(
    private val service: AccessibilityService
) {
    internal enum class PowerMenuPresence { PRESENT, ABSENT_CONFIRMED, UNKNOWN }
    internal enum class CloseStage { NONE, BACK_REQUESTED }
    internal enum class RecheckDecision { HIDE, KEEP_CHECKING, REQUEST_BACK }
    internal enum class PowerMatchOverlayDecision {
        PASS,
        SHIELD_AND_CONSUME,
        REQUEST_BACK_FALLBACK
    }
    internal enum class NativePressMethod { TAP, CLICK }
    internal enum class PassThroughDecision { KEEP, END, COVER_AGAIN }
    internal enum class NativePressStep {
        PRESS,
        RETRY_LOOKUP,
        DONE_SENT,
        DONE_EXHAUSTED,
        DONE_UNAVAILABLE
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var overlay: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayAttached = false
    @Volatile private var overlayVisible = false
    private var overlayShownAtElapsed = 0L
    private var directSignalActive = false
    private var directMatchedWindowId = -1
    private var directSignalAtElapsed = 0L
    private var reliableWindowObserved = false
    private var closeStage = CloseStage.NONE
    private var closeStageAtElapsed = 0L
    private var closeBackAttempts = 0
    private var recheckScheduled = false
    private var protectionActive = false
    private var screenOff = false
    private var statusText: TextView? = null
    private var pendingPrimaryAction: Action? = null
    private var pendingPrimaryActionAtElapsed = 0L
    private var nativePressGeneration = 0
    private val nativePressToken = Any()
    private var activeNativeTap: NativeTap? = null
    private val actionCards = linkedMapOf<Action, View>()
    private var cancelButton: View? = null

    // Menu do sistema liberado para a pessoa tocar direto, quando o aparelho não
    // aceitou o toque encaminhado. A vigia do Modo Seguro segue ligada.
    private var passThroughAction: Action? = null
    private var passThroughStartedAtElapsed = 0L
    private var passThroughBanner: View? = null
    private var safeModeGuardUntilElapsed = 0L
    private val passThroughRunnable = Runnable { checkPassThrough() }
    private val safeModeProbeToken = Any()
    private val safeModeBackRunnable = Runnable { requestNativeBackClose() }

    fun isVisible(): Boolean = overlayVisible

    fun handleAccessibilityEvent(
        event: AccessibilityEvent,
        protectionActive: Boolean
    ): Boolean {
        if (this.protectionActive != protectionActive) {
            onProtectionStateChanged(protectionActive)
        }
        if (!protectionActive) {
            return false
        }

        val packageName = event.packageName?.toString().orEmpty()

        // Vigia do Modo Seguro: com a proteção ativa, um pedido de Modo Seguro em
        // qualquer janela do sistema é coberto e fechado na hora, em qualquer marca.
        if (isSafeModeSignal(event, packageName)) {
            blockSafeMode()
            return true
        }
        // Segurar um botão do System UI é o gesto que pede o Modo Seguro na Samsung,
        // e o botão aparece sem texto no evento: confere as janelas logo em seguida.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED &&
            PowerMenuProtectionPolicy.isSafeModePromptPackage(packageName)
        ) {
            scheduleSafeModeProbe()
        }
        // Menu do sistema liberado: nada aqui volta a cobri-lo. A vigia acima e a
        // conferência periódica cuidam dele até o fim da liberação. Os eventos do
        // System UI continuam só com a proteção, como quando ela está na frente: o
        // resto do serviço não reage ao menu do sistema aberto (a cortina de bloqueio
        // ou um Voltar fechariam o menu antes de a pessoa tocar nele).
        if (passThroughAction != null) {
            return packageName == service.packageName ||
                PowerMenuProtectionPolicy.isSystemUiPackage(packageName)
        }

        if (overlayVisible && packageName == service.packageName) return true

        val relevantEvent = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

        if (!relevantEvent) {
            return overlayVisible && PowerMenuProtectionPolicy.isSystemUiPackage(packageName)
        }

        // Some OEMs omit the package on the first global-actions event. Check
        // only that event's exact window before the broader package-specific
        // path; rootMatchesPowerMenu still requires a real System UI signature.
        if (shouldInspectExactPowerWindow(packageName, relevantEvent)) {
            val powerMenuRoot = findPowerMenuRoot(event, scanAllWindows = false)
            if (powerMenuRoot != null) {
                reliableWindowObserved = true
                recycleSafely(powerMenuRoot)
                return protectMatchedPowerMenu()
            }
            if (overlayVisible) scheduleRecheck()
            return false
        }

        if (PowerMenuProtectionPolicy.isSystemUiPackage(packageName)) {
            when (PowerMenuProtectionPolicy.classifyDirect(
                packageName = packageName,
                className = event.className?.toString().orEmpty(),
                values = buildList {
                    addAll(event.text.orEmpty())
                    add(event.contentDescription)
                }
            )) {
                DirectDecision.MATCH -> {
                    // Uma mudança de conteúdo não é o menu aparecendo: sem a própria
                    // janela do evento confirmar que é ele, a proteção não abre.
                    if (contentChangeNeedsWindowConfirmation(event.eventType, overlayVisible)) {
                        val confirmedRoot = findPowerMenuRoot(event, scanAllWindows = false)
                            ?: return false
                        recycleSafely(confirmedRoot)
                    }
                    if (!overlayVisible) reliableWindowObserved = false
                    directSignalActive = true
                    directMatchedWindowId = event.windowId
                    directSignalAtElapsed = SystemClock.elapsedRealtime()
                    if (event.windowId >= 0) reliableWindowObserved = true
                    return protectMatchedPowerMenu()
                }
                DirectDecision.NOT_MATCH -> {
                    if (overlayVisible &&
                        directSignalActive &&
                        directMatchedWindowId >= 0 &&
                        event.windowId == directMatchedWindowId &&
                        event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    ) {
                        // Shutdown/restart confirmations often reuse the same
                        // SystemUI window with a different class/text signature.
                        // Keep our shield over that trusted transition so the user
                        // can confirm with the same HardBlock action instead of
                        // exposing OEM-specific long-press/safe-mode controls.
                        if (hasActivePrimaryActionConfirmation()) {
                            scheduleRecheck()
                            return true
                        }
                        dismiss()
                        return false
                    }
                    return overlayVisible
                }
                DirectDecision.UNKNOWN -> Unit
            }

            // Prefer the exact window that emitted this event. If an OEM reports a
            // different/blank window id, scan all System UI windows and require a
            // real power-menu signature before selecting one. This avoids confusing
            // notification shade/status-bar windows with global actions.
            // Content changes (the status bar clock, a notification updating) arrive
            // all the time: they check only their own window, never every window.
            val powerMenuRoot = findPowerMenuRoot(
                event,
                scanAllWindows = shouldScanAllWindowsForPowerMenu(event.eventType)
            )
            if (powerMenuRoot != null) {
                reliableWindowObserved = true
                recycleSafely(powerMenuRoot)
                return protectMatchedPowerMenu()
            }

            if (overlayVisible) {
                scheduleRecheck()
                return true
            }
            return false
        }

        if (overlayVisible &&
            packageName.isNotBlank() &&
            packageName != service.packageName &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            // Another app/window can report a delayed transition while the
            // native power menu is still present (including split screen).
            // Never uncover System UI on that unrelated signal; the scheduled
            // recheck hides only after the tracked window/root is absent.
            scheduleRecheck()
            // Do not consume it: the accessibility service still needs the same
            // event to block that app/Settings target underneath this shield.
            return shouldConsumeExternalWindowEvent()
        }
        return false
    }

    fun onProtectionStateChanged(active: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onProtectionStateChanged(active) }
            return
        }
        protectionActive = active
        if (active) {
            prepareOverlay()
            attachOverlayHidden()
        } else {
            release()
        }
    }

    fun dismiss() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(::dismiss)
            return
        }
        mainHandler.removeCallbacks(recheckRunnable)
        recheckScheduled = false
        if (overlayAttached && overlayVisible) {
            val current = overlay
            val params = overlayParams
            if (current != null && params != null) {
                params.alpha = 0f
                params.flags = hiddenFlags(params.flags)
                runCatching { windowManager.updateViewLayout(current, params) }
                    .onFailure { error ->
                        FocusGuardLogger.logError(
                            "PowerMenu",
                            "Falha ao ocultar menu de energia protegido",
                            error
                        )
                        release()
                    }
            }
        }
        overlayVisible = false
        overlayShownAtElapsed = 0L
        resetDetectionState()
    }

    /** Accessibility feedback interruption says nothing about native window state. */
    fun onFeedbackInterrupted() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(::onFeedbackInterrupted)
            return
        }
        if (shouldRecheckAfterFeedbackInterrupt(overlayVisible)) scheduleRecheck()
    }

    /**
     * Screen-off never performs BACK/HOME and never uncovers a power menu that
     * might survive the display transition. The overlay stays attached/visible,
     * while rechecks are paused until SCREEN_ON. This avoids both spontaneous
     * launcher navigation and a protection gap on OEMs that preserve Global Actions.
     */
    fun onScreenOff() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(::onScreenOff)
            return
        }
        screenOff = true
        mainHandler.removeCallbacks(recheckRunnable)
        recheckScheduled = false
        // Há aparelhos que mantêm o menu do sistema depois de apagar a tela: ele
        // volta coberto, e a conferência ao acender decide se a proteção sai.
        if (passThroughAction != null) {
            endPassThrough()
            show()
        }
        if (!shouldKeepPowerOverlayOnScreenOff(overlayVisible)) {
            dismiss()
        }
    }

    fun onScreenOn() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(::onScreenOn)
            return
        }
        screenOff = false
        if (shouldRecheckPowerOverlayOnScreenOn(overlayVisible)) {
            scheduleRecheck()
        }
    }

    fun destroy() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(::destroy)
            return
        }
        protectionActive = false
        screenOff = false
        release()
    }

    private fun show(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return false
        }
        prepareOverlay()
        attachOverlayHidden()
        if (!overlayAttached) return false
        if (overlayVisible) return true
        val current = overlay ?: return false
        val params = overlayParams ?: return false
        statusText?.visibility = View.GONE
        params.alpha = 1f
        params.flags = visibleFlags(params.flags)
        return runCatching {
            windowManager.updateViewLayout(current, params)
            overlayVisible = true
            overlayShownAtElapsed = SystemClock.elapsedRealtime()
            closeStage = CloseStage.NONE
            closeStageAtElapsed = 0L
            closeBackAttempts = 0
            current.post(::logShieldLayout)
            true
        }.onFailure { error ->
            FocusGuardLogger.logError(
                "PowerMenu",
                "Falha ao exibir menu de energia protegido",
                error
            )
            release()
        }.getOrDefault(false)
    }

    private fun protectMatchedPowerMenu(): Boolean = when (
        powerMatchOverlayDecision(
            powerMatched = true,
            overlayShown = show()
        )
    ) {
        PowerMatchOverlayDecision.SHIELD_AND_CONSUME -> {
            scheduleRecheck()
            true
        }
        PowerMatchOverlayDecision.REQUEST_BACK_FALLBACK -> {
            // A positively identified native power menu may be closed with BACK,
            // but never with HOME. In Focus Mode HOME is HardBlock itself.
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            false
        }
        PowerMatchOverlayDecision.PASS -> false
    }

    private fun prepareOverlay() {
        if (overlay != null) return

        val root = object : FrameLayout(service) {
            private var swallowingGesture = false

            // Enquanto um toque é encaminhado ao botão nativo, a janela já pediu para
            // não receber toques. O que ainda chegar aqui nesse intervalo, inclusive o
            // próprio toque injetado, não pode acionar um cartão deste menu.
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val action = event.actionMasked
                if (action == MotionEvent.ACTION_DOWN) {
                    val tap = activeNativeTap
                    swallowingGesture = tap != null
                    tap?.missed = true
                }
                if (!swallowingGesture) return super.dispatchTouchEvent(event)
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    swallowingGesture = false
                }
                return true
            }
        }.apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    HardBlockPowerMenuColors.backgroundTop,
                    HardBlockPowerMenuColors.backgroundBottom
                )
            )
            isClickable = true
            isFocusable = true
            contentDescription = service.getString(R.string.protected_power_menu_title)
        }

        val sheet = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            setPadding(dp(20), dp(12), dp(20), dp(18))
            background = topRoundedGradient(
                intArrayOf(
                    HardBlockPowerMenuColors.surface,
                    HardBlockPowerMenuColors.backgroundTop
                ),
                32
            )
            elevation = dp(18).toFloat()
        }

        sheet.addView(View(service).apply {
            background = roundedBackground(
                Color.argb(34, 255, 255, 255),
                radiusDp = 99
            )
        }, LinearLayout.LayoutParams(dp(34), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(20)
        })

        val protectionBadge = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(11), dp(6))
            background = roundedBackground(
                Color.argb(18, 0, 188, 212),
                radiusDp = 99,
                strokeColor = Color.argb(76, 0, 188, 212)
            )
        }
        protectionBadge.addView(ImageView(service).apply {
            setImageResource(R.drawable.ic_hardblock_shield_check)
            setColorFilter(HardBlockPowerMenuColors.accent)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(13), dp(13)).apply {
            marginEnd = dp(7)
        })
        protectionBadge.addView(TextView(service).apply {
            text = service.getString(R.string.protected_power_menu_badge)
            setTextColor(HardBlockPowerMenuColors.accent)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.12f
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ))
        sheet.addView(protectionBadge, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(16) })

        sheet.addView(TextView(service).apply {
            text = service.getString(R.string.protected_power_menu_title)
            setTextColor(HardBlockPowerMenuColors.textPrimary)
            textSize = 29f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = -0.02f
        }, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ))

        sheet.addView(TextView(service).apply {
            text = service.getString(R.string.protected_power_menu_subtitle)
            setTextColor(HardBlockPowerMenuColors.textSecondary)
            textSize = 14f
            setLineSpacing(0f, 1.12f)
        }, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(7)
            bottomMargin = dp(16)
        })

        addActionCard(sheet, R.string.protected_power_menu_power_off, Action.POWER_OFF)
        addActionCard(sheet, R.string.protected_power_menu_restart, Action.RESTART)

        addSectionDivider(sheet)

        addActionCard(
            sheet,
            R.string.protected_power_menu_emergency,
            Action.EMERGENCY,
            emergency = true
        )
        addActionCard(
            sheet,
            R.string.protected_power_menu_medical_info,
            Action.MEDICAL_INFO,
            emergency = true
        )

        sheet.addView(TextView(service).apply {
            setTextColor(HardBlockPowerMenuColors.textSecondary)
            textSize = 12f
            gravity = Gravity.CENTER
            visibility = View.GONE
            statusText = this
        }, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        sheet.addView(TextView(service).apply {
            text = service.getString(R.string.protected_power_menu_cancel)
            setTextColor(HardBlockPowerMenuColors.textSecondary)
            textSize = 15f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = cancelBackground()
            setOnClickListener {
                requestExplicitCancelClose()
            }
            cancelButton = this
            setOnLongClickListener { true }
        }, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            dp(52)
        ).apply { topMargin = dp(10) })

        root.addView(sheet, FrameLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.BOTTOM })

        // Mirror the reference layout's safe-area behavior. On edge-to-edge
        // Android versions the navigation/gesture area can overlap a full-screen
        // accessibility overlay, so keep the bottom controls visually and
        // physically clear without delaying the pre-attached fast path.
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.stableInsetBottom
            }
            sheet.setPadding(dp(20), dp(12), dp(20), dp(18) + bottomInset)
            insets
        }
        root.requestApplyInsets()

        overlay = root
        overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "FocusGuardProtectedPowerMenu"
            alpha = 0f
        }
    }

    private fun attachOverlayHidden() {
        if (overlayAttached) return
        val current = overlay ?: return
        val params = overlayParams ?: return
        params.alpha = 0f
        params.flags = hiddenFlags(params.flags)
        runCatching {
            windowManager.addView(current, params)
            overlayAttached = true
            overlayVisible = false
            overlayShownAtElapsed = 0L
        }.onFailure { error ->
            FocusGuardLogger.logError(
                "PowerMenu",
                "Falha ao pré-anexar menu de energia protegido",
                error
            )
        }
    }

    private fun release() {
        mainHandler.removeCallbacks(recheckRunnable)
        recheckScheduled = false
        endPassThrough()
        mainHandler.removeCallbacksAndMessages(safeModeProbeToken)
        mainHandler.removeCallbacks(safeModeBackRunnable)
        safeModeGuardUntilElapsed = 0L
        val current = overlay
        if (current != null && overlayAttached) {
            runCatching { windowManager.removeViewImmediate(current) }
                .onFailure { error ->
                    FocusGuardLogger.logError(
                        "PowerMenu",
                        "Falha ao liberar menu de energia protegido",
                        error
                    )
                }
        }
        overlayAttached = false
        overlayVisible = false
        overlayShownAtElapsed = 0L
        directSignalActive = false
        directMatchedWindowId = -1
        directSignalAtElapsed = 0L
        reliableWindowObserved = false
        closeStage = CloseStage.NONE
        closeStageAtElapsed = 0L
        closeBackAttempts = 0
        clearPendingPrimaryAction()
        cancelNativePress()
    }

    private fun addActionCard(
        parent: LinearLayout,
        labelRes: Int,
        action: Action,
        emergency: Boolean = false
    ) {
        val accent = if (emergency) {
            HardBlockPowerMenuColors.danger
        } else {
            HardBlockPowerMenuColors.accent
        }
        val label = service.getString(labelRes)

        val row = LinearLayout(service).also { actionCards[action] = it }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(16), 0)
            isClickable = true
            isFocusable = true
            contentDescription = label
            background = actionCardBackground(emergency)
            setOnClickListener { performNativeSinglePress(action) }
            // The overlay may visually resemble a power menu, but HardBlock still
            // forwards only a short press. Never forward the native long-click that
            // some OEMs use to expose Safe Mode.
            setOnLongClickListener { true }
        }

        val iconWell = FrameLayout(service).apply {
            background = roundedBackground(
                if (emergency) {
                    Color.argb(20, 229, 57, 53)
                } else {
                    Color.argb(18, 0, 188, 212)
                },
                radiusDp = 11,
                strokeColor = if (emergency) {
                    Color.argb(58, 229, 57, 53)
                } else {
                    Color.argb(52, 0, 188, 212)
                }
            )
        }
        iconWell.addView(ImageView(service).apply {
            setImageResource(actionIconRes(action))
            setColorFilter(accent)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER))
        row.addView(iconWell, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
            marginEnd = dp(14)
        })

        row.addView(TextView(service).apply {
            text = label
            setTextColor(HardBlockPowerMenuColors.textPrimary)
            textSize = 16f
            setTypeface(Typeface.DEFAULT, Typeface.NORMAL)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0,
            WindowManager.LayoutParams.WRAP_CONTENT,
            1f
        ))

        parent.addView(row, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            dp(62)
        ).apply { topMargin = dp(9) })
    }

    private fun addSectionDivider(parent: LinearLayout) {
        val divider = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        divider.addView(TextView(service).apply {
            text = service.getString(R.string.protected_power_menu_emergency_section)
            setTextColor(Color.argb(190, 229, 57, 53))
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.14f
        }, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ))

        divider.addView(View(service).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.argb(64, 229, 57, 53), Color.TRANSPARENT)
            )
        }, LinearLayout.LayoutParams(0, dp(1), 1f).apply {
            marginStart = dp(11)
        })

        parent.addView(divider, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(22)
            bottomMargin = dp(2)
        })
    }

    private fun actionIconRes(action: Action): Int = when (action) {
        Action.POWER_OFF -> R.drawable.ic_hardblock_power
        Action.RESTART -> R.drawable.ic_hardblock_restart
        Action.EMERGENCY -> R.drawable.ic_hardblock_emergency
        Action.MEDICAL_INFO -> R.drawable.ic_hardblock_medical
    }

    private fun actionCardBackground(emergency: Boolean): StateListDrawable {
        val normalFill = if (emergency) {
            Color.argb(13, 229, 57, 53)
        } else {
            HardBlockPowerMenuColors.card
        }
        val pressedFill = if (emergency) {
            Color.argb(26, 229, 57, 53)
        } else {
            HardBlockPowerMenuColors.cardPressed
        }
        val stroke = if (emergency) {
            Color.argb(62, 229, 57, 53)
        } else {
            HardBlockPowerMenuColors.border
        }
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                roundedBackground(pressedFill, 17, stroke)
            )
            addState(intArrayOf(), roundedBackground(normalFill, 17, stroke))
        }
    }

    private fun cancelBackground(): StateListDrawable = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_pressed),
            roundedBackground(Color.argb(12, 255, 255, 255), 14)
        )
        addState(intArrayOf(), roundedBackground(Color.TRANSPARENT, 14))
    }

    private fun roundedBackground(
        color: Int,
        radiusDp: Int,
        strokeColor: Int? = null
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        strokeColor?.let { setStroke(dp(1), it) }
    }

    private fun topRoundedGradient(colors: IntArray, radiusDp: Int): GradientDrawable {
        val radius = dp(radiusDp).toFloat()
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors).apply {
            cornerRadii = floatArrayOf(
                radius, radius,
                radius, radius,
                0f, 0f,
                0f, 0f
            )
            setStroke(dp(1), Color.argb(18, 255, 255, 255))
        }
    }

    private fun dp(value: Int): Int =
        (value * service.resources.displayMetrics.density + 0.5f).toInt()

    private fun performNativeSinglePress(action: Action) {
        FocusGuardLogger.log("PowerMenu", "Cartão $action tocado na proteção")
        if (passThroughForcedForTests()) {
            startPassThrough(action, pressed = false)
            return
        }
        // Com Device Owner, reiniciar usa a API oficial do Android: não depende da
        // árvore de acessibilidade do menu nativo, que muda entre fabricantes.
        if (action == Action.RESTART && rebootWithDeviceOwner()) {
            showStatus(R.string.protected_power_menu_action_sent)
            return
        }
        cancelNativePress()
        if (isPrimaryAction(action)) {
            // A proteção segue no lugar enquanto a sequência roda, mesmo que o menu
            // nativo troque de tela (confirmação) no meio do caminho.
            pendingPrimaryAction = action
            pendingPrimaryActionAtElapsed = SystemClock.elapsedRealtime()
        } else {
            clearPendingPrimaryAction()
        }
        runNativePressAttempt(
            NativePress(action, nativePressGeneration),
            attempt = 0,
            lookupRetried = false
        )
    }

    /**
     * Aciona o botão nativo e confere o resultado. "Enviado" não basta: há menus que
     * aceitam o comando e não fazem nada, e há os que pedem um segundo toque para
     * confirmar. Em Desligar e Reiniciar, enquanto o botão continuar na tela ele é
     * acionado de novo, alternando entre toque real e clique de acessibilidade, até
     * [MAX_PRIMARY_PRESS_ATTEMPTS]. O botão sumir é o sinal de que o Android assumiu.
     */
    private fun runNativePressAttempt(press: NativePress, attempt: Int, lookupRetried: Boolean) {
        if (!isCurrentNativePress(press)) return
        val target = findNativeActionTarget(press.action)
        // Depois do primeiro toque, um botão que segue na árvore mas já saiu da tela
        // (o menu está fechando) conta como ausente.
        val controlPresent = target != null &&
            (attempt == 0 || runCatching { target.label.isVisibleToUser }.getOrDefault(false))
        val step = nativePressStep(
            attempt = attempt,
            controlPresent = controlPresent,
            lookupRetried = lookupRetried,
            maxAttempts = if (isPrimaryAction(press.action)) MAX_PRIMARY_PRESS_ATTEMPTS else 1
        )
        if (step == NativePressStep.PRESS && target != null) {
            val method = nativePressMethod(press.action, attempt)
            FocusGuardLogger.log(
                "PowerMenu",
                "Ação ${press.action}, tentativa $attempt: $method no ${describeNode(target.tapNode)}" +
                    " (rótulo ${describeNode(target.label)}, botão próprio=${target.control != null})"
            )
            pressNativeTarget(press, target, method) { pressed ->
                FocusGuardLogger.log(
                    "PowerMenu",
                    "Ação ${press.action}, tentativa $attempt: entregue=$pressed"
                )
                target.recycle()
                onNativePressResult(press, attempt, pressed)
            }
            return
        }
        target?.recycle()
        if (step == NativePressStep.RETRY_LOOKUP) {
            // SystemUI can identify the window before its actionable children are
            // attached. A single short retry uses a fresh accessibility root without
            // adding any delay to the menu's initial appearance.
            postNativePress(NATIVE_ACTION_RETRY_DELAY_MILLIS) {
                runNativePressAttempt(press, attempt, lookupRetried = true)
            }
        } else {
            finishNativePress(press, step)
        }
    }

    private fun onNativePressResult(press: NativePress, attempt: Int, pressed: Boolean) {
        if (!isCurrentNativePress(press)) return
        if (pressed) press.delivered++
        if (!isPrimaryAction(press.action)) {
            finishNativePress(
                press,
                if (pressed) NativePressStep.DONE_SENT else NativePressStep.DONE_UNAVAILABLE
            )
            return
        }
        if (pressed) showStatus(R.string.protected_power_menu_action_sent)
        scheduleRecheck()
        postNativePress(PRIMARY_PRESS_VERIFY_DELAY_MILLIS) {
            runNativePressAttempt(press, attempt + 1, lookupRetried = true)
        }
    }

    private fun finishNativePress(press: NativePress, step: NativePressStep) {
        clearPendingPrimaryAction()
        if (step != NativePressStep.DONE_SENT) {
            FocusGuardLogger.log(
                "PowerMenu",
                "Ação ${press.action} não concluída no menu nativo: $step, toques entregues=${press.delivered}"
            )
        }
        if (step == NativePressStep.DONE_SENT) {
            showStatus(R.string.protected_power_menu_action_sent)
            if (isPrimaryAction(press.action)) scheduleSentFollowUp(press)
        } else {
            // O menu do aparelho não respondeu ao HardBlock: o botão seguiu na tela ou
            // nem foi achado. A pessoa toca nele direto, do jeito que o fabricante
            // espera (toque, confirmação, deslizar, senha), com a vigia ligada.
            startPassThrough(
                press.action,
                pressed = step == NativePressStep.DONE_EXHAUSTED && press.delivered > 0
            )
        }
        scheduleRecheck()
    }

    /**
     * O botão sumiu depois do toque, mas o menu do sistema seguiu aberto: ele está
     * pedindo algo que o HardBlock não reconhece (outra confirmação, a senha do
     * aparelho). A pessoa conclui no menu do sistema.
     */
    private fun scheduleSentFollowUp(press: NativePress) {
        postNativePress(PRIMARY_SENT_FOLLOW_UP_MILLIS) {
            if (!isCurrentNativePress(press) || passThroughAction != null) return@postNativePress
            if (nativePowerMenuPresent()) startPassThrough(press.action, pressed = true)
        }
    }

    /**
     * Libera o menu do sistema por alguns segundos: a proteção sai da frente, um aviso
     * no topo diz o que tocar e a vigia do Modo Seguro segue ligada. Funciona em
     * qualquer marca porque quem toca no botão é a pessoa.
     */
    private fun startPassThrough(action: Action, pressed: Boolean) {
        if (!overlayVisible || passThroughAction != null) {
            if (pressed) {
                showConfirmStatus(action)
            } else {
                showStatus(R.string.protected_power_menu_action_unavailable)
            }
            return
        }
        val nativeTarget = findNativeActionTarget(action)
        FocusGuardLogger.log(
            "PowerMenu",
            "Menu do sistema liberado: $action=${nativeTarget?.let { boundsOf(it.tapNode) } ?: "?"}"
        )
        nativeTarget?.recycle()
        cancelNativePress()
        clearPendingPrimaryAction()
        passThroughAction = action
        passThroughStartedAtElapsed = SystemClock.elapsedRealtime()
        hideShieldKeepingTracking()
        showPassThroughBanner(action)
        mainHandler.removeCallbacks(passThroughRunnable)
        mainHandler.postDelayed(passThroughRunnable, PASS_THROUGH_CHECK_MILLIS)
    }

    private fun checkPassThrough() {
        if (passThroughAction == null) return
        if (screenOff) {
            endPassThrough()
            return
        }
        if (findSafeModePrompt()) {
            blockSafeMode()
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - passThroughStartedAtElapsed
        when (passThroughDecision(nativePowerMenuPresent(), elapsed)) {
            PassThroughDecision.END -> {
                FocusGuardLogger.log("PowerMenu", "Liberação encerrada: o menu do sistema fechou")
                endPassThrough()
                resetDetectionState()
                // Segurar Desligar fecha o menu antes de o Android abrir o pedido de
                // Modo Seguro: as janelas são conferidas mais um pouco.
                scheduleSafeModeProbe()
            }
            PassThroughDecision.COVER_AGAIN -> {
                FocusGuardLogger.log("PowerMenu", "Liberação expirou: proteção de volta")
                endPassThrough()
                if (show()) scheduleRecheck()
            }
            PassThroughDecision.KEEP ->
                mainHandler.postDelayed(passThroughRunnable, PASS_THROUGH_CHECK_MILLIS)
        }
    }

    /** Confere as janelas pouco depois de um toque longo no System UI. */
    private fun scheduleSafeModeProbe() {
        mainHandler.removeCallbacksAndMessages(safeModeProbeToken)
        SAFE_MODE_PROBE_DELAYS_MILLIS.forEach { delay ->
            mainHandler.postAtTime(
                Runnable { if (protectionActive && findSafeModePrompt()) blockSafeMode() },
                safeModeProbeToken,
                SystemClock.uptimeMillis() + delay
            )
        }
    }

    private fun endPassThrough() {
        if (passThroughAction == null) return
        passThroughAction = null
        passThroughStartedAtElapsed = 0L
        mainHandler.removeCallbacks(passThroughRunnable)
        removePassThroughBanner()
    }

    /** Esconde a proteção sem esquecer qual janela é o menu do sistema. */
    private fun hideShieldKeepingTracking() {
        mainHandler.removeCallbacks(recheckRunnable)
        recheckScheduled = false
        val current = overlay
        val params = overlayParams
        if (overlayAttached && overlayVisible && current != null && params != null) {
            params.alpha = 0f
            params.flags = hiddenFlags(params.flags)
            runCatching { windowManager.updateViewLayout(current, params) }
        }
        overlayVisible = false
        overlayShownAtElapsed = 0L
    }

    private fun showPassThroughBanner(action: Action) {
        removePassThroughBanner()
        val banner = FrameLayout(service).apply {
            setPadding(dp(16), 0, dp(16), 0)
            addView(TextView(service).apply {
                text = service.getString(
                    R.string.protected_power_menu_pass_through,
                    service.getString(actionLabelRes(action))
                )
                setTextColor(HardBlockPowerMenuColors.textPrimary)
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(14), dp(18), dp(14))
                background = roundedBackground(
                    HardBlockPowerMenuColors.card,
                    radiusDp = 18,
                    strokeColor = HardBlockPowerMenuColors.accent
                )
            }, FrameLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            ))
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP
            y = dp(PASS_THROUGH_BANNER_TOP_DP)
            title = "FocusGuardPowerMenuPassThrough"
        }
        runCatching { windowManager.addView(banner, params) }
            .onSuccess { passThroughBanner = banner }
            .onFailure { error ->
                FocusGuardLogger.logError("PowerMenu", "Falha ao mostrar o aviso da liberação", error)
            }
    }

    private fun removePassThroughBanner() {
        val banner = passThroughBanner ?: return
        passThroughBanner = null
        runCatching { windowManager.removeViewImmediate(banner) }
    }

    private fun actionLabelRes(action: Action): Int = when (action) {
        Action.POWER_OFF -> R.string.protected_power_menu_power_off
        Action.RESTART -> R.string.protected_power_menu_restart
        Action.EMERGENCY -> R.string.protected_power_menu_emergency
        Action.MEDICAL_INFO -> R.string.protected_power_menu_medical_info
    }

    private fun nativePowerMenuPresent(): Boolean {
        val root = findPowerMenuRoot()
        if (root != null) {
            recycleSafely(root)
            return true
        }
        return directMatchedWindowId >= 0 &&
            service.windows.any { it.id == directMatchedWindowId }
    }

    /**
     * Um pedido de Modo Seguro no evento ou, durante a liberação, na janela do evento
     * (a Samsung mostra o botão dentro do próprio menu, sem texto no evento).
     */
    private fun isSafeModeSignal(event: AccessibilityEvent, packageName: String): Boolean {
        if (!PowerMenuProtectionPolicy.isSafeModePromptPackage(packageName)) return false
        if (!isSafeModeEventType(event.eventType)) return false
        val className = event.className?.toString().orEmpty()
        val eventValues = buildList {
            addAll(event.text.orEmpty())
            add(event.contentDescription)
        }
        if (packageName.isNotBlank() &&
            PowerMenuProtectionPolicy.isSafeModePrompt(packageName, className, eventValues)
        ) {
            return true
        }
        if (passThroughAction == null) return false
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return false
        }
        val window = service.windows.firstOrNull { it.id == event.windowId } ?: return false
        val root = runCatching { window.root }.getOrNull() ?: return false
        return try {
            rootShowsSafeModePrompt(root)
        } finally {
            recycleSafely(root)
        }
    }

    /** Alguma janela do sistema mostra um pedido de Modo Seguro agora. */
    private fun findSafeModePrompt(): Boolean = service.windows.any { window ->
        val root = runCatching { window.root }.getOrNull() ?: return@any false
        try {
            rootShowsSafeModePrompt(root)
        } finally {
            recycleSafely(root)
        }
    }

    private fun rootShowsSafeModePrompt(root: AccessibilityNodeInfo): Boolean {
        val packageName = runCatching { root.packageName?.toString().orEmpty() }.getOrDefault("")
        if (packageName.isBlank() ||
            !PowerMenuProtectionPolicy.isSafeModePromptPackage(packageName)
        ) {
            return false
        }
        val values = mutableListOf<CharSequence?>()
        collectText(root, values, 0)
        return PowerMenuProtectionPolicy.isSafeModePrompt(
            packageName,
            root.className?.toString().orEmpty(),
            values
        )
    }

    /**
     * Cobre e fecha um pedido de Modo Seguro. A proteção fica na frente enquanto o
     * pedido existir: ninguém alcança o "OK" dele.
     */
    private fun blockSafeMode() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(::blockSafeMode)
            return
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        if (overlayVisible && nowElapsed < safeModeGuardUntilElapsed) {
            // Já coberto: a conferência periódica repete o Voltar se o pedido seguir na
            // tela. Outro Voltar agora iria para o app que está embaixo.
            safeModeGuardUntilElapsed = nowElapsed + SAFE_MODE_GUARD_MILLIS
            return
        }
        FocusGuardLogger.log("PowerMenu", "Pedido de Modo Seguro coberto e fechado")
        endPassThrough()
        cancelNativePress()
        clearPendingPrimaryAction()
        safeModeGuardUntilElapsed = nowElapsed + SAFE_MODE_GUARD_MILLIS
        if (!show()) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            return
        }
        showStatus(R.string.protected_power_menu_safe_mode_blocked)
        closeStage = CloseStage.NONE
        closeBackAttempts = 0
        // O pedido ainda pode estar abrindo: o Voltar espera ele ganhar o foco, para
        // não cair no app que está embaixo. A proteção já cobre o pedido.
        mainHandler.removeCallbacks(safeModeBackRunnable)
        mainHandler.postDelayed(safeModeBackRunnable, SAFE_MODE_BACK_DELAY_MILLIS)
        scheduleRecheck()
    }

    /** Só em build de depuração: o teste de ponta a ponta força a liberação do menu. */
    private fun passThroughForcedForTests(): Boolean =
        (service.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            File(service.filesDir, E2E_FORCE_PASS_THROUGH_FILE).exists()

    private fun boundsOf(node: AccessibilityNodeInfo): String {
        val bounds = Rect()
        runCatching { node.getBoundsInScreen(bounds) }
        return "[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}]"
    }

    /**
     * Aciona o botão nativo pelo método pedido; se ele não for aceito, tenta o outro.
     *
     * O clique de acessibilidade vai só ao controle da própria ação. Sem um controle
     * desses, o toque vai ao centro do rótulo, onde o próprio menu decide quem o
     * recebe; nenhum clique sobe até um contêiner, que fecharia o menu.
     */
    private fun pressNativeTarget(
        press: NativePress,
        target: NativeActionTarget,
        method: NativePressMethod,
        onResult: (pressed: Boolean) -> Unit
    ) {
        val control = target.control
        when (method) {
            NativePressMethod.CLICK -> if (control != null && clickControl(control)) {
                onResult(true)
            } else {
                NativeTap(target.tapNode, onResult).start()
            }
            NativePressMethod.TAP -> NativeTap(target.tapNode) { delivered ->
                // Uma sequência cancelada (menu fechado, outro cartão tocado) não
                // pode mais clicar em nada.
                onResult(
                    delivered ||
                        (isCurrentNativePress(press) && control != null && clickControl(control))
                )
            }.start()
        }
    }

    private fun isPrimaryAction(action: Action): Boolean =
        action == Action.POWER_OFF || action == Action.RESTART

    private fun isCurrentNativePress(press: NativePress): Boolean =
        overlayVisible && press.generation == nativePressGeneration

    private fun postNativePress(delayMillis: Long, block: () -> Unit) {
        mainHandler.postAtTime(
            Runnable { block() },
            nativePressToken,
            SystemClock.uptimeMillis() + delayMillis
        )
    }

    /** Abandona a sequência em andamento; os retornos pendentes dela não fazem mais nada. */
    private fun cancelNativePress() {
        nativePressGeneration++
        mainHandler.removeCallbacksAndMessages(nativePressToken)
        activeNativeTap?.abort()
    }

    private fun restoreOverlayTouches() {
        if (!overlayAttached || !overlayVisible) return
        val current = overlay ?: return
        val params = overlayParams ?: return
        val restored = visibleFlags(params.flags)
        if (params.flags == restored) return
        params.flags = restored
        runCatching { windowManager.updateViewLayout(current, params) }
    }

    /** Uma sequência de toques no botão nativo, iniciada por um toque no cartão. */
    private class NativePress(val action: Action, val generation: Int) {
        var delivered = 0
    }

    /**
     * O rótulo da ação no menu nativo e o controle que a executa: o próprio rótulo,
     * o botão em volta dele ou o botão ao lado dele (ícone em cima, texto embaixo).
     * Sem controle reconhecível, [control] é null e o toque vai ao rótulo.
     */
    private inner class NativeActionTarget(
        val label: AccessibilityNodeInfo,
        val control: AccessibilityNodeInfo?
    ) {
        val tapNode: AccessibilityNodeInfo get() = control ?: label

        fun recycle() {
            if (control != null && control !== label) recycleSafely(control)
            recycleSafely(label)
        }
    }

    /**
     * Toque curto (nunca longo, que em alguns fabricantes abre o Modo Seguro) no
     * centro do botão nativo que está sob a proteção.
     *
     * A proteção deixa de receber toques só durante o gesto, e essa troca da janela
     * não vale na hora: ela passa pelo próximo quadro e pelo sistema de janelas antes
     * de chegar à entrada de toques. Um toque enviado logo em seguida cai na própria
     * proteção, no cartão que estiver naquele ponto. Por isso o gesto espera a troca
     * valer, a proteção ignora qualquer toque que ainda chegue nela nesse intervalo e,
     * se o toque injetado foi um deles, ele é repetido uma vez com mais folga.
     */
    private inner class NativeTap(
        private val node: AccessibilityNodeInfo,
        private val onResult: (delivered: Boolean) -> Unit
    ) {
        /** O toque injetado caiu na proteção em vez de chegar ao botão nativo. */
        var missed = false
        private var retryOnMiss = true
        private var finished = false
        private val dispatchRunnable = Runnable { dispatch() }
        private val timeoutRunnable = Runnable { finish(delivered = false) }

        fun start() {
            val current = overlay
            val params = overlayParams
            if (current == null || params == null || !overlayVisible ||
                activeNativeTap != null || tapBounds(refresh = false) == null
            ) {
                finished = true
                onResult(false)
                return
            }
            activeNativeTap = this
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            if (runCatching { windowManager.updateViewLayout(current, params) }.isFailure) {
                finish(delivered = false)
                return
            }
            schedule(NATIVE_TAP_SETTLE_MILLIS)
        }

        fun abort() = finish(delivered = false)

        private fun schedule(settleMillis: Long) {
            mainHandler.removeCallbacks(dispatchRunnable)
            mainHandler.removeCallbacks(timeoutRunnable)
            mainHandler.postDelayed(dispatchRunnable, settleMillis)
            mainHandler.postDelayed(timeoutRunnable, settleMillis + NATIVE_TAP_TIMEOUT_MILLIS)
        }

        /**
         * Área do botão, ou null quando ele não pode ser tocado. Com [refresh], lê a
         * posição de agora: a confirmação de alguns fabricantes anima o botão para
         * outro lugar, e um toque na posição antiga cairia fora dele.
         */
        private fun tapBounds(refresh: Boolean): Rect? {
            val bounds = Rect()
            val readable = runCatching {
                val onScreen = !refresh || (node.refresh() && node.isVisibleToUser)
                if (onScreen) node.getBoundsInScreen(bounds)
                onScreen
            }.getOrDefault(false)
            val metrics = service.resources.displayMetrics
            val tappable = readable && !bounds.isEmpty &&
                bounds.centerX() >= 0 && bounds.centerY() >= 0 &&
                isPlausibleActionTarget(
                    bounds.width(),
                    bounds.height(),
                    metrics.widthPixels,
                    metrics.heightPixels
                )
            return if (tappable) bounds else null
        }

        private fun dispatch() {
            if (finished) return
            val bounds = tapBounds(refresh = true)
            if (bounds == null) {
                finish(delivered = false)
                return
            }
            // Só conta como perdido o toque que chegar à proteção a partir daqui.
            missed = false
            val dispatched = runCatching {
                val path = Path().apply { moveTo(bounds.exactCenterX(), bounds.exactCenterY()) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MILLIS))
                    .build()
                service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            onGestureCompleted()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            finish(delivered = false)
                        }
                    },
                    mainHandler
                )
            }.getOrDefault(false)
            if (!dispatched) finish(delivered = false)
        }

        private fun onGestureCompleted() {
            if (finished) return
            if (missed && retryOnMiss) {
                missed = false
                retryOnMiss = false
                schedule(NATIVE_TAP_RETRY_SETTLE_MILLIS)
                return
            }
            finish(delivered = !missed)
        }

        private fun finish(delivered: Boolean) {
            if (finished) return
            finished = true
            mainHandler.removeCallbacks(dispatchRunnable)
            mainHandler.removeCallbacks(timeoutRunnable)
            if (activeNativeTap === this) activeNativeTap = null
            restoreOverlayTouches()
            onResult(delivered)
        }
    }

    /** Reinício pela API do Device Owner. Sem Device Owner, retorna false. */
    private fun rebootWithDeviceOwner(): Boolean {
        val dpm = service.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as? DevicePolicyManager ?: return false
        if (!runCatching { dpm.isDeviceOwnerApp(service.packageName) }.getOrDefault(false)) {
            return false
        }
        return runCatching {
            dpm.reboot(FocusGuardDeviceAdminReceiver.getComponentName(service))
            true
        }.onFailure { error ->
            FocusGuardLogger.logError("PowerMenu", "Falha ao reiniciar pelo Device Owner", error)
        }.getOrDefault(false)
    }

    private fun hasActivePrimaryActionConfirmation(
        nowElapsed: Long = SystemClock.elapsedRealtime()
    ): Boolean {
        if (pendingPrimaryAction == null || pendingPrimaryActionAtElapsed <= 0L) return false
        if (nowElapsed - pendingPrimaryActionAtElapsed > PRIMARY_ACTION_CONFIRM_WINDOW_MILLIS) {
  clearPendingPrimaryAction()
  return false
        }
        return true
    }

    private fun clearPendingPrimaryAction() {
        pendingPrimaryAction = null
        pendingPrimaryActionAtElapsed = 0L
    }

    /**
     * The first System UI global-actions event can identify the native window
     * more reliably than a later tree rescan after our overlay becomes touchable.
     * Reuse that already-trusted window only for the two primary power actions.
     */
    private fun findTrackedPowerMenuRootForPrimaryAction(): AccessibilityNodeInfo? {
        if (!overlayVisible || !directSignalActive || directMatchedWindowId < 0) return null
        val trackedWindow = service.windows.firstOrNull { it.id == directMatchedWindowId }
            ?: return null
        val root = runCatching { trackedWindow.root }.getOrNull() ?: return null
        val packageName = runCatching { root.packageName?.toString().orEmpty() }
            .getOrDefault("")
        if (packageName.isNotBlank() &&
            !PowerMenuProtectionPolicy.isSystemUiPackage(packageName)
        ) {
            recycleSafely(root)
            return null
        }
        return root
    }

    private fun findNativeActionTarget(action: Action): NativeActionTarget? {
        if (isPrimaryAction(action)) {
            val tracked = findTrackedPowerMenuRootForPrimaryAction()
            val target = tracked?.let { resolveNativeActionTarget(it, action) }
            recycleSafely(tracked)
            if (target != null) return target
        }
        val root = findPowerMenuRoot() ?: return null
        val target = resolveNativeActionTarget(root, action)
        recycleSafely(root)
        return target
    }

    /**
     * Acha o rótulo de [action] e o controle que a executa.
     *
     * Os menus de energia fecham quando o toque ou o clique cai no fundo ou no
     * contêiner dos botões, e alguns ainda deixam o texto fora do botão. O controle
     * escolhido nunca contém outra ação do menu: um nó que contém mais de uma é o
     * contêiner, e acioná-lo fecha o menu sem fazer nada.
     */
    private fun resolveNativeActionTarget(
        root: AccessibilityNodeInfo,
        action: Action
    ): NativeActionTarget? {
        val label = findActionNode(root, action) ?: return null
        val metrics = service.resources.displayMetrics
        val otherCenters = otherActionCenters(root, action)
        val ancestors = mutableListOf<AccessibilityNodeInfo>()
        var current: AccessibilityNodeInfo? = runCatching { label.parent }.getOrNull()
        while (current != null && ancestors.size < MAX_PARENT_DEPTH) {
            ancestors += current
            current = runCatching { current?.parent }.getOrNull()
        }
        recycleSafely(current)

        val labelBox = targetBoxOf(label, action)
        val ancestorBoxes = ancestors.map { targetBoxOf(it, action) }
        // Os botões vizinhos ficam no primeiro contêiner que também guarda outra ação.
        val sharedIndex = PowerMenuActionTargetPolicy.firstSharedContainerIndex(
            ancestorBoxes,
            otherCenters
        )
        val scope = if (sharedIndex >= 0) ancestors[sharedIndex] else root
        val nearby = mutableListOf<AccessibilityNodeInfo>()
        val foreignTextCenters = mutableListOf<TargetPoint>()
        collectNearbyNodes(scope, action, nearby, foreignTextCenters, depth = 0)
        val choice = PowerMenuActionTargetPolicy.chooseActionControl(
            label = labelBox,
            ancestors = ancestorBoxes,
            nearby = nearby.map { targetBoxOf(it, action) },
            otherActionCenters = otherCenters,
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            foreignTextCenters = foreignTextCenters
        )
        val control = when (choice.kind) {
            ControlKind.LABEL -> label
            ControlKind.ANCESTOR -> ancestors[choice.index]
            ControlKind.NEARBY -> nearby[choice.index]
            ControlKind.NONE -> null
        }
        ancestors.forEach { if (it !== control) recycleSafely(it) }
        nearby.forEach { if (it !== control) recycleSafely(it) }
        if (control == null) {
            FocusGuardLogger.log(
                "PowerMenu",
                "Ação $action sem botão próprio reconhecido no menu nativo: o toque vai ao rótulo"
            )
        }
        return NativeActionTarget(label, control)
    }

    /** Centro de cada outra ação na tela; um nó que contém um deles é contêiner. */
    private fun otherActionCenters(root: AccessibilityNodeInfo, action: Action): List<TargetPoint> {
        val centers = linkedSetOf<TargetPoint>()
        val bounds = Rect()
        Action.values().filter { it != action }.forEach { other ->
            PowerMenuProtectionPolicy.termsFor(other).forEach { term ->
                runCatching { root.findAccessibilityNodeInfosByText(term) }
                    .getOrNull()
                    .orEmpty()
                    .forEach { node ->
                        val values = listOf(node.text, node.contentDescription)
                        val belongsToOther = PowerMenuProtectionPolicy.matchesAction(other, values) &&
                            !PowerMenuProtectionPolicy.matchesAction(action, values)
                        val readable = belongsToOther && runCatching {
                            node.isVisibleToUser && run {
                                node.getBoundsInScreen(bounds)
                                !bounds.isEmpty
                            }
                        }.getOrDefault(false)
                        if (readable) centers += TargetPoint(bounds.centerX(), bounds.centerY())
                        recycleSafely(node)
                    }
            }
        }
        return centers.toList()
    }

    /**
     * Os nós clicáveis em volta do rótulo, candidatos a botão da ação, e o centro de
     * cada texto que não é desta ação (Cancelar, outro item do menu, um título).
     */
    private fun collectNearbyNodes(
        parent: AccessibilityNodeInfo,
        action: Action,
        clickables: MutableList<AccessibilityNodeInfo>,
        foreignTextCenters: MutableList<TargetPoint>,
        depth: Int
    ) {
        if (depth >= MAX_TREE_DEPTH) return
        val count = parent.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
        for (index in 0 until count) {
            if (clickables.size >= MAX_NEARBY_CONTROLS) return
            val child = runCatching { parent.getChild(index) }.getOrNull() ?: continue
            collectNearbyNodes(child, action, clickables, foreignTextCenters, depth + 1)
            val box = targetBoxOf(child, action)
            if (box.foreignLabel) foreignTextCenters += TargetPoint(box.centerX, box.centerY)
            if (box.clickable && clickables.size < MAX_NEARBY_CONTROLS) {
                clickables += child
            } else {
                recycleSafely(child)
            }
        }
    }

    private fun targetBoxOf(node: AccessibilityNodeInfo, action: Action): TargetBox {
        val bounds = Rect()
        val visible = runCatching {
            node.getBoundsInScreen(bounds)
            node.isVisibleToUser
        }.getOrDefault(false)
        if (!visible) return TargetBox(0, 0, 0, 0, clickable = false)
        val ownText = runCatching { listOf(node.text, node.contentDescription) }
            .getOrDefault(emptyList())
            .filter { !it.isNullOrBlank() }
        return TargetBox(
            left = bounds.left,
            top = bounds.top,
            right = bounds.right,
            bottom = bounds.bottom,
            clickable = isClickableNode(node),
            foreignLabel = ownText.isNotEmpty() &&
                !PowerMenuProtectionPolicy.matchesAction(action, ownText)
        )
    }

    // Some OEM accessibility nodes advertise ACTION_CLICK even when isClickable is
    // false. Asking for ACTION_CLICK is safe: this path never forwards ACTION_LONG_CLICK.
    private fun isClickableNode(node: AccessibilityNodeInfo): Boolean = runCatching {
        node.isClickable ||
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
    }.getOrDefault(false)

    /**
     * Picks the native control for [action]. A menu can mention an action in more
     * than one place (a hint sentence, a label beside the real button, a control
     * that is no longer on screen), so the candidates are ranked instead of
     * taking the first match.
     */
    private fun findActionNode(root: AccessibilityNodeInfo, action: Action): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestScore = -1
        // Fast path for the common AOSP/OEM case where labels are searchable.
        PowerMenuProtectionPolicy.termsFor(action).forEach { term ->
            val nodes = runCatching { root.findAccessibilityNodeInfosByText(term) }
                .getOrNull()
                .orEmpty()
            nodes.forEach { node ->
                val score = actionNodeScoreOf(node, action)
                if (score > bestScore) {
                    recycleSafely(best)
                    best = node
                    bestScore = score
                } else {
                    recycleSafely(node)
                }
            }
        }

        // Samsung and other OEM menus may expose the actionable row primarily by
        // contentDescription/resource id rather than searchable visible text.
        return best ?: findActionNodeInTree(root, action, depth = 0)
    }

    private fun actionNodeScoreOf(node: AccessibilityNodeInfo, action: Action): Int {
        if (!nodeMatchesAction(node, action)) return -1
        return actionNodeScore(
            visibleToUser = runCatching { node.isVisibleToUser }.getOrDefault(false),
            exactLabel = PowerMenuProtectionPolicy.isExactActionLabel(
                action,
                listOf(node.text, node.contentDescription)
            ),
            clickable = runCatching { node.isClickable }.getOrDefault(false)
        )
    }

    private fun findActionNodeInTree(
        parent: AccessibilityNodeInfo,
        action: Action,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth >= MAX_TREE_DEPTH) return null
        val count = parent.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
        for (index in 0 until count) {
            val child = runCatching { parent.getChild(index) }.getOrNull() ?: continue
            if (nodeMatchesAction(child, action)) {
                return child
            }
            val descendant = findActionNodeInTree(child, action, depth + 1)
            if (descendant != null) {
                recycleSafely(child)
                return descendant
            }
            recycleSafely(child)
        }
        return null
    }

    private fun nodeMatchesAction(node: AccessibilityNodeInfo, action: Action): Boolean {
        return PowerMenuProtectionPolicy.matchesAction(
            action,
            listOf(node.text, node.contentDescription, node.viewIdResourceName)
        ) || resourceIdMatchesAction(action, node.viewIdResourceName)
    }

    /** Clique de acessibilidade só no controle escolhido; nunca sobe até um contêiner. */
    private fun clickControl(control: AccessibilityNodeInfo): Boolean = runCatching {
        control.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }.getOrDefault(false)

    /**
     * Returns only a System UI root that independently matches the power-menu
     * signature. When an event is available, its window is checked first.
     */
    private fun findPowerMenuRoot(
        event: AccessibilityEvent? = null,
        scanAllWindows: Boolean = true
    ): AccessibilityNodeInfo? {
        val windows = service.windows
        val eventWindowId = event?.windowId

        if (event != null && eventWindowId != null) {
            val eventWindow = windows.firstOrNull { it.id == eventWindowId }
            val root = runCatching { eventWindow?.root }.getOrNull()
            if (root != null) {
                if (rootMatchesPowerMenu(root, event)) return root
                recycleSafely(root)
            }
        }

        if (!scanAllWindows) return null

        windows.forEach { window ->
            if (eventWindowId != null && window.id == eventWindowId) return@forEach
            val root = runCatching { window.root }.getOrNull() ?: return@forEach
            if (rootMatchesPowerMenu(root, null)) return root
            recycleSafely(root)
        }
        return null
    }

    private fun rootMatchesPowerMenu(
        root: AccessibilityNodeInfo,
        event: AccessibilityEvent?
    ): Boolean {
        val packageName = runCatching { root.packageName?.toString().orEmpty() }
            .getOrDefault("")
        if (!PowerMenuProtectionPolicy.isSystemUiPackage(packageName)) return false

        val values = mutableListOf<CharSequence?>()
        event?.let {
            values.addAll(it.text)
            values.add(it.contentDescription)
        }
        collectText(root, values, 0)
        return PowerMenuProtectionPolicy.classifyDirect(
            packageName = packageName,
            className = event?.className?.toString()
                ?: root.className?.toString().orEmpty(),
            values = values
        ) == DirectDecision.MATCH
    }

    private fun collectText(
        node: AccessibilityNodeInfo,
        output: MutableList<CharSequence?>,
        depth: Int
    ) {
        if (depth > MAX_TREE_DEPTH || output.size >= MAX_TEXT_VALUES) return
        output += node.text
        output += node.contentDescription
        output += node.viewIdResourceName
        val count = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
        for (index in 0 until count) {
            if (output.size >= MAX_TEXT_VALUES) break
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            try {
                collectText(child, output, depth + 1)
            } finally {
                recycleSafely(child)
            }
        }
    }

    private fun scheduleRecheck() {
        if (passThroughAction != null) return
        if (!shouldScheduleRecheck(recheckScheduled, screenOff)) return
        recheckScheduled = true
        mainHandler.postDelayed(recheckRunnable, RECHECK_DELAY_MILLIS)
    }

    private val recheckRunnable = Runnable {
        recheckScheduled = false
        if (screenOff) return@Runnable

        val root = findPowerMenuRoot()
        val nowElapsed = SystemClock.elapsedRealtime()
        if (root != null) reliableWindowObserved = true
        val directWindowStillPresent = directSignalActive &&
            directMatchedWindowId >= 0 &&
            service.windows.any { it.id == directMatchedWindowId }
        val undefinedWindowGraceActive = directSignalActive &&
            directMatchedWindowId < 0 &&
            nowElapsed - directSignalAtElapsed <= UNDEFINED_WINDOW_GRACE_MILLIS
        val primaryConfirmationPending = hasActivePrimaryActionConfirmation(nowElapsed)
        // Um pedido de Modo Seguro coberto segue coberto enquanto existir.
        val safeModeGuardActive = nowElapsed < safeModeGuardUntilElapsed
        val safeModePromptPresent = safeModeGuardActive && findSafeModePrompt()
        if (safeModePromptPresent) {
            safeModeGuardUntilElapsed = nowElapsed + SAFE_MODE_GUARD_MILLIS
        }
        val presence = when {
            root != null || directWindowStillPresent || safeModePromptPresent ->
                PowerMenuPresence.PRESENT
            // Logo depois de cobrir um pedido de Modo Seguro, ele pode sumir e voltar
            // da lista de janelas enquanto abre: a proteção não sai por isso.
            primaryConfirmationPending || safeModeGuardActive -> PowerMenuPresence.UNKNOWN
            reliableWindowObserved -> PowerMenuPresence.ABSENT_CONFIRMED
            else -> PowerMenuPresence.UNKNOWN
        }
        when (recheckDecision(
            overlayVisible = overlayVisible,
            presence = presence,
            visibleForMillis = (nowElapsed - overlayShownAtElapsed).coerceAtLeast(0L),
            closeStage = closeStage,
            closeStageForMillis = (nowElapsed - closeStageAtElapsed).coerceAtLeast(0L),
            closeBackAttempts = closeBackAttempts,
            unconfirmedSignalGraceExpired = directSignalActive &&
                directMatchedWindowId < 0 &&
                !undefinedWindowGraceActive
        )) {
            RecheckDecision.HIDE -> dismiss()
            RecheckDecision.KEEP_CHECKING -> scheduleRecheck()
            RecheckDecision.REQUEST_BACK -> requestNativeBackClose()
        }
        recycleSafely(root)
    }

    private fun requestExplicitCancelClose() {
        if (!overlayVisible) return
        // Cancelar também interrompe um Desligar/Reiniciar que ainda esteja sendo
        // confirmado: nada mais é acionado no menu nativo depois deste toque.
        cancelNativePress()
        clearPendingPrimaryAction()
        FocusGuardLogger.log("PowerMenu", "Cancelar tocado na proteção")
        requestNativeBackClose()
    }

    /** Onde cada cartão da proteção ficou na tela: o registro mostra o que foi tocado. */
    private fun logShieldLayout() {
        if (!overlayVisible) return
        val cards = buildList {
            actionCards.forEach { (action, view) -> add("$action=${screenBoundsOf(view)}") }
            cancelButton?.let { add("CANCEL=${screenBoundsOf(it)}") }
        }
        FocusGuardLogger.log("PowerMenu", "Proteção exibida: ${cards.joinToString(" ")}")
    }

    private fun screenBoundsOf(view: View): String {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return "[${location[0]},${location[1]}][${location[0] + view.width},${location[1] + view.height}]"
    }

    /** Texto, posição e se aceita clique: o que o registro precisa para achar o botão. */
    private fun describeNode(node: AccessibilityNodeInfo): String = runCatching {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val label = (node.text ?: node.contentDescription)?.toString().orEmpty().take(40)
        "'$label' ${bounds.toShortString()} clicável=${isClickableNode(node)}" +
            " id=${node.viewIdResourceName.orEmpty().substringAfterLast('/')}"
    }.getOrDefault("nó ilegível")

    private fun requestNativeBackClose() {
        if (!overlayVisible) return
        closeStage = CloseStage.BACK_REQUESTED
        closeStageAtElapsed = SystemClock.elapsedRealtime()
        closeBackAttempts += 1
        val accepted = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        FocusGuardLogger.log("PowerMenu", "Voltar pedido ao menu nativo: aceito=$accepted")
        scheduleRecheck()
    }

    private fun resetDetectionState() {
        directSignalActive = false
        directMatchedWindowId = -1
        directSignalAtElapsed = 0L
        reliableWindowObserved = false
        closeStage = CloseStage.NONE
        closeStageAtElapsed = 0L
        closeBackAttempts = 0
        screenOff = false
        clearPendingPrimaryAction()
        cancelNativePress()
    }

    private fun showStatus(resId: Int) {
        statusText?.apply {
            setText(resId)
            visibility = View.VISIBLE
        }
    }

    private fun showConfirmStatus(action: Action) {
        val actionLabel = service.getString(
            if (action == Action.POWER_OFF) {
                R.string.protected_power_menu_power_off
            } else {
                R.string.protected_power_menu_restart
            }
        )
        statusText?.apply {
            text = service.getString(R.string.protected_power_menu_confirm_action, actionLabel)
            visibility = View.VISIBLE
        }
    }

    private fun recycleSafely(node: AccessibilityNodeInfo?) {
        if (node == null) return
        runCatching { node.recycle() }
    }

    companion object {
        /**
         * Desligar e Reiniciar começam pelo toque real: há menus que aceitam o clique
         * de acessibilidade nesses botões e não desligam nem reiniciam (num aparelho,
         * Reiniciar recebia quatro toques e o menu seguia pedindo confirmação, enquanto
         * Desligar, que já começava pelo toque, funcionava). Emergência e Informações
         * médicas começam pelo clique, que não precisa abrir a proteção aos toques. A
         * cada nova tentativa o método alterna.
         */
        internal fun nativePressMethod(action: Action, attempt: Int): NativePressMethod {
            val tapFirst = action == Action.POWER_OFF || action == Action.RESTART
            val firstMethodTurn = attempt % 2 == 0
            return if (firstMethodTurn == tapFirst) NativePressMethod.TAP else NativePressMethod.CLICK
        }

        /**
         * O botão nativo sumir depois de acionado é o sinal de que o Android assumiu.
         * Se ele continua na tela, ou o comando foi ignorado ou o menu pede
         * confirmação: nos dois casos o próximo passo é acioná-lo de novo.
         */
        internal fun nativePressStep(
            attempt: Int,
            controlPresent: Boolean,
            lookupRetried: Boolean,
            maxAttempts: Int
        ): NativePressStep = when {
            controlPresent && attempt < maxAttempts -> NativePressStep.PRESS
            controlPresent -> NativePressStep.DONE_EXHAUSTED
            attempt > 0 -> NativePressStep.DONE_SENT
            !lookupRetried -> NativePressStep.RETRY_LOOKUP
            else -> NativePressStep.DONE_UNAVAILABLE
        }

        /** Na tela vale mais que rótulo exato, que vale mais que ser clicável. */
        internal fun actionNodeScore(
            visibleToUser: Boolean,
            exactLabel: Boolean,
            clickable: Boolean
        ): Int = (if (visibleToUser) SCORE_VISIBLE else 0) +
            (if (exactLabel) SCORE_EXACT_LABEL else 0) +
            (if (clickable) 1 else 0)

        /** Um botão de ação ocupa uma parte pequena da tela; o fundo do menu, não. */
        internal fun isPlausibleActionTarget(
            width: Int,
            height: Int,
            screenWidth: Int,
            screenHeight: Int
        ): Boolean = PowerMenuActionTargetPolicy.isPlausibleActionTarget(
            width,
            height,
            screenWidth,
            screenHeight
        )

        internal fun powerMatchOverlayDecision(
            powerMatched: Boolean,
            overlayShown: Boolean
        ): PowerMatchOverlayDecision = when {
            !powerMatched -> PowerMatchOverlayDecision.PASS
            overlayShown -> PowerMatchOverlayDecision.SHIELD_AND_CONSUME
            else -> PowerMatchOverlayDecision.REQUEST_BACK_FALLBACK
        }

        internal fun recheckDecision(
            overlayVisible: Boolean,
            presence: PowerMenuPresence,
            visibleForMillis: Long,
            closeStage: CloseStage,
            closeStageForMillis: Long,
            closeBackAttempts: Int = 0,
            unconfirmedSignalGraceExpired: Boolean
        ): RecheckDecision = when {
            !overlayVisible -> RecheckDecision.HIDE
            presence == PowerMenuPresence.ABSENT_CONFIRMED -> RecheckDecision.HIDE
            // A class-only/undefined-window signal that never became a real
            // SystemUI power-menu root is a false-positive candidate. Hide it
            // without injecting navigation into the foreground app.
            unconfirmedSignalGraceExpired -> RecheckDecision.HIDE
            closeStage == CloseStage.BACK_REQUESTED &&
                closeStageForMillis >= BACK_RETRY_MILLIS &&
                presence == PowerMenuPresence.PRESENT &&
                closeBackAttempts < MAX_AUTOMATIC_BACK_ATTEMPTS -> RecheckDecision.REQUEST_BACK
            closeStage == CloseStage.BACK_REQUESTED &&
                closeStageForMillis >= BACK_UNKNOWN_GIVE_UP_MILLIS &&
                presence == PowerMenuPresence.UNKNOWN -> RecheckDecision.HIDE
            closeStage != CloseStage.NONE -> RecheckDecision.KEEP_CHECKING
            visibleForMillis >= MAX_OVERLAY_VISIBLE_MILLIS &&
                presence == PowerMenuPresence.PRESENT -> RecheckDecision.REQUEST_BACK
            visibleForMillis >= MAX_OVERLAY_VISIBLE_MILLIS &&
                presence == PowerMenuPresence.UNKNOWN -> RecheckDecision.HIDE
            else -> RecheckDecision.KEEP_CHECKING
        }

        internal fun hiddenFlags(flags: Int): Int =
            flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE

        internal fun visibleFlags(flags: Int): Int =
            (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()) or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE

        internal fun shouldScheduleRecheck(
            alreadyScheduled: Boolean,
            screenOff: Boolean = false
        ): Boolean = !alreadyScheduled && !screenOff

        internal fun shouldConsumeExternalWindowEvent(): Boolean = false

        internal fun shouldRecheckAfterFeedbackInterrupt(
            overlayVisible: Boolean
        ): Boolean = overlayVisible

        internal fun shouldKeepPowerOverlayOnScreenOff(
            overlayVisible: Boolean
        ): Boolean = overlayVisible

        internal fun shouldRecheckPowerOverlayOnScreenOn(
            overlayVisible: Boolean
        ): Boolean = overlayVisible

        /**
         * Só uma janela nova ou trocada pode ser o menu de energia aparecendo. Uma
         * mudança de conteúdo é conferida só na janela do próprio evento.
         */
        internal fun shouldScanAllWindowsForPowerMenu(eventType: Int): Boolean =
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

        /** Uma mudança de conteúdo só abre a proteção com a janela do evento confirmando. */
        internal fun contentChangeNeedsWindowConfirmation(
            eventType: Int,
            overlayVisible: Boolean
        ): Boolean = !overlayVisible &&
            eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

        /**
         * Com o menu do sistema liberado: o menu fechar encerra a liberação (depois de
         * um instante, para não confundir a troca de tela com o fim), e o prazo
         * esgotado com o menu aberto devolve a proteção.
         */
        internal fun passThroughDecision(menuPresent: Boolean, elapsedMillis: Long): PassThroughDecision =
            when {
                !menuPresent && elapsedMillis >= PASS_THROUGH_MIN_MILLIS -> PassThroughDecision.END
                elapsedMillis >= PASS_THROUGH_WINDOW_MILLIS -> PassThroughDecision.COVER_AGAIN
                else -> PassThroughDecision.KEEP
            }

        /** Eventos que trazem o texto de um pedido de Modo Seguro na tela. */
        internal fun isSafeModeEventType(eventType: Int): Boolean =
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED

        internal fun shouldInspectExactPowerWindow(
            packageName: String,
            relevantEvent: Boolean
        ): Boolean = relevantEvent && packageName.isBlank()

        internal fun resourceIdMatchesAction(
            action: Action,
            viewIdResourceName: String?
        ): Boolean {
            val id = viewIdResourceName
                ?.substringAfterLast('/')
                ?.lowercase()
                .orEmpty()
            if (id.isBlank()) return false
            return when (action) {
                Action.POWER_OFF -> id.contains("power_off") ||
                    id.contains("poweroff") ||
                    id.contains("shutdown") ||
                    id.contains("shut_down")
                Action.RESTART -> id.contains("restart") || id.contains("reboot")
                Action.EMERGENCY -> id.contains("emergency")
                Action.MEDICAL_INFO -> id.contains("medical")
            }
        }

        const val MAX_PARENT_DEPTH = 8
        const val PRIMARY_SENT_FOLLOW_UP_MILLIS = 2_000L
        const val PASS_THROUGH_CHECK_MILLIS = 400L
        const val PASS_THROUGH_MIN_MILLIS = 800L
        const val PASS_THROUGH_WINDOW_MILLIS = 15_000L
        const val PASS_THROUGH_BANNER_TOP_DP = 56
        const val SAFE_MODE_GUARD_MILLIS = 5_000L
        const val SAFE_MODE_BACK_DELAY_MILLIS = 250L
        val SAFE_MODE_PROBE_DELAYS_MILLIS = longArrayOf(120L, 400L, 900L, 1_500L)
        const val E2E_FORCE_PASS_THROUGH_FILE = "e2e_power_menu_pass_through"
        const val MAX_NEARBY_CONTROLS = 40
        const val MAX_TREE_DEPTH = 12
        const val MAX_CHILDREN_PER_NODE = 30
        const val MAX_TEXT_VALUES = 300
        const val NATIVE_ACTION_RETRY_DELAY_MILLIS = 180L
        const val TAP_DURATION_MILLIS = 40L
        const val NATIVE_TAP_SETTLE_MILLIS = 120L
        const val NATIVE_TAP_RETRY_SETTLE_MILLIS = 300L
        const val NATIVE_TAP_TIMEOUT_MILLIS = 1_500L
        const val PRIMARY_PRESS_VERIFY_DELAY_MILLIS = 450L
        const val MAX_PRIMARY_PRESS_ATTEMPTS = 4
        const val MAX_ACTION_TARGET_SCREEN_FRACTION =
            PowerMenuActionTargetPolicy.MAX_ACTION_TARGET_SCREEN_FRACTION
        private const val SCORE_VISIBLE = 4
        private const val SCORE_EXACT_LABEL = 2
        const val PRIMARY_ACTION_CONFIRM_WINDOW_MILLIS = 10_000L
        const val RECHECK_DELAY_MILLIS = 350L
        const val UNDEFINED_WINDOW_GRACE_MILLIS = 1_050L
        const val BACK_RETRY_MILLIS = 1_050L
        const val BACK_UNKNOWN_GIVE_UP_MILLIS = 2_100L
        const val MAX_AUTOMATIC_BACK_ATTEMPTS = 2
        const val MAX_OVERLAY_VISIBLE_MILLIS = 30_000L
    }

}
