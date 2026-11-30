package com.example.safereencoder

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns

enum class HeaderRiskLevel {
    SAFE_VIDEO,
    UNKNOWN,
    DANGEROUS_EXECUTABLE
}

data class HeaderInspectionResult(
    val fileName: String,
    val fileSizeBytes: Long,
    val detectedFormat: String,
    val hexPreview: String,
    val riskLevel: HeaderRiskLevel,
    val warningMessage: String? = null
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

        // 1. 실행 파일 및 압축(APK) 위장 시그니처 탐지
        if (bytesRead >= 2 && slice[0] == 0x4D.toByte() && slice[1] == 0x5A.toByte()) {
            return HeaderInspectionResult(
                fileName, fileSize, "Windows 실행 파일 (PE / EXE / DLL)", hexPreview,
                HeaderRiskLevel.DANGEROUS_EXECUTABLE,
                "동영상 확장자로 위장한 윈도우 실행 파일입니다. 변환하지 말고 즉시 삭제하세요."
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

        // 2. 정상 동영상 컨테이너 시그니처 확인
        val isMp4Mov = bytesRead >= 8 &&
            slice[4] == 0x66.toByte() && slice[5] == 0x74.toByte() &&
            slice[6] == 0x79.toByte() && slice[7] == 0x70.toByte() // "ftyp"
        val isMkvWebm = bytesRead >= 4 &&
            slice[0] == 0x1A.toByte() && slice[1] == 0x45.toByte() &&
            slice[2] == 0xDF.toByte() && slice[3] == 0xA3.toByte()
        val isAvi = bytesRead >= 12 &&
            slice[0] == 0x52.toByte() && slice[1] == 0x49.toByte() &&
            slice[2] == 0x46.toByte() && slice[3] == 0x46.toByte() && // "RIFF"
            slice[8] == 0x41.toByte() && slice[9] == 0x56.toByte() &&
            slice[10] == 0x49.toByte() && slice[11] == 0x20.toByte() // "AVI "
        val isFlv = bytesRead >= 3 &&
            slice[0] == 0x46.toByte() && slice[1] == 0x4C.toByte() && slice[2] == 0x56.toByte()

        return when {
            isMp4Mov -> HeaderInspectionResult(fileName, fileSize, "MP4 / MOV 컨테이너 (ftyp)", hexPreview, HeaderRiskLevel.SAFE_VIDEO)
            isMkvWebm -> HeaderInspectionResult(fileName, fileSize, "MKV / WebM 컨테이너 (EBML)", hexPreview, HeaderRiskLevel.SAFE_VIDEO)
            isAvi -> HeaderInspectionResult(fileName, fileSize, "AVI 컨테이너 (RIFF)", hexPreview, HeaderRiskLevel.SAFE_VIDEO)
            isFlv -> HeaderInspectionResult(fileName, fileSize, "FLV 컨테이너", hexPreview, HeaderRiskLevel.SAFE_VIDEO)
            else -> HeaderInspectionResult(
                fileName, fileSize, "알 수 없는 컨테이너 또는 손상된 헤더", hexPreview,
                HeaderRiskLevel.UNKNOWN,
                "표준 동영상 헤더와 일치하지 않습니다. 변환 시도 시 오류가 발생할 수 있습니다."
            )
        }
    }
}
