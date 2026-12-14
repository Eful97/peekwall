package dev.smartmirror.tv

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * PIN + QR pairing screen (ARCHITECTURE §4.1/§4.2). Everything is reachable with
 * the DPAD: the server-address row opens a numeric keypad overlay, and the
 * keypad's focus graph is explicit, not layout-order dependent.
 */
class PairingScreen(context: Context) : FrameLayout(context) {

    private val pinView = UiKit.text(context, 72f, UiKit.TEXT, bold = true).apply {
        letterSpacing = 0.18f
        text = "\u2013 \u2013 \u2013 \u2013"
    }
    private val addressView = UiKit.text(context, 20f, UiKit.TEXT, bold = true)
    private val roomView = UiKit.text(context, 20f, UiKit.TEXT)
    private val statusView = UiKit.text(context, 16f, UiKit.TEXT_DIM)
    private val qrView = ImageView(context).apply {
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = UiKit.rounded(context, Color.WHITE)
        setPadding(UiKit.dp(context, 12), UiKit.dp(context, 12), UiKit.dp(context, 12), UiKit.dp(context, 12))
    }
    private val qrCaption = UiKit.text(context, 15f, UiKit.TEXT_DIM).apply {
        text = "Inquadra con l'app Peekwall"
        gravity = Gravity.CENTER
    }
    private val rotateButton = Button(context).apply {
        id = View.generateViewId()
        isAllCaps = false
        textSize = 17f
        text = "Nuovo codice"
        setTextColor(UiKit.TEXT)
        UiKit.focusable(this)
    }

    /** Rotates the pairing code via the server (`qr {action:"rotate"}`). */
    var onRotateRequested: (() -> Unit)? = null
    private var serverHost: String = ""
    private var serverPort: Int = dev.smartmirror.protocol.Protocol.SIGNALING_PORT

    val content: View

    init {
        setBackgroundColor(UiKit.BACKGROUND)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(context, 56), UiKit.dp(context, 32), UiKit.dp(context, 56), UiKit.dp(context, 32))
        }

        val left = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(
            ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) },
            LinearLayout.LayoutParams(UiKit.dp(context, 48), UiKit.dp(context, 48)),
        )
        header.addView(UiKit.text(context, 28f, UiKit.TEXT, bold = true).apply {
            text = "Peekwall"
            setPadding(UiKit.dp(context, 14), 0, 0, 0)
        })
        left.addView(header)
        left.addView(spacer(16))
        listOf(
            "Collega telefono e TV allo stesso Wi-Fi",
            "Apri Peekwall sul telefono",
            "Inquadra il QR, oppure inserisci il PIN",
        ).forEachIndexed { index, label -> left.addView(step(index + 1, label)) }
        left.addView(spacer(12))

        val pinCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.rounded(context, UiKit.SURFACE, 1, UiKit.LINE)
            UiKit.pad(this, 20, 12)
        }
        pinCard.addView(UiKit.text(context, 14f, UiKit.TEXT_DIM).apply { text = "PIN" })
        pinView.textSize = 52f
        pinCard.addView(pinView)
        pinCard.addView(roomView.apply { textSize = 15f })
        left.addView(pinCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        left.addView(spacer(14))

        // One row: the screen is only 540dp tall.
        val bottom = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        UiKit.pad(rotateButton, 20, 10)
        bottom.addView(rotateButton)
        bottom.addView(addressView.apply { setPadding(UiKit.dp(context, 16), 0, 0, 0) })
        left.addView(bottom)
        left.addView(spacer(10))
        left.addView(statusView)

        val right = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        right.addView(qrView, LinearLayout.LayoutParams(UiKit.dp(context, 300), UiKit.dp(context, 300)))
        right.addView(spacer(10))
        right.addView(qrCaption)

        root.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply {
            marginEnd = UiKit.dp(context, 40)
        })
        root.addView(right, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        content = root

        rotateButton.setOnClickListener {
            onRotateRequested?.invoke()
        }
    }

    private fun step(number: Int, label: String): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, UiKit.dp(context, 4), 0, UiKit.dp(context, 4))
        addView(
            UiKit.text(context, 15f, UiKit.TEXT_DIM).apply { text = number.toString() },
            LinearLayout.LayoutParams(UiKit.dp(context, 18), LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        addView(UiKit.text(context, 15f).apply {
            text = label
            setPadding(UiKit.dp(context, 8), 0, 0, 0)
        })
    }

    // -----------------------------------------------------------------------
    // Pairing state
    // -----------------------------------------------------------------------

    fun updateServer(host: String, port: Int) {
        serverHost = host
        serverPort = port
        addressView.text = if (host.isEmpty()) "" else "Indirizzo TV: $host"
    }

    fun updatePairing(info: RtcReceiver.PairingInfo) {
        pinView.text = info.pin?.chunked(1)?.joinToString(" ") ?: "\u2013 \u2013 \u2013 \u2013"
        val parts = buildList {
            add("Stanza ${info.roomId}")
            info.code?.let { add("codice $it") }
        }
        roomView.text = parts.joinToString("  \u00B7  ")
        statusView.setTextColor(UiKit.TEXT_DIM)

        val code = info.code
        // Built from this TV's LAN address: the receiver itself connects over loopback.
        val localUri = if (info.roomId.isNotEmpty() && code != null && serverHost.isNotEmpty()) {
            runCatching {
                QrRenderer.buildPairUri(
                    serverHost,
                    serverPort,
                    info.roomId,
                    code,
                    FlavorConfig.DEFAULT_DEVICE_NAME,
                )
            }.getOrNull()
        } else {
            null
        }
        val uri = localUri ?: info.qrUri
        if (uri != null) {
            qrView.visibility = View.VISIBLE
            qrCaption.visibility = View.VISIBLE
            qrView.setImageBitmap(QrRenderer.render(uri, UiKit.dp(context, 300)))
        } else {
            hideQr()
        }
    }

    fun clearPairing(status: String) {
        pinView.text = "\u2013 \u2013 \u2013 \u2013"
        roomView.text = "In attesa di un codice"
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
        statusView.setTextColor(if (isError) UiKit.ERROR else UiKit.TEXT_DIM)
    }

    fun firstFocusView(): View = rotateButton

    private fun spacer(heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, UiKit.dp(context, heightDp))
    }

}
