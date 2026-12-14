package dev.smartmirror.tv

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import dev.smartmirror.protocol.QrUri

/**
 * Renders the pairing QR. The payload is the §7.1 URI; the builder lives in the
 * JVM-tested :protocol module so the exact string is covered by unit tests.
 */
object QrRenderer {

    /** `smartmirror://pair?v=0.1&ip=…&port=…&room=…&code=…&name=…` (protocol §7.1). */
    fun buildPairUri(
        serverHost: String,
        serverPort: Int,
        roomId: String,
        code: String,
        name: String?,
    ): String = QrUri.build(
        serverHost = serverHost,
        port = serverPort,
        roomId = roomId,
        code = code,
        name = name,
    )

    /**
     * A square bitmap at [sizePx]. Error correction M keeps the module count low
     * enough to scan from a couch while tolerating TV glare and compression.
     */
    fun render(uri: String, sizePx: Int): Bitmap {
        require(sizePx > 0) { "sizePx must be positive" }
        val hints = mapOf(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix = QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bitmap = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bitmap
    }
}
