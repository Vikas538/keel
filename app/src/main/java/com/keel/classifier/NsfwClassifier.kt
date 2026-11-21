package com.keel.classifier

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

object NsfwClassifier {

    private const val INPUT_SIZE   = 224
    private const val PIXEL_SIZE   = 3
    private const val FLOAT_BYTES  = 4

    // Block if porn + hentai combined probability exceeds this
    private const val NSFW_THRESHOLD = 0.65f

    private var interpreter: Interpreter? = null

    fun init(context: Context) {
        if (interpreter != null) return
        interpreter = Interpreter(loadModel(context))
    }

    // Returns scores as [drawings, hentai, neutral, porn, sexy]
    fun scores(bitmap: Bitmap): FloatArray {
        val interp = interpreter ?: return FloatArray(5)
        val scaled = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true)
        val input  = bitmapToBuffer(scaled)
        val output = Array(1) { FloatArray(5) }
        interp.run(input, output)
        return output[0]
    }

    fun isNsfw(bitmap: Bitmap): Boolean {
        val s = scores(bitmap)
        // drawings=0, hentai=1, neutral=2, porn=3, sexy=4
        // Full-screen video: porn score alone triggers at 0.3
        // Combined porn+hentai triggers at 0.5
        // Sexy alone triggers at 0.6 (catches softcore)
        return s[3] >= 0.3f || (s[3] + s[1]) >= 0.5f || s[4] >= 0.6f
    }

    private fun bitmapToBuffer(bitmap: Bitmap): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(INPUT_SIZE * INPUT_SIZE * PIXEL_SIZE * FLOAT_BYTES)
        buffer.order(ByteOrder.nativeOrder())
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        for (px in pixels) {
            buffer.putFloat(((px shr 16) and 0xFF) / 255f)
            buffer.putFloat(((px shr 8)  and 0xFF) / 255f)
            buffer.putFloat((px          and 0xFF) / 255f)
        }
        return buffer
    }

    private fun loadModel(context: Context): MappedByteBuffer {
        val fd = context.assets.openFd("nsfw.tflite")
        return FileInputStream(fd.fileDescriptor).channel
            .map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
    }
}
