package info.chikoski.pixelfray

import android.content.Context
import android.util.Log
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.CpuSelfieSegmenterGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Abstraction for interactive ROI-prompted segmentation so [HybridFrameSegmenter] can be unit
 * tested on the host JVM without MediaPipe JNI.
 */
fun interface InteractiveMaskRunner : AutoCloseable {
    fun segmentWithRoi(width: Int, height: Int, roiRgbaBytes: ByteArray): ForegroundMask?

    fun isPermanentlyUnavailable(): Boolean = false

    override fun close() {}
}

/**
 * [InteractiveMaskRunner] backed by `magic_touch.tflite` running on CPU via
 * [CpuSelfieSegmenterGraph]. The caller encodes the ROI prompt into the alpha channel of
 * [roiRgbaBytes]. Each successful inference returns a newly allocated [ForegroundMask] weight
 * buffer so cached masks remain immutable across threads.
 */
class MediaPipeInteractiveMaskRunner(
    context: Context,
    private val modelAssetPath: String = DEFAULT_MODEL_ASSET_PATH,
) : InteractiveMaskRunner {
    private val appContext = context.applicationContext
    private val lock = ReentrantLock()
    private val closeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cleanupScheduled = AtomicBoolean(false)

    @Volatile
    private var closed = false

    @Volatile
    private var initializationFailed = false

    private var cpuGraph: CpuSelfieSegmenterGraph? = null
    private var consecutiveInferenceFailures = 0
    private var failureLogged = false
    private var directInputBuffer: ByteBuffer? = null

    override fun isPermanentlyUnavailable(): Boolean = initializationFailed

    override fun segmentWithRoi(width: Int, height: Int, roiRgbaBytes: ByteArray): ForegroundMask? {
        if (closed || width <= 0 || height <= 0) {
            return null
        }
        val expectedBytesLong = width.toLong() * height.toLong() * 4L
        if (expectedBytesLong > Int.MAX_VALUE.toLong() || roiRgbaBytes.size.toLong() != expectedBytesLong) {
            return null
        }
        lock.lock()
        try {
            if (closed) return null
            val graph = ensureSegmenterLocked() ?: return null
            val inputBuffer = acquireInputBufferLocked(roiRgbaBytes.size)
            inputBuffer.clear()
            inputBuffer.put(roiRgbaBytes)
            inputBuffer.flip()
            val inputImage = ByteBufferImageBuilder(
                inputBuffer,
                width,
                height,
                MPImage.IMAGE_FORMAT_RGBA,
            ).build()
            try {
                val floats = FrameTrace.section(FrameTrace.SEGMENT) {
                    graph.segment(inputImage)
                } ?: return null
                val maskDim = MediaPipeFrameSegmenter.resolveSquareMaskDimension(floats.size)
                if (maskDim == null) {
                    if (!failureLogged) {
                        failureLogged = true
                        Log.w(TAG, "Unexpected interactive segmenter output size ${floats.size}")
                    }
                    return null
                }
                consecutiveInferenceFailures = 0
                failureLogged = false
                return FrameMaskCompositor.quantizeConfidenceFloatArray(
                    floats = floats,
                    maskWidth = maskDim,
                    maskHeight = maskDim,
                    reuseBuffer = null,
                    applySigmoid = graph.requiresSigmoid,
                    minCoveragePerMille = MaskPromptTracker.OBJECT_MIN_COVERAGE_PER_MILLE,
                )
            } finally {
                runCatching { inputImage.close() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleInferenceFailureLocked(e)
            return null
        } finally {
            lock.unlock()
        }
    }

    private fun handleInferenceFailureLocked(e: Exception) {
        val failedGraph = cpuGraph
        cpuGraph = null
        if (failedGraph != null) {
            runCatching { failedGraph.close() }
        }
        consecutiveInferenceFailures++
        if (!failureLogged) {
            failureLogged = true
            val detail = e.message ?: e.cause?.message ?: e.javaClass.simpleName
            Log.w(TAG, "Interactive segmentation inference failed: $detail")
        }
        if (consecutiveInferenceFailures > MAX_RECOVERY_ATTEMPTS) {
            initializationFailed = true
        }
    }

    private fun ensureSegmenterLocked(): CpuSelfieSegmenterGraph? {
        cpuGraph?.let { return it }
        if (initializationFailed) return null
        return try {
            CpuSelfieSegmenterGraph.create(appContext, modelAssetPath).also {
                cpuGraph = it
            }
        } catch (e: LinkageError) {
            initializationFailed = true
            val detail = e.message ?: e.cause?.message ?: e.javaClass.simpleName
            Log.w(TAG, "MediaPipe native library unavailable on this ABI: $detail", e)
            null
        } catch (e: Exception) {
            initializationFailed = true
            val detail = e.message ?: e.cause?.message ?: e.javaClass.simpleName
            Log.w(TAG, "Interactive segmentation initialization failed: $detail", e)
            null
        }
    }

    private fun acquireInputBufferLocked(byteCount: Int): ByteBuffer {
        val existing = directInputBuffer
        if (existing != null && existing.capacity() == byteCount) {
            return existing
        }
        val created = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
        directInputBuffer = created
        return created
    }

    override fun close() {
        closed = true
        if (lock.tryLock()) {
            try {
                closeResourcesLocked()
            } finally {
                lock.unlock()
            }
            return
        }
        if (cleanupScheduled.compareAndSet(false, true)) {
            closeScope.launch {
                lock.lock()
                try {
                    closeResourcesLocked()
                } finally {
                    lock.unlock()
                }
            }
        }
    }

    private fun closeResourcesLocked() {
        try {
            cpuGraph?.let { runCatching { it.close() } }
        } finally {
            cpuGraph = null
            directInputBuffer = null
        }
    }

    companion object {
        private const val TAG = "MediaPipeInteractive"
        const val DEFAULT_MODEL_ASSET_PATH = "magic_touch.tflite"
        private const val MAX_RECOVERY_ATTEMPTS = 1
    }
}
