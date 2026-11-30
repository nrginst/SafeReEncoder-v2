package com.example.safereencoder

import android.content.ContentValues
import android.content.Context
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MatrixTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class OutputVideoCodec(val label: String, val mimeType: String) {
    H264("H.264 (최고 호환성)", MimeTypes.VIDEO_H264),
    H265("H.265 / HEVC (고효율·저용량)", MimeTypes.VIDEO_H265)
}

enum class QualityPreset(val label: String, val bitrateBps: Int) {
    ULTRA("초고화질 (20 Mbps)", 20_000_000),
    HIGH("고화질 (12 Mbps)", 12_000_000),
    BALANCED("표준 고화질 (8 Mbps)", 8_000_000)
}

data class TranscodeReport(
    val savedDisplayName: String,
    val savedUri: Uri,
    val outputSizeBytes: Long,
    val videoEncoderName: String,
    val audioEncoderName: String
)

/**
 * 화질 변형 없는 항등 행렬을 적용하되 isNoOp = false를 반환하여
 * Media3의 비디오 스트림 복사(Transmuxing)를 차단하고 강제 재인코딩을 유도합니다.
 */
@OptIn(UnstableApi::class)
private class ForceVideoReencodeEffect : MatrixTransformation {
    private val identityMatrix = Matrix()
    override fun getMatrix(presentationTimeUs: Long): Matrix = identityMatrix
    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

/**
 * 디코딩된 PCM 오디오 데이터를 그대로 통과시키되 활성 상태를 유지하여
 * 오디오 스트림 복사를 차단하고 AAC 강제 재인코딩을 유도합니다.
 */
@OptIn(UnstableApi::class)
private class ForceAudioReencodeProcessor : BaseAudioProcessor() {
    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat
    ): AudioProcessor.AudioFormat {
        return if (inputAudioFormat.encoding == C.ENCODING_INVALID) {
            AudioProcessor.AudioFormat.NOT_SET
        } else {
            inputAudioFormat
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val outputBuffer = replaceOutputBuffer(remaining)
        outputBuffer.put(inputBuffer)
        outputBuffer.flip()
    }
}

@OptIn(UnstableApi::class)
class SafeVideoTranscoder(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeTransformer: Transformer? = null
    private var tempOutputFile: File? = null
    private var progressRunnable: Runnable? = null

    fun start(
        inputUri: Uri,
        codec: OutputVideoCodec,
        quality: QualityPreset,
        scope: CoroutineScope,
        onProgress: (Int) -> Unit,
        onSuccess: (TranscodeReport) -> Unit,
        onError: (String) -> Unit
    ) {
        cancel()

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outputName = "SAFE_${timestamp}.mp4"
        val cacheFile = File(context.cacheDir, outputName)
        tempOutputFile = cacheFile

        val encoderSettings = VideoEncoderSettings.Builder()
            .setBitrate(quality.bitrateBps)
            .build()

        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(encoderSettings)
            .setEnableFallback(true)
            .build()

        val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
            .setEffects(
                Effects(
                    listOf(ForceAudioReencodeProcessor()),
                    listOf(ForceVideoReencodeEffect())
                )
            )
            .build()

        val transformer = Transformer.Builder(context)
            .setVideoMimeType(codec.mimeType)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    stopProgressPolling()
                    onProgress(100)

                    scope.launch(Dispatchers.IO) {
                        try {
                            val savedUri = saveToMoviesGallery(cacheFile, outputName)
                            val size = cacheFile.length()
                            cacheFile.delete()

                            val report = TranscodeReport(
                                savedDisplayName = "Movies/SafeReEncoder/$outputName",
                                savedUri = savedUri,
                                outputSizeBytes = size,
                                videoEncoderName = exportResult.videoEncoderName ?: codec.label,
                                audioEncoderName = exportResult.audioEncoderName ?: "AAC"
                            )
                            withContext(Dispatchers.Main) {
                                activeTransformer = null
                                onSuccess(report)
                            }
                        } catch (e: Exception) {
                            cacheFile.delete()
                            withContext(Dispatchers.Main) {
                                activeTransformer = null
                                onError("결과 파일 저장 실패: ${e.localizedMessage}")
                            }
                        }
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    stopProgressPolling()
                    cacheFile.delete()
                    activeTransformer = null
                    onError(
                        "재인코딩 실패 (${exportException.errorCodeName}): " +
                            "${exportException.localizedMessage ?: "지원하지 않거나 손상된 파일입니다."}"
                    )
                }
            })
            .build()

        activeTransformer = transformer

        mainHandler.post {
            try {
                transformer.start(editedMediaItem, cacheFile.absolutePath)
                startProgressPolling(transformer, onProgress)
            } catch (e: Exception) {
                cacheFile.delete()
                activeTransformer = null
                onError("변환 시작 실패: ${e.localizedMessage}")
            }
        }
    }

    fun cancel() {
        stopProgressPolling()
        mainHandler.post {
            activeTransformer?.cancel()
            activeTransformer = null
        }
        tempOutputFile?.delete()
        tempOutputFile = null
    }

    private fun startProgressPolling(transformer: Transformer, onProgress: (Int) -> Unit) {
        val progressHolder = ProgressHolder()
        val runnable = object : Runnable {
            override fun run() {
                val state = transformer.getProgress(progressHolder)
                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onProgress(progressHolder.progress.coerceIn(0, 99))
                }
                if (activeTransformer === transformer) {
                    mainHandler.postDelayed(this, 250L)
                }
            }
        }
        progressRunnable = runnable
        mainHandler.post(runnable)
    }

    private fun stopProgressPolling() {
        progressRunnable?.let { mainHandler.removeCallbacks(it) }
        progressRunnable = null
    }

    private fun saveToMoviesGallery(sourceFile: File, displayName: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_MOVIES}/SafeReEncoder"
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore 항목을 생성할 수 없습니다.")

        resolver.openOutputStream(uri)?.use { out ->
            sourceFile.inputStream().use { input ->
                input.copyTo(out)
            }
        } ?: throw IllegalStateException("출력 스트림을 열 수 없습니다.")

        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)

        return uri
    }
}
