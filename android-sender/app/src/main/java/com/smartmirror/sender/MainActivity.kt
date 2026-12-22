package com.smartmirror.sender

import android.Manifest
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.transition.TransitionManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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

        /** Chosen or shared photos, waiting for a screen to be connected. */
        private var pendingPhotos: List<Uri> = emptyList()
        private const val MAX_WIDTH = 520
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var discovery: TvDiscovery

    private lateinit var content: LinearLayout
    private lateinit var headline: TextView
    private lateinit var messageView: TextView
    private lateinit var idlePanel: LinearLayout
    private lateinit var tvList: LinearLayout
    private lateinit var searchingPanel: View
    private lateinit var scanButton: MaterialButton
    private lateinit var qualityPanel: View
    private lateinit var qualityHint: TextView
    private lateinit var photosButton: MaterialButton
    private lateinit var morePhotosButton: MaterialButton
    private lateinit var sessionPanel: LinearLayout
    private lateinit var sessionScreen: ScreenView
    private lateinit var audioView: TextView
    private lateinit var privacyView: TextView
    private lateinit var stopButton: MaterialButton
    private var tvCount = 0

    /** `lifecycle` only says so after onResume() has returned, too late for its render. */
    private var resumed = false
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

    private val photoPicker = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(),
    ) { showPhotos(it) }

    /** Whatever the answer, mirroring goes on: only sound or the notification may be missing. */
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        awaitingPermissions?.let { SenderController.begin(this, it) }
        awaitingPermissions = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        buildUi()
        discovery = TvDiscovery(this, ::renderTvs)
        scope.launch {
            SenderController.state.collectLatest { state -> render(state) }
        }
        offerCrashReport()
        if (savedInstanceState == null) receiveShared(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveShared(intent)
    }

    override fun onStart() {
        super.onStart()
        discovery.start()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        render(SenderController.state.value)
    }

    override fun onPause() {
        resumed = false
        super.onPause()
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

    private fun receiveShared(intent: Intent) {
        val shared = when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }
        // Only what another app hands over: never a path into Peekwall's own files.
        showPhotos(shared.filter { it.scheme == ContentResolver.SCHEME_CONTENT })
    }

    /** At once if a screen is connected, otherwise after the user picks one. */
    private fun showPhotos(photos: List<Uri>) {
        if (photos.isEmpty()) return
        pendingPhotos = photos
        SenderController.messageShown()
        render(SenderController.state.value)
    }

    private fun pickPhotos() {
        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun connect(streamRequest: StreamRequest) {
        val request = streamRequest.copy(photos = pendingPhotos.isNotEmpty())
        // Photos need neither sound nor the capture notification.
        if (request.photos) return SenderController.begin(this, request)
        val missing = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty() || Settings.askedPermissions(this)) {
            SenderController.begin(this, request)
            return
        }
        // "Record audio" alone would look like eavesdropping: say what it is for.
        MaterialAlertDialogBuilder(this)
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
        val name = request.screenName ?: getString(R.string.screen_generic)
        val pinField = PinField(this)
        formSheet(getString(R.string.pin_title, name), R.string.pin_message, pinField, error = error) {
            val pin = readPin(pinField) ?: return@formSheet R.string.error_invalid_pin
            connect(request.copy(pin = pin))
            null
        }
    }

    private fun askAddress() {
        val addressInput = EditText(this).apply {
            hint = getString(R.string.hint_address)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            textSize = 18f
            setBackgroundResource(R.drawable.input)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setText(Settings.lastAddress(this@MainActivity))
        }
        val pinField = PinField(this)
        formSheet(getString(R.string.action_address), R.string.address_message, pinField, addressInput) {
            val address = addressInput.text.toString().trim()
            val host = address.substringBefore(':')
            val port = if (':' in address) address.substringAfter(':').toIntOrNull() else Protocol.PORT
            if (!host.matches(Regex("[A-Za-z0-9.-]+")) || port == null || port !in 1..65535) {
                return@formSheet R.string.error_invalid_address
            }
            val pin = readPin(pinField) ?: return@formSheet R.string.error_invalid_pin
            Settings.setLastAddress(this, address)
            connect(StreamRequest(host = host, port = port, pin = pin))
            null
        }
    }

    private fun readPin(field: EditText): String? =
        field.text.toString().trim().takeIf { PinValidator.validate(it) == PinValidation.Valid }

    /**
     * Bottom sheet that confirms by itself once the PIN is complete.
     * [onConfirm] returns the error to show, or null to close the sheet.
     */
    private fun formSheet(
        title: String,
        @StringRes message: Int,
        pinField: PinField,
        addressInput: EditText? = null,
        error: String? = null,
        onConfirm: () -> Int?,
    ) {
        val sheet = BottomSheetDialog(this)
        val errorView = text(15f, R.color.danger).apply {
            text = error
            visibility = visibleIf(error != null)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val confirm = {
            val problem = onConfirm()
            if (problem == null) {
                sheet.dismiss()
            } else {
                errorView.setText(problem)
                errorView.visibility = View.VISIBLE
            }
        }
        val form = column().apply { setPadding(dp(24), dp(28), dp(24), dp(24)) }
        form.addView(title(24f).apply { text = title })
        form.addView(text(16f, R.color.text_muted).apply { setText(message) }, spaced(6))
        addressInput?.let {
            form.addView(it, spaced(20))
            form.addView(title(16f).apply { setText(R.string.hint_pin) }, spaced(20))
        }
        form.addView(pinField, spaced(if (addressInput == null) 24 else 8, 72))
        form.addView(errorView, spaced(12))
        form.addView(primaryButton(R.string.action_connect) { confirm() }, spaced(20, 60))
        pinField.doAfterTextChanged { if (it?.length == PinValidator.LENGTH) confirm() }

        sheet.setContentView(ScrollView(this).apply { addView(form) })
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        @Suppress("DEPRECATION") // Still what makes a bottom sheet move above the keyboard.
        sheet.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
        sheet.show()
        (addressInput?.takeIf { it.text.isEmpty() } ?: pinField).requestFocus()
    }

    private fun offerCrashReport() {
        val file = PeekwallApp.crashFile(this)
        if (!file.exists()) return
        val report = file.readText()
        MaterialAlertDialogBuilder(this)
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
        if (idle != (idlePanel.visibility == View.VISIBLE)) TransitionManager.beginDelayedTransition(content)
        idlePanel.visibility = visibleIf(idle)
        sessionPanel.visibility = visibleIf(!idle)
        if (state.phase != Phase.CONSENT) consentLaunched = false
        headline.setText(
            when {
                idle -> idleHeadline()
                state.photosOnly && state.phase == Phase.STARTING -> R.string.phase_connecting
                state.photosOnly && state.phase == Phase.LIVE -> R.string.photos_connected
                else -> phaseText(state.phase)
            },
        )
        val choosing = pendingPhotos.isNotEmpty()
        qualityPanel.visibility = visibleIf(!choosing)
        photosButton.text = if (choosing) {
            resources.getQuantityString(R.plurals.photos_cancel, pendingPhotos.size, pendingPhotos.size)
        } else {
            getString(R.string.action_photos)
        }
        morePhotosButton.visibility = visibleIf(state.phase == Phase.LIVE && state.photosReady)

        sessionScreen.look = phaseLook(state.phase)
        sessionScreen.setTexts(state.screenName ?: getString(R.string.app_name), getString(if (state.photosOnly && state.phase == Phase.LIVE) R.string.caption_photos else phaseCaption(state.phase)))
        val capturing = state.phase >= Phase.STARTING && !state.photosOnly
        val audio = audioText(state)
        audioView.text = audio?.let(::getString)
        audioView.visibility = visibleIf(capturing && audio != null)
        privacyView.visibility = visibleIf(capturing || state.photosOnly)
        privacyView.setText(if (state.photosOnly) R.string.photos_privacy else R.string.privacy_hint)
        stopButton.setText(if (state.phase >= Phase.STARTING) R.string.action_stop else R.string.action_cancel)

        val message = state.messageRes?.let { resource ->
            state.messageArg?.let { getString(resource, it) } ?: getString(resource)
        }
        messageView.text = message
        messageView.setTextColor(getColor(if (state.isError) R.color.danger else R.color.text))
        messageView.backgroundTintList =
            ColorStateList.valueOf(getColor(if (state.isError) R.color.danger_bg else R.color.surface))
        messageView.visibility = visibleIf(message != null)

        // Dialogs and the consent screen need a resumed activity; onResume renders again.
        if (!resumed) return
        if (state.phase == Phase.CONSENT && !consentLaunched) launchConsent()
        state.pinRetry?.let {
            SenderController.pinRetryShown()
            askPin(it, message)
        }
        renderRoomChoices(state)
        if (choosing && state.phase == Phase.LIVE) openPhotos(state)
    }

    private fun openPhotos(state: SenderUiState) {
        val photos = pendingPhotos
        pendingPhotos = emptyList()
        if (state.photosReady) {
            startActivity(PhotoActivity.intent(this, photos))
        } else {
            Toast.makeText(this, R.string.error_photos_unsupported, Toast.LENGTH_LONG).show()
        }
    }

    private fun renderRoomChoices(state: SenderUiState) {
        if (state.roomChoices.isEmpty()) {
            roomDialog?.dismiss()
            roomDialog = null
            return
        }
        if (roomDialog != null) return
        val rooms = state.roomChoices
        roomDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.choose_screen)
            .setItems(rooms.map { "${it.name} · ${it.roomId}" }.toTypedArray()) { _, index ->
                SenderController.chooseRoom(rooms[index].roomId)
            }
            .setOnCancelListener { SenderController.stop() }
            .show()
    }

    private fun renderTvs(tvs: List<FoundTv>) {
        if ((tvCount == 0) != tvs.isEmpty()) TransitionManager.beginDelayedTransition(content)
        tvCount = tvs.size
        if (SenderController.state.value.phase == Phase.IDLE) headline.setText(idleHeadline())
        searchingPanel.visibility = visibleIf(tvs.isEmpty())
        // The TV itself is the main action once there is one.
        paintButton(scanButton, primary = tvs.isEmpty())
        tvList.removeAllViews()
        for (tv in tvs) {
            val screen = ScreenView(this).apply {
                look = ScreenView.Look.READY
                setTexts(tv.name, getString(R.string.tv_action))
                onTap {
                    SenderController.messageShown()
                    askPin(StreamRequest(host = tv.host, port = tv.port, screenName = tv.name))
                }
            }
            tvList.addView(screen, spaced(20))
        }
    }

    @StringRes
    private fun idleHeadline() = when {
        tvCount == 0 -> R.string.searching
        pendingPhotos.isNotEmpty() -> R.string.photos_where
        tvCount == 1 -> R.string.tv_found
        else -> R.string.tvs_found
    }

    private fun renderQuality() {
        qualityHint.setText(
            if (Settings.isSmooth(this)) R.string.quality_smooth_hint else R.string.quality_sharp_hint,
        )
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

    @StringRes
    private fun phaseCaption(phase: Phase): Int = when (phase) {
        Phase.IDLE, Phase.CONNECTING, Phase.STARTING -> R.string.caption_wait
        Phase.CONSENT -> R.string.caption_consent
        Phase.LIVE -> R.string.caption_live
        Phase.RECONNECTING -> R.string.caption_reconnecting
    }

    private fun phaseLook(phase: Phase): ScreenView.Look = when (phase) {
        Phase.LIVE -> ScreenView.Look.LIVE
        Phase.RECONNECTING -> ScreenView.Look.RECONNECTING
        else -> ScreenView.Look.CONNECTING
    }

    // ---------------------------------------------------------------------
    // UI construction
    // ---------------------------------------------------------------------

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            fitsSystemWindows = true
            isFillViewport = true
        }
        // On tablets the column stays readable instead of stretching.
        val side = ((resources.configuration.screenWidthDp - MAX_WIDTH) / 2).coerceAtLeast(20)
        content = column().apply { setPadding(dp(side), dp(16), dp(side), dp(20)) }
        scroll.addView(content)
        setContentView(scroll)

        val brand = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        brand.addView(
            ImageView(this).apply {
                setImageResource(R.mipmap.ic_launcher)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(36), dp(36)),
        )
        brand.addView(title(18f).apply {
            setText(R.string.app_name)
            setPadding(dp(10), 0, 0, 0)
        })
        content.addView(brand)

        headline = title(34f).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            ViewCompat.setAccessibilityHeading(this, true)
        }
        content.addView(headline, spaced(28))

        messageView = text(16f).apply {
            setBackgroundResource(R.drawable.card)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(messageView, spaced(16))

        buildIdlePanel()
        content.addView(idlePanel, fill())
        buildSessionPanel()
        content.addView(sessionPanel, fill())
    }

    private fun buildIdlePanel() {
        idlePanel = column()
        searchingPanel = column().apply {
            addView(ScreenView(this@MainActivity), spaced(20))
            addView(text(16f, R.color.text_muted).apply { setText(R.string.searching_hint) }, spaced(16))
        }
        idlePanel.addView(searchingPanel)
        tvList = column()
        idlePanel.addView(tvList)

        // Pushes the actions to the bottom, within thumb reach.
        idlePanel.addView(View(this), LinearLayout.LayoutParams(0, dp(28), 1f))

        qualityHint = text(14f, R.color.text_muted)
        qualityPanel = column().apply {
            addView(title(16f).apply { setText(R.string.quality_title) })
            addView(qualityToggle(), spaced(8))
            addView(qualityHint, spaced(4))
        }
        idlePanel.addView(qualityPanel)
        renderQuality()

        photosButton = primaryButton(R.string.action_photos) {
            if (pendingPhotos.isEmpty()) return@primaryButton pickPhotos()
            pendingPhotos = emptyList()
            render(SenderController.state.value)
        }
        paintButton(photosButton, primary = false)
        idlePanel.addView(photosButton, spaced(24, 60))

        scanButton = primaryButton(R.string.action_scan_qr) {
            SenderController.messageShown()
            scanQr()
        }
        idlePanel.addView(scanButton, spaced(10, 60))
        val address = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.action_address)
            textSize = 16f
            setOnClickListener {
                SenderController.messageShown()
                askAddress()
            }
        }
        idlePanel.addView(address, spaced(4, 52))
    }

    private fun qualityToggle() = MaterialButtonToggleGroup(this).apply {
        isSingleSelection = true
        isSelectionRequired = true
        val options = listOf(R.string.quality_sharp, R.string.quality_smooth).map { label ->
            MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                id = View.generateViewId()
                setText(label)
                textSize = 16f
            }
        }
        options.forEach { addView(it, LinearLayout.LayoutParams(0, dp(56), 1f)) }
        check(options[if (Settings.isSmooth(context)) 1 else 0].id)
        addOnButtonCheckedListener { _, id, checked ->
            if (checked) {
                Settings.setSmooth(context, id == options[1].id)
                renderQuality()
            }
        }
    }

    private fun buildSessionPanel() {
        sessionPanel = column()
        sessionScreen = ScreenView(this)
        sessionPanel.addView(sessionScreen, spaced(20))
        audioView = text(16f)
        sessionPanel.addView(audioView, spaced(20))
        privacyView = text(16f, R.color.text_muted).apply { setText(R.string.privacy_hint) }
        sessionPanel.addView(privacyView, spaced(6))

        sessionPanel.addView(View(this), LinearLayout.LayoutParams(0, dp(28), 1f))
        morePhotosButton = primaryButton(R.string.action_photos) { pickPhotos() }
        paintButton(morePhotosButton, primary = false)
        sessionPanel.addView(morePhotosButton, spaced(0, 60))
        stopButton = primaryButton(R.string.action_stop) { SenderController.stop() }
        stopButton.backgroundTintList = ColorStateList.valueOf(getColor(R.color.danger_bg))
        stopButton.setTextColor(getColor(R.color.danger))
        sessionPanel.addView(stopButton, spaced(10, 60))
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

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

    private fun title(size: Float) = text(size).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = -0.02f
    }

    private fun primaryButton(@StringRes label: Int, onClick: () -> Unit) = MaterialButton(this).apply {
        setText(label)
        textSize = 18f
        insetTop = 0
        insetBottom = 0
        cornerRadius = dp(20)
        paintButton(this, primary = true)
        setOnClickListener { onClick() }
    }

    private fun paintButton(button: MaterialButton, primary: Boolean) {
        button.backgroundTintList = ColorStateList.valueOf(getColor(if (primary) R.color.accent else R.color.field))
        button.setTextColor(getColor(if (primary) R.color.accent_ink else R.color.text))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
