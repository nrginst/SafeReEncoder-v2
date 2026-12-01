package com.example.safereencoder

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import kotlin.math.roundToLong

enum class HeaderRiskLevel {
    SAFE_VIDEO,
    UNKNOWN,
    DANGEROUS_EXECUTABLE
}

data class VideoMetadata(
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double = 0.0,
    val originalTotalBitrateBps: Long = 0L,
    val hasVideo: Boolean = false,
    val hasAudio: Boolean = false,
    val videoMime: String? = null,
    val audioMime: String? = null
)

data class OutputVideoStats(
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double = 0.0
)

data class HeaderInspectionResult(
    val fileName: String,
    val fileSizeBytes: Long,
    val detectedFormat: String,
    val hexPreview: String,
    val riskLevel: HeaderRiskLevel,
    val warningMessage: String? = null,
    val metadata: VideoMetadata = VideoMetadata()
)

enum class EstimateBadge {
    LOSSLESS,
    OPTIMAL,
    BLOAT_WARNING,
    QUALITY_LOSS_WARNING,
    UNKNOWN
}

data class SizeEstimate(
    val targetVideoBitrateBps: Int,
    val estimatedBytes: Long?,
    val diffPercent: Double?,
    val badge: EstimateBadge,
    val summaryText: String
)

object FileHeaderInspector {

    fun inspect(context: Context, uri: Uri): HeaderInspectionResult {
        var fileName = "unknown_file"
        var fileSize = -1L

        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx != -1) fileName = cursor.getString(nameIdx) ?: fileName
                if (sizeIdx != -1) fileSize = cursor.getLong(sizeIdx)
            }
        }

        val header = ByteArray(16)
        val bytesRead = context.contentResolver.openInputStream(uri)?.use { input ->
            input.read(header)
        } ?: 0

        if (bytesRead <= 0) {
            return HeaderInspectionResult(
                fileName = fileName,
                fileSizeBytes = fileSize,
                detectedFormat = "읽기 실패 또는 빈 파일",
                hexPreview = "-",
                riskLevel = HeaderRiskLevel.UNKNOWN,
                warningMessage = "파일 내용을 읽을 수 없습니다."
            )
        }

        val slice = header.copyOf(bytesRead)
        val hexPreview = slice.joinToString(" ") { "%02X".format(it) }

        if (bytesRead >= 2 && slice[0] == 0x4D.toByte() && slice[1] == 0x5A.toByte()) {
            return HeaderInspectionResult(
                fileName, fileSize, "Windows 실행 파일 (PE / EXE / DLL)", hexPreview,
                HeaderRiskLevel.DANGEROUS_EXECUTABLE,
                "동영상 확장자로 위장한 윈도우 실행 파일입니다. 자동 차단되며 즉시 삭제하세요."
            )
        }
        if (bytesRead >= 4 && slice[0] == 0x50.toByte() && slice[1] == 0x4B.toByte() &&
            slice[2] == 0x03.toByte() && slice[3] == 0x04.toByte()
        ) {
            return HeaderInspectionResult(
                fileName, fileSize, "ZIP / Android APK 압축 파일", hexPreview,
                HeaderRiskLevel.DANGEROUS_EXECUTABLE,
                "APK 또는 ZIP 파일입니다. 악성 앱일 수 있으므로 즉시 삭제하세요."
            )
        }
        if (bytesRead >= 4 && slice[0] == 0x7F.toByte() && slice[1] == 0x45.toByte() &&
            slice[2] == 0x4C.toByte() && slice[3] == 0x46.toByte()
        ) {
            return HeaderInspectionResult(
                fileName, fileSize, "ELF 바이너리 실행 파일", hexPreview,
                HeaderRiskLevel.DANGEROUS_EXECUTABLE,
                "리눅스/안드로이드 바이너리 파일입니다. 즉시 삭제하세요."
            )
        }
        if (bytesRead >= 2 && slice[0] == 0x23.toByte() && slice[1] == 0x21.toByte()) {
            return HeaderInspectionResult(
                fileName, fileSize, "쉘 스크립트 (#!)", hexPreview,
                HeaderRiskLevel.DANGEROUS_EXECUTABLE,
                "동영상이 아닌 스크립트 파일입니다."
            )
        }

        val isMp4Mov = bytesRead >= 8 &&
            slice[4] == 0x66.toByte() && slice[5] == 0x74.toByte() &&
            slice[6] == 0x79.toByte() && slice[7] == 0x70.toByte()
        val isMkvWebm = bytesRead >= 4 &&
            slice[0] == 0x1A.toByte() && slice[1] == 0x45.toByte() &&
            slice[2] == 0xDF.toByte() && slice[3] == 0xA3.toByte()
        val isAvi = bytesRead >= 12 &&
            slice[0] == 0x52.toByte() && slice[1] == 0x49.toByte() &&
            slice[2] == 0x46.toByte() && slice[3] == 0x46.toByte() &&
            slice[8] == 0x41.toByte() && slice[9] == 0x56.toByte() &&
            slice[10] == 0x49.toByte() && slice[11] == 0x20.toByte()
        val isFlv = bytesRead >= 3 &&
            slice[0] == 0x46.toByte() && slice[1] == 0x4C.toByte() && slice[2] == 0x56.toByte()

        val metadata = extractMetadataSafely(context, uri, fileSize)

        return when {
            isMp4Mov -> HeaderInspectionResult(fileName, fileSize, "MP4 / MOV 컨테이너", hexPreview, HeaderRiskLevel.SAFE_VIDEO, null, metadata)
            isMkvWebm -> HeaderInspectionResult(fileName, fileSize, "MKV / WebM 컨테이너", hexPreview, HeaderRiskLevel.SAFE_VIDEO, null, metadata)
            isAvi -> HeaderInspectionResult(fileName, fileSize, "AVI 컨테이너", hexPreview, HeaderRiskLevel.SAFE_VIDEO, null, metadata)
            isFlv -> HeaderInspectionResult(fileName, fileSize, "FLV 컨테이너", hexPreview, HeaderRiskLevel.SAFE_VIDEO, null, metadata)
            else -> HeaderInspectionResult(
                fileName, fileSize, "비표준 컨테이너 또는 손상된 헤더", hexPreview,
                HeaderRiskLevel.UNKNOWN,
                "표준 동영상 헤더와 다르지만 재조립/재인코딩 시도는 가능합니다.",
                metadata
            )
        }
    }

    fun inspectOutputStats(context: Context, uri: Uri): OutputVideoStats {
        val meta = extractMetadataSafely(context, uri, -1L)
        return OutputVideoStats(
            width = meta.width,
            height = meta.height,
            fps = meta.fps
        )
    }

    private fun extractMetadataSafely(context: Context, uri: Uri, fileSizeBytes: Long): VideoMetadata {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var durationUs = 0L
            var width = 0
            var height = 0
            var fps = 0.0
            var hasVideo = false
            var hasAudio = false
            var videoMime: String? = null
            var audioMime: String? = null
            var trackBitrateSum = 0L
            var videoTrackIndex = -1

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue

                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    val d = format.getLong(MediaFormat.KEY_DURATION)
                    if (d > durationUs) durationUs = d
                }
                if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                    val br = format.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
                    if (br > 0) trackBitrateSum += br
                }

                if (mime.startsWith("video/") && !hasVideo) {
                    hasVideo = true
                    videoTrackIndex = i
                    videoMime = mime
                    if (format.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    fps = readFrameRateFromFormat(format)
                } else if (mime.startsWith("audio/") && !hasAudio) {
                    hasAudio = true
                    audioMime = mime
                }
            }

            // 헤더에 프레임 수 키가 없으면 앞부분 샘플 타임스탬프 간격으로 실제 FPS 산출
            if (fps <= 0.0 && videoTrackIndex >= 0) {
                fps = estimateFpsFromSamples(extractor, videoTrackIndex)
            }

            val durationMs = durationUs / 1000L
            val computedTotalBitrate = when {
                fileSizeBytes > 0L && durationMs > 0L -> (fileSizeBytes * 8_000L) / durationMs
                trackBitrateSum > 0L -> trackBitrateSum
                else -> 0L
            }

            VideoMetadata(
                durationMs = durationMs,
                width = width,
                height = height,
                fps = fps,
                originalTotalBitrateBps = computedTotalBitrate,
                hasVideo = hasVideo,
                hasAudio = hasAudio,
                videoMime = videoMime,
                audioMime = audioMime
            )
        } catch (_: Exception) {
            VideoMetadata()
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun readFrameRateFromFormat(format: MediaFormat): Double {
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return 0.0
        return try {
            format.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble()
        } catch (_: Exception) {
            try {
                format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
            } catch (_: Exception) {
                0.0
            }
        }
    }

    private fun estimateFpsFromSamples(extractor: MediaExtractor, videoTrackIndex: Int): Double {
        return try {
            extractor.selectTrack(videoTrackIndex)
            val timestamps = ArrayList<Long>(65)
            var count = 0
            while (count < 65) {
                val ts = extractor.sampleTime
                if (ts < 0L) break
                timestamps.add(ts)
                count++
                if (!extractor.advance()) break
            }
            extractor.unselectTrack(videoTrackIndex)
            if (timestamps.size < 5) return 0.0
            timestamps.sort()
            val spanUs = timestamps.last() - timestamps.first()
            if (spanUs <= 0L) return 0.0
            ((timestamps.size - 1) * 1_000_000.0) / spanUs.toDouble()
        } catch (_: Exception) {
            0.0
        }
    }

    fun estimateOutput(
        inspection: HeaderInspectionResult,
        processingMode: ProcessingMode,
        codec: OutputVideoCodec,
        preset: QualityPreset
    ): SizeEstimate {
        val meta = inspection.metadata

        if (processingMode == ProcessingMode.LOSSLESS_REMUX) {
            val origBytes = if (inspection.fileSizeBytes > 0L) inspection.fileSizeBytes else null
            return SizeEstimate(
                targetVideoBitrateBps = meta.originalTotalBitrateBps.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                estimatedBytes = origBytes,
                diffPercent = if (origBytes != null) 0.0 else null,
                badge = EstimateBadge.LOSSLESS,
                summaryText = "화질 손실 0% · 원본 스트림 무손실 재조립 (용량 동일)"
            )
        }

        val audioBitrateBps = if (meta.hasAudio) 160_000L else 0L
        val originalVideoBitrate = (meta.originalTotalBitrateBps - audioBitrateBps).coerceAtLeast(0L)

        val srcMime = meta.videoMime?.lowercase() ?: ""
        val isModernSource = srcMime.contains("hevc") || srcMime.contains("vp9") || srcMime.contains("av01")
        val codecFactor = when {
            codec == OutputVideoCodec.H265 && !isModernSource -> 0.78
            codec == OutputVideoCodec.H264 && isModernSource -> 1.35
            else -> 1.0
        }

        val pixels = meta.width.toLong() * meta.height.toLong()
        val resolutionFloorBps = when {
            pixels >= 3840L * 2160L -> 18_000_000L
            pixels >= 1920L * 1080L -> 8_000_000L
            pixels >= 1280L * 720L -> 4_500_000L
            pixels > 0L -> 2_200_000L
            else -> 8_000_000L
        }

        val targetVideoBitrateLong = if (preset.fixedBitrateBps != null) {
            preset.fixedBitrateBps.toLong()
        } else {
            val base = if (originalVideoBitrate > 0L) {
                val scaled = (originalVideoBitrate * preset.relativeRatio * codecFactor).roundToLong()
                if (preset.relativeRatio >= 1.0) maxOf(scaled, resolutionFloorBps) else scaled
            } else {
                (resolutionFloorBps * preset.relativeRatio * codecFactor).roundToLong()
            }
            base.coerceIn(1_500_000L, 35_000_000L)
        }

        val targetVideoBitrateInt = targetVideoBitrateLong.coerceIn(1_500_000L, 40_000_000L).toInt()

        if (meta.durationMs <= 0L) {
            return SizeEstimate(
                targetVideoBitrateBps = targetVideoBitrateInt,
                estimatedBytes = null,
                diffPercent = null,
                badge = EstimateBadge.UNKNOWN,
                summaryText = "길이 정보 없음 · 목표 ${formatMbps(targetVideoBitrateInt)}"
            )
        }

        val totalTargetBps = targetVideoBitrateInt.toLong() + audioBitrateBps
        val estimatedBytes = ((totalTargetBps * (meta.durationMs / 1000.0)) / 8.0 * 1.02).roundToLong()
        val diffPercent = if (inspection.fileSizeBytes > 0L) {
            ((estimatedBytes - inspection.fileSizeBytes).toDouble() / inspection.fileSizeBytes.toDouble()) * 100.0
        } else {
            null
        }

        val (badge, summary) = when {
            diffPercent == null -> EstimateBadge.UNKNOWN to "예상 용량 산출 완료"
            diffPercent > 35.0 -> EstimateBadge.BLOAT_WARNING to "용량 증가 (+${"%.0f".format(diffPercent)}%) · 화질 보존 우선"
            diffPercent < -30.0 -> EstimateBadge.QUALITY_LOSS_WARNING to "화질 손실 가능 (${"%.0f".format(diffPercent)}%)"
            else -> {
                val sign = if (diffPercent >= 0) "+" else ""
                EstimateBadge.OPTIMAL to "고화질·적정 용량 ($sign${"%.0f".format(diffPercent)}%)"
            }
        }

        return SizeEstimate(
            targetVideoBitrateBps = targetVideoBitrateInt,
            estimatedBytes = estimatedBytes,
            diffPercent = diffPercent,
            badge = badge,
            summaryText = summary
        )
    }

    private fun formatMbps(bps: Int): String = "%.1f Mbps".format(bps / 1_000_000.0)
}
