package com.aobo.phonecam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import java.io.ByteArrayOutputStream

/** Applies output rotation/mirror and OSD to camera JPEGs (used by snapshot endpoint and preview). */
object Snapshot {
    fun transform(jpeg: ByteArray, rotation: Int, mirror: Boolean): ByteArray {
        val osd = Osd.hasContent()
        val rot = ((rotation % 360) + 360) % 360
        if (rot == 0 && !mirror && !osd) return jpeg
        val source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        val matrix = Matrix()
        if (mirror) matrix.postScale(-1f, 1f)
        if (rot != 0) matrix.postRotate(rot.toFloat())
        var bitmap = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (osd) {
            val target = if (bitmap.isMutable) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, true)
            Osd.draw(Canvas(target), target.width, target.height, System.currentTimeMillis())
            bitmap = target
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        return out.toByteArray()
    }
}
