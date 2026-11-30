package com.example.safereencoder

import android.content.ContentValues
import android.content.Context
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

enum class OutputVideoCodec(val label: String, val mimeType: String) {
    H264("H.264 (최고 호환성)", MimeTypes.VIDEO_H264),
    H265("H.265 / HEVC (고효율·저용량)", MimeTypes.VIDEO_H265)
}

enum class QualityPreset(
    val label: String,
    val description: String,
    val relativeRatio: Double,
    val fixedBitrateBps: Int? = null
) {
    ORIGINAL_MATCH(
        label = "원본 수준 유지 (권장)",
        description = "원본 비트레이트에 자동 맞춤 · 뻥튀기 방지",
        relativeRatio = 1.0
    ),
    SLIGHT_SAVE(
        label = "고화질 절약 (약 80%)",
        description = "화질 체감 차이 적음 · 용량 소폭 절감",
        relativeRatio = 0.80
    ),
    COMPACT(
        label = "용량 절약 (약 60%)",
        description = "보관 용량 대폭 절감 · 미세 손실 가능",
        relativeRatio = 0.60
    ),
    FIXED_STANDARD(
        label = "표준 고정 (6 Mbps)",
        description = "1080p 일반 영상용 고정 비트레이트",
        relativeRatio = 1.0,
        fixedBitrateBps = 6_000_000
    ),
    FIXED_HIGH(
        label = "고화질 고정 (12 Mbps)",
        description = "고프레임·고화질 영상용 고정 비트레이트",
        relativeRatio = 1.0,
        fixedBitrateBps = 12_000_000
    )
}

data class TranscodeProgress(
    val percent: Int?, // null이면 진행률 미지원 포맷 (움직이는 인디케이터 표시)
    val elapsedSec: Long,
    val stageNote: String
)

data class TranscodeReport(
    val savedDisplayName: String,
    val savedUri: Uri,
    val outputSizeBytes: Long,
    val videoEncoderName: String,
    val audioEncoderName: String,
    val usedFallbackMode: Boolean
)

sealed class TranscodeOutcome {
    data class Success(val report: TranscodeReport) : TranscodeOutcome()
    data class Failure(val reason: String) : TranscodeOutcome()
    data object Cancelled : TranscodeOutcome()
}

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
 * 디코딩된 PCM 오디오를 통과시키며 활성 상태를 유지해 AAC 강제 재인코딩을 유도합니다.
 */
@OptIn(UnstableApi::class)
private class ForceAudioReencodeProcessor : BaseAudioProcessor() {
    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat
    ): AudioProcessor.AudioFormat {
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_FLOAT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT -> inputAudioFormat
            else -> AudioProcessor.AudioFormat.NOT_SET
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
    @Volatile
    private var activeTransformer: Transformer? = null
    @Volatile
    private var tempOutputFile: File? = null
    @Volatile
    private var progressRunnable: Runnable? = null
    @Volatile
    private var cancelledByUser: Boolean = false

    /**
     * 순차 배치 처리를 위한 suspend 함수.
     * 1차 정밀 모드(트랙 분리 + 목표 비트레이트) 실패 시 자동으로 2차 호환 모드로 1회 재시도합니다.
     */
    suspend fun transcodeFile(
        inputUri: Uri,
        sourceName: String,
        metadata: VideoMetadata,
        codec: OutputVideoCodec,
        targetBitrateBps: Int,
        onProgress: (TranscodeProgress) -> Unit
    ): TranscodeOutcome {
        cancelledByUser = false

        val firstAttempt = runSingleAttempt(
            inputUri = inputUri,
            sourceName = sourceName,
            metadata = metadata,
            codec = codec,
            targetBitrateBps = targetBitrateBps,
            fallbackMode = false,
            onProgress = onProgress
        )

        if (firstAttempt is TranscodeOutcome.Success || firstAttempt is TranscodeOutcome.Cancelled || cancelledByUser) {
            return firstAttempt
        }

        // 1차 시도 실패 시 호환 모드(인코더 자동 비트레이트 + 단순 파이프라인)로 자동 재시도
        onProgress(TranscodeProgress(null, 0L, "1차 모드 오류 감지 · 2차 호환 모드로 자동 재시도 중..."))

        val secondAttempt = runSingleAttempt(
            inputUri = inputUri,
            sourceName = sourceName,
            metadata = metadata,
            codec = codec,
            targetBitrateBps = null,
            fallbackMode = true,
            onProgress = onProgress
        )

        return if (secondAttempt is TranscodeOutcome.Failure && firstAttempt is TranscodeOutcome.Failure) {
            TranscodeOutcome.Failure(
                "1차: ${firstAttempt.reason}\n2차(호환 모드): ${secondAttempt.reason}"
            )
        } else {
            secondAttempt
        }
    }

    private suspend fun runSingleAttempt(
        inputUri: Uri,
        sourceName: String,
        metadata: VideoMetadata,
        codec: OutputVideoCodec,
        targetBitrateBps: Int?,
        fallbackMode: Boolean,
        onProgress: (TranscodeProgress) -> Unit
    ): TranscodeOutcome {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeBase = sourceName
            .substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9가-힣_-]"), "_")
            .take(24)
            .ifBlank { "video" }
        val outputName = "SAFE_${safeBase}_${timestamp}.mp4"
        val cacheFile = File(context.cacheDir, outputName)
        tempOutputFile = cacheFile

        val startTimeMs = SystemClock.elapsedRealtime()
        val modeLabel = if (fallbackMode) "2차 호환 모드" else "1차 정밀 재인코딩"

        val exportResultOrError = suspendCancellableCoroutine<Result<ExportResult>> { cont ->
            cont.invokeOnCancellation {
                cancelInternal()
            }

            mainHandler.post {
                if (cancelledByUser || !cont.isActive) {
                    cacheFile.delete()
                    if (cont.isActive) cont.resume(Result.failure(CancellationMarkerException()))
                    return@post
                }

                try {
                    val encoderFactoryBuilder = DefaultEncoderFactory.Builder(context)
                        .setEnableFallback(true)

                    if (!fallbackMode && targetBitrateBps != null) {
                        val encoderSettings = VideoEncoderSettings.Builder()
                            .setBitrate(targetBitrateBps)
                            .build()
                        encoderFactoryBuilder.setRequestedVideoEncoderSettings(encoderSettings)
                    }

                    val timeoutMs = if (fallbackMode) 180_000L else 120_000L
                    val transformer = Transformer.Builder(context)
                        .setVideoMimeType(codec.mimeType)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoderFactoryBuilder.build())
                        .setMaxDelayBetweenMuxerSamplesMs(timeoutMs)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(
                                composition: Composition,
                                exportResult: ExportResult
                            ) {
                                stopProgressPolling()
                                activeTransformer = null
                                if (cont.isActive) {
                                    cont.resume(Result.success(exportResult))
                                }
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException
                            ) {
                                stopProgressPolling()
                                activeTransformer = null
                                cacheFile.delete()
                                if (cont.isActive) {
                                    cont.resume(Result.failure(exportException))
                                }
                            }
                        })
                        .build()

                    activeTransformer = transformer

                    val mediaItem = MediaItem.fromUri(inputUri)

                    if (!fallbackMode && metadata.hasAudio) {
                        // 오디오/비디오 트랙을 분리 시퀀스로 구성하여 VFR·타임스탬프 교차 대기(Muxer timeout) 방지
                        val videoOnlyItem = EditedMediaItem.Builder(mediaItem)
                            .setRemoveAudio(true)
                            .setEffects(Effects(emptyList(), listOf(ForceVideoReencodeEffect())))
                            .build()

                        val audioOnlyItem = EditedMediaItem.Builder(mediaItem)
                            .setRemoveVideo(true)
                            .setEffects(Effects(listOf(ForceAudioReencodeProcessor()), emptyList()))
                            .build()

                        val composition = Composition.Builder(
                            listOf(
                                EditedMediaItemSequence(videoOnlyItem),
                                EditedMediaItemSequence(audioOnlyItem)
                            )
                        ).build()

                        transformer.start(composition, cacheFile.absolutePath)
                    } else {
                        // 오디오가 없거나 2차 호환 모드일 때는 단일 시퀀스로 안전하게 실행
                        val videoEffects = listOf(ForceVideoReencodeEffect())
                        val editedMediaItem = EditedMediaItem.Builder(mediaItem)
                            .setRemoveAudio(!metadata.hasAudio && metadata.hasVideo)
                            .setEffects(Effects(emptyList(), videoEffects))
                            .build()

                        transformer.start(editedMediaItem, cacheFile.absolutePath)
                    }

                    startProgressPolling(transformer, startTimeMs, modeLabel, onProgress)
                } catch (e: Exception) {
                    stopProgressPolling()
                    activeTransformer = null
                    cacheFile.delete()
                    if (cont.isActive) {
                        cont.resume(Result.failure(e))
                    }
                }
            }
        }

        if (cancelledByUser) {
            cacheFile.delete()
            return TranscodeOutcome.Cancelled
        }

        return exportResultOrError.fold(
            onSuccess = { exportResult ->
                onProgress(
                    TranscodeProgress(
                        percent = 100,
                        elapsedSec = (SystemClock.elapsedRealtime() - startTimeMs) / 1000L,
                        stageNote = "갤러리(Movies/SafeReEncoder)에 저장 중..."
                    )
                )
                withContext(Dispatchers.IO) {
                    try {
                        val savedUri = saveToMoviesGallery(cacheFile, outputName)
                        val size = cacheFile.length()
                        cacheFile.delete()
                        TranscodeOutcome.Success(
                            TranscodeReport(
                                savedDisplayName = "Movies/SafeReEncoder/$outputName",
                                savedUri = savedUri,
                                outputSizeBytes = size,
                                videoEncoderName = exportResult.videoEncoderName ?: codec.label,
                                audioEncoderName = exportResult.audioEncoderName ?: "AAC",
                                usedFallbackMode = fallbackMode
                            )
                        )
                    } catch (e: Exception) {
                        cacheFile.delete()
                        TranscodeOutcome.Failure("결과 파일 저장 실패: ${e.localizedMessage}")
                    }
                }
            },
            onFailure = { throwable ->
                cacheFile.delete()
                if (throwable is CancellationMarkerException || cancelledByUser) {
                    TranscodeOutcome.Cancelled
                } else if (throwable is ExportException) {
                    val causeMsg = throwable.cause?.localizedMessage?.let { " ($it)" } ?: ""
                    TranscodeOutcome.Failure(
                        "${throwable.errorCodeName}: ${throwable.localizedMessage ?: "변환 실패"}$causeMsg"
                    )
                } else {
                    TranscodeOutcome.Failure(throwable.localizedMessage ?: "알 수 없는 변환 오류")
                }
            }
        )
    }

    fun cancel() {
        cancelledByUser = true
        cancelInternal()
    }

    private fun cancelInternal() {
        stopProgressPolling()
        mainHandler.post {
            try {
                activeTransformer?.cancel()
            } catch (_: Exception) {
            }
            activeTransformer = null
        }
        tempOutputFile?.delete()
        tempOutputFile = null
    }

    private fun startProgressPolling(
        transformer: Transformer,
        startTimeMs: Long,
        modeLabel: String,
        onProgress: (TranscodeProgress) -> Unit
    ) {
        val progressHolder = ProgressHolder()
        val runnable = object : Runnable {
            override fun run() {
                val elapsedSec = (SystemClock.elapsedRealtime() - startTimeMs) / 1000L
                val state = transformer.getProgress(progressHolder)
                val progressData = when (state) {
                    Transformer.PROGRESS_STATE_AVAILABLE -> TranscodeProgress(
                        percent = progressHolder.progress.coerceIn(0, 99),
                        elapsedSec = elapsedSec,
                        stageNote = "$modeLabel 진행 중"
                    )
                    Transformer.PROGRESS_STATE_UNAVAILABLE -> TranscodeProgress(
                        percent = null,
                        elapsedSec = elapsedSec,
                        stageNote = "$modeLabel · 진행률 미지원 포맷(변환 중)"
                    )
                    else -> TranscodeProgress(
                        percent = 0,
                        elapsedSec = elapsedSec,
                        stageNote = "$modeLabel · 디코더 준비 중"
                    )
                }
                onProgress(progressData)

                if (activeTransformer === transformer) {
                    mainHandler.postDelayed(this, 300L)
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

    private class CancellationMarkerException : Exception()
}
