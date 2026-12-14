package com.smartmirror.sender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanIntentResult
import com.journeyapps.barcodescanner.ScanOptions
import com.smartmirror.sender.capture.AudioStatus
import com.smartmirror.sender.pairing.PinValidation
import com.smartmirror.sender.pairing.PinValidator
import com.smartmirror.sender.pairing.QrPairingUriParser
import com.smartmirror.sender.pairing.QrParseResult
import com.smartmirror.sender.protocol.Protocol
import com.smartmirror.sender.state.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Sender UI: one big "scan QR" button; server address, room list and PIN are the fallback.
 *
 * Flow: connect → rooms → select + PIN (or scan QR) → Start mirroring (MediaProjection
 * consent) → the foreground service starts capture → the session connects/pairs and
 * sends `create-offer` as soon as `pair-result.ok` arrives.
 *
 * All session state lives in [SenderController]; this activity only renders it, so a
 * rotation or a background trip does not interrupt streaming.
 */
class MainActivity : AppCompatActivity() {

    private companion object {
        private const val REQUEST_RUNTIME_PERMISSIONS = 1001

        /** Process-wide so a rotation during the consent dialog does not lose it. */
        private var pendingRequest: StreamRequest? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var pinInput: EditText
    private lateinit var statusView: TextView
    private lateinit var audioView: TextView
    private lateinit var peerView: TextView
    private lateinit var introCard: LinearLayout
    private lateinit var sessionCard: LinearLayout
    private lateinit var statusDot: View
    private lateinit var messageView: TextView
    private lateinit var roomsContainer: LinearLayout
    private lateinit var roomsEmptyView: TextView
    private lateinit var scanButton: Button
    private lateinit var stopButton: Button
    private lateinit var manualToggle: Button
    private lateinit var manualPanel: LinearLayout

    private var lastRoomsSignature: String? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val request = pendingRequest
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null && request != null) {
            ScreenCaptureService.startCapture(this, result.resultCode, data, request)
        } else {
            toast(R.string.error_capture_denied)
        }
    }

    private val qrLauncher = registerForActivityResult(ScanContract()) { result: ScanIntentResult ->
        val contents = result.contents ?: return@registerForActivityResult
        when (val parsed = QrPairingUriParser.parse(contents)) {
            is QrParseResult.Success -> {
                // One tap: the QR carries everything, so go straight to the consent dialog.
                val uri = parsed.uri
                startMirroring(
                    StreamRequest(host = uri.host, port = uri.port, roomId = uri.roomId, qrCode = uri.code),
                )
            }

            is QrParseResult.Failure -> toast(R.string.error_bad_qr)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        scope.launch {
            SenderController.state.collectLatest { state -> render(state) }
        }
        requestRuntimePermissions()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Actions
    // ---------------------------------------------------------------------

    private fun findRooms() {
        val host = hostInput.text.toString().trim()
        if (host.isEmpty()) {
            toast(R.string.error_invalid_host)
            return
        }
        val port = parsePort() ?: return
        SenderController.connect(this, host, port)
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

    private fun startMirroring(request: StreamRequest) {
        val manager = getSystemService(MediaProjectionManager::class.java) ?: return
        pendingRequest = request
        // Android 14+ defaults to "share one app": mirroring wants the whole screen.
        val consent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        projectionLauncher.launch(consent)
    }

    private fun stopMirroring() {
        pendingRequest = null
        ScreenCaptureService.stop(this)
    }

    private fun buildStreamRequest(): StreamRequest? {
        val host = hostInput.text.toString().trim()
        if (host.isEmpty()) {
            toast(R.string.error_invalid_host)
            return null
        }
        val port = parsePort() ?: return null
        val roomId = SenderController.state.value.selectedRoomId
        if (roomId == null) {
            toast(R.string.error_select_room)
            return null
        }
        val pin = pinInput.text.toString().trim()
        when (PinValidator.validate(pin)) {
            PinValidation.NotFourDigits -> {
                toast(R.string.error_invalid_pin)
                return null
            }
            PinValidation.Trivial -> {
                toast(R.string.error_trivial_pin)
                return null
            }
            PinValidation.Valid -> Unit
        }
        return StreamRequest(host = host, port = port, roomId = roomId, pin = pin)
    }

    private fun parsePort(): Int? {
        val text = portInput.text.toString().trim().ifEmpty { Protocol.PORT.toString() }
        val port = text.toIntOrNull()
        if (port == null || port !in 1..65535) {
            toast(R.string.error_invalid_port)
            return null
        }
        return port
    }

    // ---------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------

    private fun render(state: SenderUiState) {
        statusView.text = stateName(state.connection)
        val active = state.captureReady
        stopButton.visibility = if (active) View.VISIBLE else View.GONE
        scanButton.visibility = if (active) View.GONE else View.VISIBLE
        manualToggle.visibility = scanButton.visibility
        if (active) manualPanel.visibility = View.GONE
        introCard.visibility = scanButton.visibility
        sessionCard.visibility = stopButton.visibility
        statusDot.backgroundTintList = ColorStateList.valueOf(getColor(stateColor(state.connection)))
        audioView.text = audioText(state)
        peerView.text = state.peerName?.let { getString(R.string.peer_format, it) } ?: ""
        messageView.text = state.messageRes?.let { resource ->
            if (state.messageArgs.isEmpty()) {
                getString(resource)
            } else {
                getString(resource, *state.messageArgs.toTypedArray())
            }
        } ?: ""
        for (view in listOf(messageView, peerView)) {
            view.visibility = if (view.text.isEmpty()) View.GONE else View.VISIBLE
        }
        renderRooms(state)
    }

    private fun renderRooms(state: SenderUiState) {
        val signature = state.rooms.joinToString("|") { "${it.roomId}:${it.name}:${it.busy}" } +
            "#${state.selectedRoomId}"
        if (signature == lastRoomsSignature) return
        lastRoomsSignature = signature

        roomsContainer.removeAllViews()
        if (state.rooms.isEmpty()) {
            roomsEmptyView.visibility = View.VISIBLE
            roomsEmptyView.text = getString(
                if (state.connection == ConnectionState.IDLE) {
                    R.string.rooms_not_connected
                } else {
                    R.string.rooms_empty
                },
            )
            return
        }

        roomsEmptyView.visibility = View.GONE
        for (room in state.rooms) {
            val label = when {
                room.roomId == state.selectedRoomId ->
                    getString(R.string.room_selected_format, room.roomId, room.name)
                room.busy -> getString(R.string.room_busy_format, room.roomId, room.name)
                else -> getString(R.string.room_entry_format, room.roomId, room.name)
            }
            roomsContainer.addView(
                button(R.drawable.btn_secondary, R.color.text) {}.apply {
                    text = label
                    isEnabled = !room.busy
                    setOnClickListener {
                        SenderController.selectRoom(room.roomId)
                        pinInput.requestFocus()
                    }
                },
            )
        }
    }

    private fun audioText(state: SenderUiState): String = when {
        state.audioStatus == AudioStatus.UNAVAILABLE_DRM -> getString(R.string.audio_unavailable_drm)
        state.audioStatus == AudioStatus.UNAVAILABLE_PERMISSION -> getString(R.string.audio_unavailable_permission)
        state.audioStatus == AudioStatus.UNSUPPORTED_OS -> getString(R.string.audio_unsupported_os)
        state.audioStatus == AudioStatus.UNAVAILABLE_BRIDGE -> getString(R.string.audio_unavailable_bridge)
        state.audioStreaming -> getString(R.string.audio_available)
        state.audioStatus == AudioStatus.AVAILABLE -> getString(R.string.audio_capture_only)
        else -> getString(R.string.audio_unknown)
    }

    private fun stateColor(state: ConnectionState): Int = when (state) {
        ConnectionState.IDLE, ConnectionState.CLOSED -> R.color.text_muted
        ConnectionState.JOINED, ConnectionState.PAIRED -> R.color.info
        ConnectionState.NEGOTIATING -> R.color.warning
        ConnectionState.STREAMING -> R.color.success
    }

    private fun stateName(state: ConnectionState): String = when (state) {
        ConnectionState.IDLE -> getString(R.string.state_idle)
        ConnectionState.JOINED -> getString(R.string.state_joined)
        ConnectionState.PAIRED -> getString(R.string.state_paired)
        ConnectionState.NEGOTIATING -> getString(R.string.state_negotiating)
        ConnectionState.STREAMING -> getString(R.string.state_streaming)
        ConnectionState.CLOSED -> getString(R.string.state_closed)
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

        val header = row().apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(
            ImageView(this).apply { setImageResource(R.mipmap.ic_launcher) },
            LinearLayout.LayoutParams(dp(56), dp(56)),
        )
        val titles = column().apply { setPadding(dp(14), 0, 0, 0) }
        titles.addView(text(24f).apply {
            text = getString(R.string.app_name)
            typeface = Typeface.DEFAULT_BOLD
        })
        val statusRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        statusDot = View(this).apply { setBackgroundResource(R.drawable.badge) }
        statusRow.addView(statusDot, LinearLayout.LayoutParams(dp(10), dp(10)))
        statusView = text(14f, R.color.text_muted).apply { setPadding(dp(8), 0, 0, 0) }
        statusRow.addView(statusView)
        titles.addView(statusRow)
        header.addView(titles)
        column.addView(header)

        introCard = column()
        introCard.addView(step(1, R.string.step_wifi))
        introCard.addView(step(2, R.string.step_open))
        introCard.addView(step(3, R.string.step_scan))
        column.addView(introCard, spaced(20))

        sessionCard = card()
        peerView = text(18f).apply { typeface = Typeface.DEFAULT_BOLD }
        sessionCard.addView(peerView)
        audioView = text(14f, R.color.text_muted)
        sessionCard.addView(audioView)
        column.addView(sessionCard, spaced(20))

        messageView = text(14f, R.color.text_muted).apply { gravity = Gravity.CENTER }
        column.addView(messageView, spaced(12))

        scanButton = button(R.drawable.btn_primary, R.color.accent_ink) { scanQr() }.apply {
            setText(R.string.action_scan_qr)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
        }
        column.addView(scanButton, spaced(16, 68))
        stopButton = button(R.drawable.btn_danger, R.color.danger) { stopMirroring() }.apply {
            setText(R.string.action_stop)
            textSize = 19f
        }
        column.addView(stopButton, spaced(16, 68))

        manualPanel = card().apply { visibility = View.GONE }
        manualToggle = button(R.drawable.btn_secondary, R.color.text) {
            val open = manualPanel.visibility != View.VISIBLE
            manualPanel.visibility = if (open) View.VISIBLE else View.GONE
            // One primary action per screen: with the PIN panel open, "start with PIN" is it.
            scanButton.setBackgroundResource(if (open) R.drawable.btn_secondary else R.drawable.btn_primary)
            scanButton.setTextColor(getColor(if (open) R.color.text else R.color.accent_ink))
        }.apply { setText(R.string.action_manual) }
        column.addView(manualToggle, spaced(12))
        column.addView(manualPanel, spaced(12))

        manualPanel.addView(sectionLabel(R.string.section_server))
        hostInput = input(R.string.hint_host, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        portInput = input(R.string.hint_port, InputType.TYPE_CLASS_NUMBER).apply {
            setText(Protocol.PORT.toString())
        }
        val hostRow = row()
        hostRow.addView(hostInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f))
        hostRow.addView(
            portInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply { marginStart = dp(8) },
        )
        manualPanel.addView(hostRow)
        manualPanel.addView(
            button(R.drawable.btn_secondary, R.color.text) { findRooms() }.apply { setText(R.string.action_find_rooms) },
            spaced(8),
        )

        manualPanel.addView(sectionLabel(R.string.section_rooms))
        roomsEmptyView = text(14f, R.color.text_muted).apply { text = getString(R.string.rooms_not_connected) }
        manualPanel.addView(roomsEmptyView)
        roomsContainer = column()
        manualPanel.addView(roomsContainer)

        manualPanel.addView(sectionLabel(R.string.section_pairing))
        pinInput = input(R.string.hint_pin, InputType.TYPE_CLASS_NUMBER).apply {
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(PinValidator.LENGTH))
        }
        manualPanel.addView(pinInput)
        manualPanel.addView(
            button(R.drawable.btn_primary, R.color.accent_ink) {
                buildStreamRequest()?.let(::startMirroring)
            }.apply { setText(R.string.action_start) },
            spaced(12),
        )
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

    private fun card() = column().apply {
        setBackgroundResource(R.drawable.card)
        setPadding(dp(18), dp(14), dp(18), dp(14))
    }

    /** Full width, with a top margin and an optional fixed height. */
    private fun spaced(top: Int, height: Int? = null) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        height?.let(::dp) ?: ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(top) }

    private fun step(number: Int, @StringRes resource: Int): LinearLayout = row().apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(8), 0, dp(8))
        addView(
            text(15f, R.color.text_muted).apply {
                text = number.toString()
                setPadding(0, 0, 0, 0)
            },
            LinearLayout.LayoutParams(dp(20), ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        addView(text(15f).apply {
            text = getString(resource)
            setPadding(dp(8), 0, 0, 0)
        })
    }

    private fun text(size: Float, @ColorRes color: Int = R.color.text): TextView = TextView(this).apply {
        textSize = size
        setTextColor(getColor(color))
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun sectionLabel(@StringRes resource: Int): TextView = text(13f, R.color.text_muted).apply {
        text = getString(resource)
        setPadding(0, dp(10), 0, dp(8))
    }

    private fun input(@StringRes hintResource: Int, type: Int) = EditText(this).apply {
        hint = getString(hintResource)
        inputType = type
        setSingleLine()
        textSize = 16f
        setBackgroundResource(R.drawable.input)
        setPadding(dp(14), dp(14), dp(14), dp(14))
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

    private fun toast(@StringRes resource: Int) {
        Toast.makeText(this, resource, Toast.LENGTH_SHORT).show()
    }

    private fun requestRuntimePermissions() {
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing += Manifest.permission.RECORD_AUDIO
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_RUNTIME_PERMISSIONS)
        }
    }
}
