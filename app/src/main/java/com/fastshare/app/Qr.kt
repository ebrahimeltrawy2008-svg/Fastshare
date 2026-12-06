package com.fastshare.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** QR codes: drawing the one the sender shows, and reading the one the receiver scans. */
object Qr {

    /** Black on white, always light so every scanner can read it, even in dark mode. */
    fun bitmap(text: String, size: Int): Bitmap? {
        return try {
            val hints = mapOf<EncodeHintType, Any>(EncodeHintType.MARGIN to 1)
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
            val pixels = IntArray(size * size)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    pixels[y * size + x] = if (m.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Opens Google's own scanner UI (no camera permission needed: Play services does the scanning).
     * [onFail] is called when the scanner is not available on this phone, so the caller can offer
     * another way in instead of leaving the user stuck.
     */
    fun scan(activity: Activity, onText: (String) -> Unit, onFail: (String) -> Unit) {
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .enableAutoZoom()
                .build()
            val scanner = GmsBarcodeScanning.getClient(activity, options)
            scanner.startScan()
                .addOnSuccessListener { barcode ->
                    val raw = barcode.rawValue
                    if (raw.isNullOrBlank()) onFail("That code was empty. Try again.") else onText(raw)
                }
                .addOnCanceledListener { }
                .addOnFailureListener { e ->
                    onFail(e.message ?: "The scanner could not start. Play services may need an update.")
                }
        } catch (e: Exception) {
            onFail(e.message ?: "The scanner is not available on this phone.")
        }
    }
}
