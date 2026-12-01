package com.example.safereencoder

import android.content.ContentValues
import android.content.Context
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

enum class ProcessingMode(val label: String, val description: String) {
    LOSSLESS_REMUX(
        label = "무손실 리먹싱 (화질 손실 0% · 권장)",
        description = "재압축 없이 순수 영상·음성 스트림만 추출해 새 MP4로 재조립 (1~2초 소요)"
    ),
    REENCODE(
        label = "완전 재인코딩 (디코더 정화)",
        description = "모든 프레임을 처음부터 다시 인코딩 · 구형 코덱 호환 및 깊은 정화용"
    )
}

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
    ULTRA_PRESERVE(
        label = "무손실급 고화질 (약 130% · 권장)",
        description = "재인코딩 세대 손실 방지 · 원본 디테일 최대한 보존",
        relativeRatio = 1.30
    ),
    ORIGINAL_MATCH(
        label = "원본 수준 유지 (약 110%)",
        description = "원본 비트레이트 + 10% 여유 · 균형 잡힌 화질",
        relativeRatio = 1.10
    ),
    SLIGHT_SAVE(
        label = "고화질 절약 (약 85%)",
        description = "소폭 용량 절감 · 일반 시청용",
        relativeRatio = 0.85
    ),
    FIXED_HIGH(
        label = "고화질 고정 (14 Mbps)",
        description = "1080p 60fps 고화질 고정 비트레이트",
        relativeRatio = 1.0,
        fixedBitrateBps = 14_000_000
    ),
    FIXED_ULTRA(
        label = "초고화질 고정 (22 Mbps)",
        description = "4K 또는 고움직임 영상용 고정 비트레이트",
        relativeRatio = 1.0,
        fixedBitrateBps = 22_000_000
    )
}

data class TranscodeProgress(
    val percent: Int?,
    val elapsedSec: Long,
    val stageNote: String
)

data class TranscodeReport(
    val savedDisplayName: String,
    val savedUri: Uri,
    val outputSizeBytes: Long,
    val actualWidth: Int,
    val actualHeight: Int,
    val actualFps: Double,
    val videoEncoderName: String,
    val audioEncoderName: String,
    val modeBadge: String
)

sealed class TranscodeOutcome {
    data class Success(val report: TranscodeReport) : TranscodeOutcome()
    data class Failure(val reason: String) : TranscodeOutcome()
    data object Cancelled : TranscodeOutcome()
}

@OptIn(UnstableApi::class)
private class ForceVideoReencodeEffect : MatrixTransformation {
    private val identityMatrix = Matrix()
    override fun getMatrix(presentationTimeUs: Long): Matrix = identityMatrix
    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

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

    suspend fun processFile(
        inputUri: Uri,
        sourceName: String,
        metadata: VideoMetadata,
        processingMode: ProcessingMode,
        codec: OutputVideoCodec,
        targetBitrateBps: Int,
        outputTreeUri: Uri?,
        outputFolderLabel: String,
        onProgress: (TranscodeProgress) -> Unit
    ): TranscodeOutcome {
        cancelledByUser = false

        if (processingMode == ProcessingMode.LOSSLESS_REMUX) {
            val remuxResult = runLosslessRemux(
                inputUri = inputUri,
                sourceName = sourceName,
                metadata = metadata,
                outputTreeUri = outputTreeUri,
                outputFolderLabel = outputFolderLabel,
                onProgress = onProgress
            )
            if (remuxResult is TranscodeOutcome.Success || remuxResult is TranscodeOutcome.Cancelled || cancelledByUser) {
                return remuxResult
            }

            // MP4 컨테이너 미지원 코덱 등으로 리먹싱이 불가하면 자동으로 고화질 재인코딩 전환
            val failReason = (remuxResult as? TranscodeOutcome.Failure)?.reason ?: "리먹싱 미지원 코덱"
            onProgress(
                TranscodeProgress(
                    percent = 0,
                    elapsedSec = 0L,
                    stageNote = "무손실 재조립 미지원($failReason) · 고화질 재인코딩으로 자동 전환 중..."
                )
            )
        }

        val firstAttempt = runSingleReencodeAttempt(
            inputUri = inputUri,
            sourceName = sourceName,
            metadata = metadata,
            codec = codec,
            targetBitrateBps = targetBitrateBps,
            fallbackMode = false,
            outputTreeUri = outputTreeUri,
            outputFolderLabel = outputFolderLabel,
            onProgress = onProgress
        )

        if (firstAttempt is TranscodeOutcome.Success || firstAttempt is TranscodeOutcome.Cancelled || cancelledByUser) {
            return firstAttempt
        }

        onProgress(TranscodeProgress(null, 0L, "1차 모드 오류 감지 · 2차 호환 모드(고화질 유지)로 재시도 중..."))

        val secondAttempt = runSingleReencodeAttempt(
            inputUri = inputUri,
            sourceName = sourceName,
            metadata = metadata,
            codec = codec,
            targetBitrateBps = targetBitrateBps,
            fallbackMode = true,
            outputTreeUri = outputTreeUri,
            outputFolderLabel = outputFolderLabel,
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

    /**
     * MediaExtractor + MediaMuxer를 이용해 압축 해제 없이 순수 비디오/오디오 스트림만
     * 새 MP4 컨테이너로 무손실 재조립합니다.
     */
    private suspend fun runLosslessRemux(
        inputUri: Uri,
        sourceName: String,
        metadata: VideoMetadata,
        outputTreeUri: Uri?,
        outputFolderLabel: String,
        onProgress: (TranscodeProgress) -> Unit
    ): TranscodeOutcome = withContext(Dispatchers.IO) {
        val startTimeMs = SystemClock.elapsedRealtime()
        val outputName = buildOutputFileName(sourceName, prefix = "LOSSLESS")
        val cacheFile = File(context.cacheDir, outputName)
        tempOutputFile = cacheFile

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            extractor.setDataSource(context, inputUri, null)

            var srcVideoTrack = -1
            var srcAudioTrack = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            var maxDurationUs = metadata.durationMs * 1000L
            var maxBufferSize = 2 * 1024 * 1024

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue

                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    val d = format.getLong(MediaFormat.KEY_DURATION)
                    if (d > maxDurationUs) maxDurationUs = d
                }
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    val reqSize = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                    if (reqSize > maxBufferSize) maxBufferSize = reqSize
                }

                if (mime.startsWith("video/") && srcVideoTrack == -1) {
                    if (!isMp4CompatibleVideo(mime)) {
                        return@withContext TranscodeOutcome.Failure("MP4 무손실 미지원 비디오 코덱 ($mime)")
                    }
                    srcVideoTrack = i
                    videoFormat = format
                } else if (mime.startsWith("audio/") && srcAudioTrack == -1) {
                    if (!isMp4CompatibleAudio(mime)) {
                        return@withContext TranscodeOutcome.Failure("MP4 무손실 미지원 오디오 코덱 ($mime)")
                    }
                    srcAudioTrack = i
                    audioFormat = format
                }
            }

            if (srcVideoTrack == -1 && srcAudioTrack == -1) {
                return@withContext TranscodeOutcome.Failure("추출 가능한 비디오/오디오 트랙이 없습니다.")
            }

            muxer = MediaMuxer(cacheFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val trackMap = HashMap<Int, Int>()
            if (srcVideoTrack != -1 && videoFormat != null) {
                if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    muxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
                }
                trackMap[srcVideoTrack] = muxer.addTrack(videoFormat)
                extractor.selectTrack(srcVideoTrack)
            }
            if (srcAudioTrack != -1 && audioFormat != null) {
                trackMap[srcAudioTrack] = muxer.addTrack(audioFormat)
                extractor.selectTrack(srcAudioTrack)
            }

            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocateDirect(maxBufferSize.coerceIn(512 * 1024, 16 * 1024 * 1024))
            val bufferInfo = MediaCodec.BufferInfo()
            val lastPtsByTrack = HashMap<Int, Long>()
            var lastUiReportMs = 0L
            var sampleCount = 0

            while (coroutineContext.isActive && !cancelledByUser) {
                val trackIndex = extractor.sampleTrackIndex
                if (trackIndex < 0) break

                val dstTrack = trackMap[trackIndex]
                if (dstTrack == null) {
                    if (!extractor.advance()) break
                    continue
                }

                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val flags = extractor.sampleFlags
                // Codec config 데이터는 addTrack() 시 csd-0/1로 이미 전달되었으므로 중복 기록 제외
                if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    var pts = extractor.sampleTime.coerceAtLeast(0L)
                    val prevPts = lastPtsByTrack[dstTrack]
                    if (prevPts != null && pts < prevPts) {
                        pts = prevPts + 1L
                    }
                    lastPtsByTrack[dstTrack] = pts

                    bufferInfo.offset = 0
                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = pts
                    bufferInfo.flags = if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }

                    buffer.position(0)
                    buffer.limit(sampleSize)
                    muxer.writeSampleData(dstTrack, buffer, bufferInfo)
                    sampleCount++

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUiReportMs >= 200L) {
                        lastUiReportMs = now
                        val pct = if (maxDurationUs > 0L) {
                            ((pts * 100L) / maxDurationUs).toInt().coerceIn(0, 99)
                        } else {
                            null
                        }
                        onProgress(
                            TranscodeProgress(
                                percent = pct,
                                elapsedSec = (now - startTimeMs) / 1000L,
                                stageNote = "무손실 스트림 재조립 중 (화질 손실 0%)"
                            )
                        )
                    }
                }

                if (!extractor.advance()) break
            }

            if (cancelledByUser || !coroutineContext.isActive) {
                cacheFile.delete()
                return@withContext TranscodeOutcome.Cancelled
            }

            if (sampleCount == 0) {
                cacheFile.delete()
                return@withContext TranscodeOutcome.Failure("추출된 미디어 샘플이 없습니다.")
            }

            muxer.stop()
            muxer.release()
            muxer = null
            muxerStarted = false

            onProgress(
                TranscodeProgress(
                    percent = 100,
                    elapsedSec = (SystemClock.elapsedRealtime() - startTimeMs) / 1000L,
                    stageNote = "지정 폴더에 저장 중..."
                )
            )

            val savedLocation = saveOutputFile(cacheFile, outputName, outputTreeUri, outputFolderLabel)
            val finalSize = cacheFile.length()
            cacheFile.delete()

            val stats = FileHeaderInspector.inspectOutputStats(context, savedLocation.uri)

            TranscodeOutcome.Success(
                TranscodeReport(
                    savedDisplayName = savedLocation.displayPath,
                    savedUri = savedLocation.uri,
                    outputSizeBytes = finalSize,
                    actualWidth = stats.width,
                    actualHeight = stats.height,
                    actualFps = stats.fps,
                    videoEncoderName = "원본 스트림 복사 (${metadata.videoMime ?: "Video"})",
                    audioEncoderName = if (srcAudioTrack != -1) "원본 스트림 복사 (${metadata.audioMime ?: "Audio"})" else "없음",
                    modeBadge = "무손실 리먹싱 (화질 손실 0%)"
                )
            )
        } catch (e: Exception) {
            cacheFile.delete()
            if (cancelledByUser) {
                TranscodeOutcome.Cancelled
            } else {
                TranscodeOutcome.Failure("무손실 재조립 오류: ${e.localizedMessage ?: "컨테이너 비호환"}")
            }
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                if (muxerStarted) muxer?.stop()
                muxer?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun isMp4CompatibleVideo(mime: String): Boolean {
        val m = mime.lowercase(Locale.US)
        return m == MimeTypes.VIDEO_H264 ||
            m == MimeTypes.VIDEO_H265 ||
            m == MimeTypes.VIDEO_MP4V ||
            m == MimeTypes.VIDEO_H263
    }

    private fun isMp4CompatibleAudio(mime: String): Boolean {
        val m = mime.lowercase(Locale.US)
        return m == MimeTypes.AUDIO_AAC ||
            m == MimeTypes.AUDIO_AMR_NB ||
            m == MimeTypes.AUDIO_AMR_WB
    }

    private suspend fun runSingleReencodeAttempt(
        inputUri: Uri,
        sourceName: String,
        metadata: VideoMetadata,
        codec: OutputVideoCodec,
        targetBitrateBps: Int,
        fallbackMode: Boolean,
        outputTreeUri: Uri?,
        outputFolderLabel: String,
        onProgress: (TranscodeProgress) -> Unit
    ): TranscodeOutcome {
        val outputName = buildOutputFileName(sourceName, prefix = "SAFE")
        val cacheFile = File(context.cacheDir, outputName)
        tempOutputFile = cacheFile

        val startTimeMs = SystemClock.elapsedRealtime()
        val modeLabel = if (fallbackMode) "2차 호환 재인코딩" else "1차 정밀 재인코딩"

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
                    val encoderSettingsBuilder = VideoEncoderSettings.Builder()
                        .setBitrate(targetBitrateBps)
                    if (!fallbackMode) {
                        encoderSettingsBuilder.setBitrateMode(
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                        )
                    }

                    val encoderFactory = DefaultEncoderFactory.Builder(context)
                        .setRequestedVideoEncoderSettings(encoderSettingsBuilder.build())
                        .setEnableFallback(fallbackMode)
                        .build()

                    val timeoutMs = if (fallbackMode) 180_000L else 120_000L
                    val transformer = Transformer.Builder(context)
                        .setVideoMimeType(codec.mimeType)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoderFactory)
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
                        val editedMediaItem = EditedMediaItem.Builder(mediaItem)
                            .setRemoveAudio(!metadata.hasAudio && metadata.hasVideo)
                            .setEffects(Effects(emptyList(), listOf(ForceVideoReencodeEffect())))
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
                        stageNote = "지정 폴더에 저장 중..."
                    )
                )
                withContext(Dispatchers.IO) {
                    try {
                        val savedLocation = saveOutputFile(cacheFile, outputName, outputTreeUri, outputFolderLabel)
                        val size = cacheFile.length()
                        cacheFile.delete()
                        val stats = FileHeaderInspector.inspectOutputStats(context, savedLocation.uri)

                        TranscodeOutcome.Success(
                            TranscodeReport(
                                savedDisplayName = savedLocation.displayPath,
                                savedUri = savedLocation.uri,
                                outputSizeBytes = size,
                                actualWidth = stats.width,
                                actualHeight = stats.height,
                                actualFps = stats.fps,
                                videoEncoderName = exportResult.videoEncoderName ?: codec.label,
                                audioEncoderName = exportResult.audioEncoderName ?: "AAC",
                                modeBadge = if (fallbackMode) "2차 호환 재인코딩" else "완전 재인코딩"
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

    private fun buildOutputFileName(sourceName: String, prefix: String): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeBase = sourceName
            .substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9가-힣_-]"), "_")
            .take(24)
            .ifBlank { "video" }
        return "${prefix}_${safeBase}_${timestamp}.mp4"
    }

    private data class SavedFileLocation(val uri: Uri, val displayPath: String)

    private fun saveOutputFile(
        sourceFile: File,
        displayName: String,
        outputTreeUri: Uri?,
        outputFolderLabel: String
    ): SavedFileLocation {
        if (outputTreeUri != null) {
            return saveToCustomTreeUri(sourceFile, displayName, outputTreeUri, outputFolderLabel)
        }
        return saveToDefaultMoviesGallery(sourceFile, displayName)
    }

    private fun saveToCustomTreeUri(
        sourceFile: File,
        displayName: String,
        treeUri: Uri,
        folderLabel: String
    ): SavedFileLocation {
        val resolver = context.contentResolver
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val createdUri = DocumentsContract.createDocument(
            resolver,
            parentDocUri,
            "video/mp4",
            displayName
        ) ?: throw IllegalStateException("선택한 저장 폴더에 파일을 생성할 수 없습니다. 폴더 권한을 다시 지정해 주세요.")

        resolver.openOutputStream(createdUri)?.use { out ->
            sourceFile.inputStream().use { input ->
                input.copyTo(out)
            }
        } ?: throw IllegalStateException("선택한 폴더의 출력 스트림을 열 수 없습니다.")

        return SavedFileLocation(
            uri = createdUri,
            displayPath = "$folderLabel/$displayName"
        )
    }

    private fun saveToDefaultMoviesGallery(sourceFile: File, displayName: String): SavedFileLocation {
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

        return SavedFileLocation(
            uri = uri,
            displayPath = "Movies/SafeReEncoder/$displayName"
        )
    }

    private class CancellationMarkerException : Exception()
}
