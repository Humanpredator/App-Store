package dev.appstore.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import com.caverock.androidsvg.SVG

/** Turns a store logo (PNG, WebP, JPEG or SVG) into a square bitmap. */
object IconDecoder {
    fun decode(bytes: ByteArray, contentType: String, background: Int?, size: Int): Bitmap? {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        if (contentType.contains("svg")) {
            val svg = SVG.getFromString(String(bytes, Charsets.UTF_8))
            svg.documentWidth = size.toFloat()
            svg.documentHeight = size.toFloat()
            svg.renderToCanvas(canvas)
            return out
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        if (background != null) {
            // Adaptive-icon foreground: drawn on its background colour, cropped to the visible middle (72 of 108).
            canvas.drawColor(background)
            val inset = (bmp.width * 18 / 108)
            canvas.drawBitmap(bmp, Rect(inset, inset, bmp.width - inset, bmp.height - inset), Rect(0, 0, size, size), Paint(Paint.FILTER_BITMAP_FLAG))
        } else {
            canvas.drawBitmap(bmp, Rect(0, 0, bmp.width, bmp.height), Rect(0, 0, size, size), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return out
    }
}
