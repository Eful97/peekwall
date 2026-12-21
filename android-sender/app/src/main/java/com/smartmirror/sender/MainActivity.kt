package com.smartmirror.sender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanIntentResult
import com.journeyapps.barcodescanner.ScanOptions
import com.smartmirror.sender.capture.AudioStatus
import com.smartmirror.sender.pairing.PinValidation
import com.smartmirror.sender.pairing.PinValidator
import com.smartmirror.sender.pairing.QrPairingUriParser
import com.smartmirror.sender.pairing.QrParseResult
import com.smartmirror.sender.protocol.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Sender UI: pick a TV found on the Wi-Fi (PIN), scan a QR, or type an address.
 *
 * Flow: request → permissions (first time) → connect and pair → capture consent →
 * foreground service. All session state lives in [SenderController]; this activity only
 * renders it, so leaving the app does not interrupt streaming.
 */
class MainActivity : AppCompatActivity() {

    private companion object {
        /** Process-wide: the activity may be recreated behind the consent dialog. */
        private var consentLaunched = false
        private var awaitingPermissions: StreamRequest? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var discovery: TvDiscovery

    private lateinit var idlePanel: LinearLayout
    private lateinit var tvList: LinearLayout
    private lateinit var searchingRow: View
    private lateinit var qualityButton: Button
    private lateinit var sessionPanel: LinearLayout
    private lateinit var phaseDot: View
    private lateinit var phaseView: TextView
    private lateinit var screenView: TextView
    private lateinit var audioView: TextView
    private lateinit var privacyView: TextView
    private lateinit var stopButton: Button
    private lateinit var messageView: TextView
    private var roomDialog: AlertDialog? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            ScreenCaptureService.startCapture(this, result.resultCode, data)
        } else {
            SenderController.stop(messageRes = R.string.error_capture_denied)
        }
    }

    private val qrLauncher = registerForActivityResult(ScanContract()) { result: ScanIntentResult ->
        val contents = result.contents ?: return@registerForActivityResult
        when (val parsed = QrPairingUriParser.parse(contents)) {
            is QrParseResult.Success -> {
                val uri = parsed.uri
                connect(StreamRequest(host = uri.host, port = uri.port, roomId = uri.roomId, qrCode = uri.code))
            }

            is QrParseResult.Failure -> SenderController.stop(messageRes = R.string.error_bad_qr)
        }
    }

    /** Whatever the answer, mirroring goes on: only sound or the notification may be missing. */
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        awaitingPermissions?.let { SenderController.begin(this, it) }
        awaitingPermissions = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        discovery = TvDiscovery(this, ::renderTvs)
        scope.launch {
            SenderController.state.collectLatest { state -> render(state) }
        }
        offerCrashReport()
    }

    override fun onStart() {
        super.onStart()
        discovery.start()
    }

    override fun onResume() {
        super.onResume()
        render(SenderController.state.value)
    }

    override fun onStop() {
        discovery.stop()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        roomDialog?.dismiss()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Actions
    // ---------------------------------------------------------------------

    private fun connect(request: StreamRequest) {
        val missing = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty() || Settings.askedPermissions(this)) {
            SenderController.begin(this, request)
            return
        }
        // "Record audio" alone would look like eavesdropping: say what it is for.
        AlertDialog.Builder(this)
            .setTitle(R.string.permissions_title)
            .setMessage(R.string.permissions_message)
            .setPositiveButton(R.string.action_continue) { _, _ ->
                Settings.setAskedPermissions(this)
                awaitingPermissions = request
                permissionLauncher.launch(missing.toTypedArray())
            }
            .show()
    }

    private fun scanQr() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(getString(R.string.scan_prompt))
            setBeepEnabled(false)
            setOrientationLocked(false)
        }
        qrLauncher.launch(options)
    }

    private fun launchConsent() {
        consentLaunched = true
        val manager = getSystemService(MediaProjectionManager::class.java)
        // Android 14+ defaults to "share one app": mirroring wants the whole screen.
        val consent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        projectionLauncher.launch(consent)
    }

    private fun askPin(request: StreamRequest, error: String? = null) {
        val pinInput = pinInput().apply { this.error = error }
        val name = request.screenName ?: getString(R.string.screen_generic)
        formDialog(getString(R.string.pin_title, name), R.string.pin_message, pinInput) {
            val pin = readPin(pinInput) ?: return@formDialog false
            connect(request.copy(pin = pin))
            true
        }
    }

    private fun askAddress() {
        val addressInput = input(R.string.hint_address, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        addressInput.setText(Settings.lastAddress(this))
        val pinInput = pinInput()
        formDialog(getString(R.string.action_address), R.string.address_message, addressInput, pinInput) {
            val address = addressInput.text.toString().trim()
            val host = address.substringBefore(':')
            val port = if (':' in address) address.substringAfter(':').toIntOrNull() else Protocol.PORT
            if (!host.matches(Regex("[A-Za-z0-9.-]+")) || port == null || port !in 1..65535) {
                addressInput.error = getString(R.string.error_invalid_address)
                return@formDialog false
            }
            val pin = readPin(pinInput) ?: return@formDialog false
            Settings.setLastAddress(this, address)
            connect(StreamRequest(host = host, port = port, pin = pin))
            true
        }
    }

    private fun readPin(field: EditText): String? {
        val pin = field.text.toString().trim()
        if (PinValidator.validate(pin) == PinValidation.Valid) return pin
        field.error = getString(R.string.error_invalid_pin)
        return null
    }

    /** [onConfirm] returns false to keep the dialog open, with the error on its field. */
    private fun formDialog(title: String, @StringRes message: Int, vararg fields: EditText, onConfirm: () -> Boolean) {
        val form = column().apply { setPadding(dp(24), dp(12), dp(24), 0) }
        fields.forEach { form.addView(it, spaced(8)) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(form)
            .setPositiveButton(R.string.action_connect, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (onConfirm()) dialog.dismiss() }
        (fields.firstOrNull { it.text.isEmpty() } ?: fields.first()).requestFocus()
    }

    private fun chooseQuality() {
        val labels = arrayOf(getString(R.string.quality_sharp), getString(R.string.quality_smooth))
        AlertDialog.Builder(this)
            .setTitle(R.string.quality_title)
            .setSingleChoiceItems(labels, if (Settings.isSmooth(this)) 1 else 0) { dialog, index ->
                Settings.setSmooth(this, index == 1)
                renderQuality()
                dialog.dismiss()
            }
            .show()
    }

    private fun offerCrashReport() {
        val file = PeekwallApp.crashFile(this)
        if (!file.exists()) return
        val report = file.readText()
        AlertDialog.Builder(this)
            .setTitle(R.string.crash_title)
            .setMessage(R.string.crash_message)
            .setPositiveButton(R.string.crash_share) { _, _ ->
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
                startActivity(Intent.createChooser(send, null))
            }
            .setNegativeButton(R.string.crash_discard, null)
            .setOnDismissListener { file.delete() }
            .show()
    }

    // ---------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------

    private fun render(state: SenderUiState) {
        val idle = state.phase == Phase.IDLE
        idlePanel.visibility = visibleIf(idle)
        sessionPanel.visibility = visibleIf(!idle)
        if (state.phase != Phase.CONSENT) consentLaunched = false

        phaseView.setText(phaseText(state.phase))
        phaseDot.backgroundTintList = ColorStateList.valueOf(getColor(phaseColor(state.phase)))
        screenView.text = state.screenName
        screenView.visibility = visibleIf(state.screenName != null)
        val capturing = state.phase >= Phase.STARTING
        val audio = audioText(state)
        audioView.text = audio?.let(::getString)
        audioView.visibility = visibleIf(capturing && audio != null)
        privacyView.visibility = visibleIf(capturing)
        stopButton.setText(if (capturing) R.string.action_stop else R.string.action_cancel)

        val message = state.messageRes?.let { resource ->
            state.messageArg?.let { getString(resource, it) } ?: getString(resource)
        }
        messageView.text = message
        messageView.setTextColor(getColor(if (state.isError) R.color.danger else R.color.text_muted))
        messageView.visibility = visibleIf(message != null)

        // Dialogs and the consent screen need a resumed activity; onResume renders again.
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (state.phase == Phase.CONSENT && !consentLaunched) launchConsent()
        state.pinRetry?.let {
            SenderController.pinRetryShown()
            askPin(it, message)
        }
        renderRoomChoices(state)
    }

    private fun renderRoomChoices(state: SenderUiState) {
        if (state.roomChoices.isEmpty()) {
            roomDialog?.dismiss()
            roomDialog = null
            return
        }
        if (roomDialog != null) return
        val rooms = state.roomChoices
        roomDialog = AlertDialog.Builder(this)
            .setTitle(R.string.choose_screen)
            .setItems(rooms.map { "${it.name} · ${it.roomId}" }.toTypedArray()) { _, index ->
                SenderController.chooseRoom(rooms[index].roomId)
            }
            .setOnCancelListener { SenderController.stop() }
            .show()
    }

    private fun renderTvs(tvs: List<FoundTv>) {
        searchingRow.visibility = visibleIf(tvs.isEmpty())
        tvList.removeAllViews()
        for (tv in tvs) {
            val item = column().apply {
                setBackgroundResource(R.drawable.btn_secondary)
                setPadding(dp(18), dp(14), dp(18), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    SenderController.messageShown()
                    askPin(StreamRequest(host = tv.host, port = tv.port, screenName = tv.name))
                }
            }
            item.addView(text(18f).apply {
                text = tv.name
                typeface = Typeface.DEFAULT_BOLD
            })
            item.addView(text(14f, R.color.text_muted).apply { setText(R.string.tv_action) })
            tvList.addView(item, spaced(8))
        }
    }

    private fun renderQuality() {
        qualityButton.setText(if (Settings.isSmooth(this)) R.string.quality_smooth else R.string.quality_sharp)
    }

    private fun visibleIf(condition: Boolean) = if (condition) View.VISIBLE else View.GONE

    @StringRes
    private fun audioText(state: SenderUiState): Int? = when (state.audioStatus) {
        AudioStatus.UNAVAILABLE_DRM -> R.string.audio_unavailable_drm
        AudioStatus.UNAVAILABLE_PERMISSION -> R.string.audio_unavailable_permission
        AudioStatus.UNSUPPORTED_OS, AudioStatus.UNAVAILABLE_BRIDGE -> R.string.audio_unavailable_bridge
        AudioStatus.AVAILABLE, AudioStatus.UNKNOWN -> if (state.audioStreaming) R.string.audio_available else null
    }

    @StringRes
    private fun phaseText(phase: Phase): Int = when (phase) {
        Phase.IDLE, Phase.CONNECTING -> R.string.phase_connecting
        Phase.CONSENT -> R.string.phase_consent
        Phase.STARTING -> R.string.phase_starting
        Phase.LIVE -> R.string.phase_live
        Phase.RECONNECTING -> R.string.phase_reconnecting
    }

    @ColorRes
    private fun phaseColor(phase: Phase): Int = when (phase) {
        Phase.LIVE -> R.color.success
        Phase.RECONNECTING -> R.color.warning
        else -> R.color.info
    }

    // ---------------------------------------------------------------------
    // UI construction
    // ---------------------------------------------------------------------

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            fitsSystemWindows = true
            isFillViewport = true
        }
        val column = column().apply { setPadding(dp(20), dp(24), dp(20), dp(24)) }
        scroll.addView(column)
        setContentView(scroll)

        val header = row()
        header.addView(
            ImageView(this).apply {
                setImageResource(R.mipmap.ic_launcher)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(48), dp(48)),
        )
        header.addView(text(24f).apply {
            setText(R.string.app_name)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), 0, 0, 0)
        })
        column.addView(header)

        messageView = text(15f).apply {
            setBackgroundResource(R.drawable.card)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        column.addView(messageView, spaced(20))

        buildIdlePanel()
        column.addView(idlePanel, fill())
        buildSessionPanel()
        column.addView(sessionPanel, fill())
    }

    private fun buildIdlePanel() {
        idlePanel = column()
        idlePanel.addView(text(14f, R.color.text_muted).apply { setText(R.string.section_nearby) }, spaced(28))

        val searching = card()
        val searchingTitle = row()
        searchingTitle.addView(
            ProgressBar(this).apply { indeterminateTintList = ColorStateList.valueOf(getColor(R.color.info)) },
            LinearLayout.LayoutParams(dp(22), dp(22)),
        )
        searchingTitle.addView(text(17f).apply {
            setText(R.string.searching)
            setPadding(dp(12), 0, 0, 0)
        })
        searching.addView(searchingTitle)
        searching.addView(text(14f, R.color.text_muted).apply { setText(R.string.searching_hint) }, spaced(8))
        searchingRow = searching
        idlePanel.addView(searching, spaced(8))
        tvList = column()
        idlePanel.addView(tvList)

        // Pushes the actions to the bottom, within thumb reach.
        idlePanel.addView(View(this), LinearLayout.LayoutParams(0, dp(24), 1f))

        idlePanel.addView(
            button(R.drawable.btn_primary, R.color.accent_ink) {
                SenderController.messageShown()
                scanQr()
            }.apply {
                setText(R.string.action_scan_qr)
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
            },
            spaced(0, 60),
        )
        idlePanel.addView(
            button(R.drawable.btn_secondary, R.color.text) {
                SenderController.messageShown()
                askAddress()
            }.apply { setText(R.string.action_address) },
            spaced(12),
        )
        idlePanel.addView(text(14f, R.color.text_muted).apply { setText(R.string.quality_title) }, spaced(20))
        qualityButton = button(R.drawable.btn_secondary, R.color.text) { chooseQuality() }
        idlePanel.addView(qualityButton, spaced(6))
        renderQuality()
    }

    private fun buildSessionPanel() {
        sessionPanel = column()
        val card = card()
        val phaseRow = row()
        phaseDot = View(this).apply { setBackgroundResource(R.drawable.badge) }
        phaseRow.addView(phaseDot, LinearLayout.LayoutParams(dp(12), dp(12)))
        phaseView = text(20f).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), 0, 0, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        phaseRow.addView(phaseView)
        card.addView(phaseRow)
        screenView = text(17f)
        card.addView(screenView, spaced(10))
        audioView = text(14f, R.color.text_muted)
        card.addView(audioView, spaced(4))
        sessionPanel.addView(card, spaced(28))
        privacyView = text(14f, R.color.text_muted).apply { setText(R.string.privacy_hint) }
        sessionPanel.addView(privacyView, spaced(16))

        sessionPanel.addView(View(this), LinearLayout.LayoutParams(0, dp(24), 1f))
        stopButton = button(R.drawable.btn_danger, R.color.danger) { SenderController.stop() }.apply { textSize = 18f }
        sessionPanel.addView(stopButton, spaced(0, 60))
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun card() = column().apply {
        setBackgroundResource(R.drawable.card)
        setPadding(dp(18), dp(16), dp(18), dp(16))
    }

    private fun fill() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)

    /** Full width, with a top margin and an optional fixed height. */
    private fun spaced(top: Int, height: Int? = null) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        height?.let(::dp) ?: ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(top) }

    private fun text(size: Float, @ColorRes color: Int = R.color.text): TextView = TextView(this).apply {
        textSize = size
        setTextColor(getColor(color))
    }

    private fun input(@StringRes hintResource: Int, type: Int) = EditText(this).apply {
        hint = getString(hintResource)
        inputType = type
        setSingleLine()
        textSize = 18f
        setBackgroundResource(R.drawable.input)
        setPadding(dp(14), dp(14), dp(14), dp(14))
    }

    private fun pinInput() = input(R.string.hint_pin, InputType.TYPE_CLASS_NUMBER).apply {
        filters = arrayOf<InputFilter>(InputFilter.LengthFilter(PinValidator.LENGTH))
    }

    private fun button(background: Int, @ColorRes color: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            isAllCaps = false
            setBackgroundResource(background)
            setTextColor(getColor(color))
            stateListAnimator = null
            minHeight = dp(52)
            setOnClickListener { onClick() }
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
