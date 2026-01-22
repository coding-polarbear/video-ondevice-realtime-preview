package com.example.videorealtimepreviewtest

import android.content.Context
import android.graphics.*
import androidx.annotation.RawRes
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlRect
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.effect.*
import com.google.common.util.concurrent.*
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.*
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import androidx.core.graphics.createBitmap

@UnstableApi
class PersonMaskLandscapeEffect(context: Context) :
    ByteBufferGlEffect<Bitmap>(PersonMaskLandscapeProcessor(context))

@UnstableApi
private class PersonMaskLandscapeProcessor(
    private val context: Context
) : ByteBufferGlEffect.Processor<Bitmap> {

    private var modelW = 256
    private var modelH = 144

    private var inputWidth: Int = 0
    private var inputHeight: Int = 0

    private val interpreter: Interpreter

    private val running = AtomicBoolean(false)
    @Volatile private var lastResultBitmap: Bitmap? = null

    private var reusableScaledBitmap: Bitmap? = null
    private var reusableMaskBitmap: Bitmap? = null
    private var reusablePixels: IntArray? = null

    private var inputByteBuffer: ByteBuffer? = null
    private var outputByteBuffer: ByteBuffer? = null
    private var outputFloats: FloatArray? = null

    private var flipBitmap: Bitmap? = null
    private var flipCanvas: Canvas? = null
    private val flipMatrix = Matrix().apply { setScale(1f, -1f) }

    private var uploadTexId: Int = 0
    private var uploadFboId: Int = 0
    private var uploadW: Int = 0
    private var uploadH: Int = 0

    private val exec: ListeningExecutorService =
        MoreExecutors.listeningDecorator(Util.newSingleThreadExecutor("seg-tf"))

    init {
        val options = Interpreter.Options().apply {
            setNumThreads(4)
        }

        interpreter = Interpreter(
            loadModelFromRaw(context, R.raw.selfie_segmentation_landscape),
            options
        )

        val inShape = interpreter.getInputTensor(0).shape()

        if (inShape.size >= 4) {
            modelH = inShape[1]
            modelW = inShape[2]
        }

        val outShape = interpreter.getOutputTensor(0).shape()
        val outSize = outShape.fold(1) { acc, v -> acc * v }

        outputByteBuffer = ByteBuffer.allocateDirect(outSize * 4).order(ByteOrder.nativeOrder())
        outputFloats = FloatArray(outSize)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        this.inputWidth = inputWidth
        this.inputHeight = inputHeight

        val inputBytes = modelH * modelW * 3 * 4
        if (inputByteBuffer?.capacity() != inputBytes) {
            inputByteBuffer = ByteBuffer.allocateDirect(inputBytes).order(ByteOrder.nativeOrder())
        }

        val outShape = interpreter.getOutputTensor(0).shape()
        val outH = if (outShape.size >= 4) outShape[1] else modelH
        val outW = if (outShape.size >= 4) outShape[2] else modelW
        ensureMaskBitmap(outW, outH)
        ensureUploadTexture(outW, outH)

        return Size(inputWidth, inputHeight)
    }

    override fun getScaledRegion(presentationTimeUs: Long): GlRect =
        GlRect(0, 0, inputWidth, inputHeight)

    override fun processImage(
        image: ByteBufferGlEffect.Image,
        presentationTimeUs: Long
    ): ListenableFuture<Bitmap> {

        val cached = lastResultBitmap
        if (!running.compareAndSet(false, true)) {
            return Futures.immediateFuture(cached ?: fallbackBlackBitmap())
        }

        return exec.submit<Bitmap> {
            try {
                val src = image.copyToBitmap()

                val scaled = ensureScaledBitmap(modelW, modelH)
                Canvas(scaled).drawBitmap(src, null, Rect(0, 0, modelW, modelH), null)

                val inBuf = inputByteBuffer!!
                inBuf.rewind()
                bitmapToFloatHwc01(scaled, inBuf)

                val outBuf = outputByteBuffer!!
                outBuf.rewind()
                interpreter.run(inBuf, outBuf)

                outBuf.rewind()
                val outArr = outputFloats!!
                outBuf.asFloatBuffer().get(outArr)

                val maskBmp = reusableMaskBitmap!!
                val pixels = reusablePixels!!
                val w = maskBmp.width
                val h = maskBmp.height

                val count = min(outArr.size, w * h)
                for (i in 0 until count) {
                    val v = outArr[i]
                    val personProb = v
                    val bw = if (personProb >= 0.5f) 255 else 0
                    pixels[i] = (0xFF shl 24) or (bw shl 16) or (bw shl 8) or bw
                }

                for (i in count until w * h) {
                    pixels[i] = 0xFF000000.toInt()
                }

                maskBmp.setPixels(pixels, 0, w, 0, 0, w, h)

                lastResultBitmap = maskBmp
                maskBmp
            } finally {
                running.set(false)
            }
        }
    }

    override fun finishProcessingAndBlend(
        outputFrame: GlTextureInfo,
        presentationTimeUs: Long,
        result: Bitmap
    ) {
        try {
            // y-flip 재사용 비트맵에 그려서 업로드
            val flipped = ensureFlipBitmap(result.width, result.height)
            val c = flipCanvas!!
            c.setMatrix(flipMatrix)
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            c.drawBitmap(result, 0f, -result.height.toFloat(), null)
            c.setMatrix(null)

            ensureUploadTexture(flipped.width, flipped.height)

            GlUtil.setTexture(uploadTexId, flipped)

            GlUtil.blitFrameBuffer(
                uploadFboId,
                GlRect(0, 0, uploadW, uploadH),
                outputFrame.fboId,
                getScaledRegion(presentationTimeUs),
            )
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException.from(e)
        }
    }

    override fun release() {
        runCatching {
            if (uploadTexId != 0) GlUtil.deleteTexture(uploadTexId)
            if (uploadFboId != 0) GlUtil.deleteFbo(uploadFboId)
        }
        uploadTexId = 0
        uploadFboId = 0
    }


    private fun ensureScaledBitmap(w: Int, h: Int): Bitmap {
        val cur = reusableScaledBitmap
        if (cur != null && cur.width == w && cur.height == h) return cur
        reusableScaledBitmap?.recycle()
        return createBitmap(w, h).also {
            reusableScaledBitmap = it
        }
    }

    private fun ensureMaskBitmap(w: Int, h: Int) {
        val cur = reusableMaskBitmap
        if (cur != null && cur.width == w && cur.height == h) return
        reusableMaskBitmap?.recycle()
        reusableMaskBitmap = createBitmap(w, h)
        reusablePixels = IntArray(w * h)
    }

    private fun ensureFlipBitmap(w: Int, h: Int): Bitmap {
        val cur = flipBitmap
        if (cur != null && cur.width == w && cur.height == h) return cur
        flipBitmap?.recycle()
        val bmp = createBitmap(w, h)
        flipBitmap = bmp
        flipCanvas = Canvas(bmp)
        return bmp
    }

    private fun ensureUploadTexture(w: Int, h: Int) {
        if (uploadTexId != 0 && uploadW == w && uploadH == h) return

        if (uploadTexId != 0) GlUtil.deleteTexture(uploadTexId)
        if (uploadFboId != 0) GlUtil.deleteFbo(uploadFboId)

        uploadW = w
        uploadH = h
        uploadTexId = GlUtil.createTexture(w, h, /*useHighPrecisionColorComponents=*/ false)
        uploadFboId = GlUtil.createFboForTexture(uploadTexId)
    }

    private fun fallbackBlackBitmap(): Bitmap {
        return createBitmap(2, 2).apply {
            eraseColor(Color.BLACK)
        }
    }

    private fun bitmapToFloatHwc01(bitmap: Bitmap, out: ByteBuffer) {
        // ARGB_8888 -> float32 HWC 0..1
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val fb = out.asFloatBuffer()
        fb.rewind()
        for (i in 0 until w * h) {
            val c = pixels[i]
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            fb.put(r); fb.put(g); fb.put(b)
        }
        fb.rewind()
    }

    private fun loadModelFromRaw(context: Context, @RawRes rawId: Int): ByteBuffer {
        val fd = context.resources.openRawResourceFd(rawId)
        FileInputStream(fd.fileDescriptor).use { input ->
            val channel = input.channel
            return channel
                .map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                .order(ByteOrder.nativeOrder())
        }
    }
}