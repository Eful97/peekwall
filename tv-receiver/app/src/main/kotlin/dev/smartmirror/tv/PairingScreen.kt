package dev.smartmirror.tv

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import dev.smartmirror.protocol.Protocol

/**
 * PIN + QR pairing screen (ARCHITECTURE §4.1/§4.2). Everything is reachable with
 * the DPAD.
 */
class PairingScreen(context: Context) : FrameLayout(context) {

    private val pinTiles = List(PIN_LENGTH) {
        UiKit.text(context, 54f, UiKit.TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            background = UiKit.rounded(context, UiKit.SURFACE_FOCUSED)
        }
    }
    private val pinRow = LinearLayout(context)
    private val instructionView = UiKit.text(context, 19f, UiKit.TEXT_DIM).apply {
        setLineSpacing(UiKit.dp(context, 5).toFloat(), 1f)
    }
    private val addressView = UiKit.text(context, 15f, UiKit.TEXT_DIM)
    private val statusView = UiKit.text(context, 17f, UiKit.TEXT)
    private val qrView = ImageView(context).apply {
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = context.getString(R.string.qr_description)
        background = UiKit.rounded(context, Color.WHITE)
        setPadding(UiKit.dp(context, 14), UiKit.dp(context, 14), UiKit.dp(context, 14), UiKit.dp(context, 14))
    }
    private val qrCaption = UiKit.text(context, 15f, UiKit.TEXT_DIM).apply {
        setText(R.string.qr_caption)
        gravity = Gravity.CENTER
    }
    private val rotateButton = Button(context).apply {
        id = View.generateViewId()
        isAllCaps = false
        textSize = 17f
        setText(R.string.new_code)
        setTextColor(UiKit.TEXT)
        UiKit.focusable(this)
    }

    /** Rotates the pairing code via the server (`qr {action:"rotate"}`). */
    var onRotateRequested: (() -> Unit)? = null
    private var serverHost: String = ""
    private var serverPort: Int = Protocol.SIGNALING_PORT

    val content: View

    init {
        setBackgroundColor(UiKit.BACKGROUND)

        addView(WavesView(context), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(context, 56), UiKit.dp(context, 32), UiKit.dp(context, 56), UiKit.dp(context, 32))
        }

        val left = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val brand = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        brand.addView(
            ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) },
            LinearLayout.LayoutParams(UiKit.dp(context, 36), UiKit.dp(context, 36)),
        )
        brand.addView(UiKit.text(context, 19f, UiKit.TEXT, bold = true).apply {
            setText(R.string.app_name)
            setPadding(UiKit.dp(context, 12), 0, 0, 0)
        })
        left.addView(brand)
        left.addView(spacer(22))
        left.addView(UiKit.text(context, 40f, UiKit.TEXT, bold = true).apply { setText(R.string.pair_title) })
        left.addView(spacer(10))
        left.addView(instructionView)
        left.addView(spacer(24))

        pinTiles.forEachIndexed { index, tile ->
            pinRow.addView(tile, LinearLayout.LayoutParams(UiKit.dp(context, 78), UiKit.dp(context, 92)).apply {
                if (index > 0) marginStart = UiKit.dp(context, 12)
            })
        }
        // Digits read left to right in every language, and as one item by TalkBack.
        pinRow.layoutDirection = View.LAYOUT_DIRECTION_LTR
        pinRow.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        showPin(null)
        left.addView(pinRow)
        left.addView(spacer(24))

        // One row: the screen is only 540dp tall.
        val bottom = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        UiKit.pad(rotateButton, 24, 12)
        bottom.addView(rotateButton)
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(context, 20), 0, 0, 0)
        }
        val wrap = { LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT) }
        texts.addView(statusView, wrap())
        texts.addView(addressView, wrap().apply { topMargin = UiKit.dp(context, 6) })
        bottom.addView(texts)
        left.addView(bottom)

        val right = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        right.addView(qrView, LinearLayout.LayoutParams(UiKit.dp(context, 290), UiKit.dp(context, 290)))
        right.addView(spacer(14))
        right.addView(qrCaption)

        root.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(context, 48)
        })
        root.addView(right, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        content = root

        rotateButton.setOnClickListener {
            onRotateRequested?.invoke()
        }
    }

    private fun showPin(pin: String?) {
        pinTiles.forEachIndexed { index, tile -> tile.text = pin?.getOrNull(index)?.toString().orEmpty() }
        pinRow.contentDescription = pin?.let { context.getString(R.string.pin_description, it.chunked(1).joinToString(" ")) }
    }

    // -----------------------------------------------------------------------
    // Pairing state
    // -----------------------------------------------------------------------

    fun updateServer(host: String, port: Int) {
        serverHost = host
        serverPort = port
        val name = BuildInfo.deviceName(context)
        instructionView.text = context.getString(R.string.pair_instructions, name)
        addressView.text = if (host.isEmpty()) name else context.getString(R.string.tv_address, name, host)
    }

    fun updatePairing(info: RtcReceiver.PairingInfo) {
        showPin(info.pin)
        statusView.setTextColor(UiKit.TEXT)

        val code = info.code
        // Built from this TV's LAN address: the receiver itself connects over loopback.
        val localUri = if (info.roomId.isNotEmpty() && code != null && serverHost.isNotEmpty()) {
            runCatching {
                QrRenderer.buildPairUri(
                    serverHost,
                    serverPort,
                    info.roomId,
                    code,
                    BuildInfo.deviceName(context),
                )
            }.getOrNull()
        } else {
            null
        }
        val uri = localUri ?: info.qrUri
        if (uri != null) {
            qrView.visibility = View.VISIBLE
            qrCaption.visibility = View.VISIBLE
            qrView.setImageBitmap(QrRenderer.render(uri, UiKit.dp(context, 290)))
        } else {
            hideQr()
        }
    }

    fun clearPairing(status: String) {
        showPin(null)
        hideQr()
        setStatus(status)
    }

    private fun hideQr() {
        qrView.setImageDrawable(null)
        qrView.visibility = View.INVISIBLE
        qrCaption.visibility = View.INVISIBLE
    }

    fun setStatus(status: String, isError: Boolean = false) {
        statusView.text = status
        statusView.setTextColor(if (isError) UiKit.ERROR else UiKit.TEXT)
    }

    private companion object {
        const val PIN_LENGTH = 4
    }

    fun firstFocusView(): View = rotateButton

    private fun spacer(heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, UiKit.dp(context, heightDp))
    }
}
