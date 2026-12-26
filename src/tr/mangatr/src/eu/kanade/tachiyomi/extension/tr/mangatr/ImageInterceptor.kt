package eu.kanade.tachiyomi.extension.tr.mangatr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Base64
import keiyoushi.utils.aesCtr
import keiyoushi.utils.aesDecrypt
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.io.IOException

class ImageInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val fragment = request.url.fragment ?: return chain.proceed(request)

        if (fragment.startsWith(V17_PREFIX)) {
            val (_, keyB64, counterB64) = fragment.split(":")
            val response = chain.proceed(request)
            if (!response.isSuccessful) return response
            val source = response.body.source()
            if (source.readByteString(4).utf8() != MAGIC_V17) {
                response.close()
                throw IOException(PAGE_FAILED)
            }
            source.skip(4)
            val key = Base64.decode(keyB64, Base64.DEFAULT)
            val counter = Base64.decode(counterB64, Base64.DEFAULT)
            val body = source.aesDecrypt(aesCtr(key, counter)).buffer().asResponseBody("image/jpeg".toMediaType())
            return response.newBuilder().body(body).build()
        }

        val image = ImageKey.parse(fragment)
        val response = chain.proceed(request)
        if (!response.isSuccessful) return response
        val output = response.use { unshuffle(decode(it.body.source(), image), image) }
        val buffer = Buffer()
        output.compress(Bitmap.CompressFormat.WEBP, 90, buffer.outputStream())
        return response.newBuilder()
            .body(buffer.asResponseBody("image/webp".toMediaType()))
            .build()
    }

    private fun decode(source: BufferedSource, image: ImageKey): Bitmap {
        if (source.readByteString(4).utf8() != MAGIC) throw IOException(PAGE_FAILED)
        source.skip(4)
        val seed = image.key.toInt() xor IMAGE_SALT
        return UnmaskSource(source, seed).buffer().inputStream().use(BitmapFactory::decodeStream)
            ?: throw IOException(PAGE_FAILED)
    }

    private class UnmaskSource(delegate: Source, private var state: Int) : ForwardingSource(delegate) {
        private var position = 0L

        override fun read(sink: Buffer, byteCount: Long): Long {
            val chunk = Buffer()
            val read = super.read(chunk, byteCount)
            if (read <= 0) return read
            val bytes = chunk.readByteArray()
            for (i in bytes.indices) {
                if (isMasked(position + i)) bytes[i] = (bytes[i].toInt() xor nextMask()).toByte()
            }
            position += read
            sink.write(bytes)
            return read
        }

        private fun isMasked(offset: Long) = offset < HEAD_SIZE || (offset - HEAD_SIZE) % STRIDE == 0L

        private fun nextMask(): Int {
            state = state * 1664525 + 1013904223
            return state ushr 16
        }
    }

    private fun unshuffle(source: Bitmap, image: ImageKey): Bitmap {
        val width = source.width
        val height = source.height
        val cuts = image.cuts
        val flags = image.meta and 0xFFFF

        val destX = stripStarts(width, cuts)
        val stripWidth = List(STRIPS) { (destX.getOrNull(it + 1) ?: width) - destX[it] }
        val sourceX = sourceStarts(PERMUTATIONS[(flags ushr 5) % PERMUTATIONS.size], stripWidth)

        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        if (flags and FLIP_VERTICAL != 0) canvas.scale(1f, -1f, 0f, height / 2f)
        for (strip in 0 until STRIPS) {
            val src = Rect(sourceX[strip], 0, sourceX[strip] + stripWidth[strip], height)
            val dst = Rect(destX[strip], 0, destX[strip] + stripWidth[strip], height)
            canvas.save()
            if (flags and (1 shl strip) != 0) canvas.scale(-1f, 1f, dst.exactCenterX(), 0f)
            canvas.drawBitmap(source, src, dst, null)
            canvas.restore()
        }
        return output
    }

    private fun stripStarts(width: Int, cuts: List<Int>): List<Int> {
        if (width < NARROW_WIDTH) return List(STRIPS) { width / STRIPS * it }
        fun pixels(cut: Int) = (width * cut + 5000) / 10000
        val first = maxOf(pixels(cuts[0]), MIN_STRIP_WIDTH)
        val second = maxOf(pixels(cuts[1]), first + MIN_STRIP_WIDTH)
        val third = minOf(maxOf(pixels(cuts[2]), second + MIN_STRIP_WIDTH), width - MIN_STRIP_WIDTH)
        return listOf(0, first, second, third)
    }

    private fun sourceStarts(order: List<Int>, stripWidth: List<Int>): IntArray {
        val sourceX = IntArray(STRIPS)
        var x = 0
        for (strip in order) {
            sourceX[strip] = x
            x += stripWidth[strip]
        }
        return sourceX
    }

    class ImageKey(val index: Int, val cuts: List<Int>, val meta: Int, val key: Long) {
        constructor(panel: UiSyncPanelDto) : this(panel.i, panel.c, panel.m, panel.k)

        fun toFragment() = (listOf(index) + cuts + listOf(meta, key)).joinToString(",")

        companion object {
            fun parse(fragment: String): ImageKey {
                val fields = fragment.split(",")
                return ImageKey(
                    index = fields[0].toInt(),
                    cuts = fields.subList(1, 4).map(String::toInt),
                    meta = fields[4].toInt(),
                    key = fields[5].toLong(),
                )
            }
        }
    }

    companion object {
        private const val MAGIC = "MTR5"
        private const val MAGIC_V17 = "MT17"
        private const val V17_PREFIX = "v17:"
        private const val IMAGE_SALT = 0xA515C3F1.toInt()
        private const val HEAD_SIZE = 4096
        private const val STRIDE = 64
        private const val STRIPS = 4
        private const val MIN_STRIP_WIDTH = 4
        private const val NARROW_WIDTH = 32
        private const val FLIP_VERTICAL = 1 shl 4
        private const val PAGE_FAILED = "Sayfa yüklenemedi; bölümü yeniden açıp tekrar deneyin."

        fun v17Fragment(keyB64: String, counterB64: String) = "$V17_PREFIX$keyB64:$counterB64"

        private val PERMUTATIONS: List<List<Int>> = (0 until STRIPS).flatMap { a ->
            (0 until STRIPS).filter { it != a }.flatMap { b ->
                (0 until STRIPS).filter { it != a && it != b }.map { c -> listOf(a, b, c, 6 - a - b - c) }
            }
        }
    }
}
