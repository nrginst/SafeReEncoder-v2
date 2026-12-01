package com.example.safereencoder

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

enum class QueueItemStatus {
    PENDING,
    BLOCKED,
    ENCODING,
    DONE,
    FAILED,
    CANCELLED
}

data class QueueItem(
    val uri: Uri,
    val inspection: HeaderInspectionResult,
    val status: QueueItemStatus = if (inspection.riskLevel == HeaderRiskLevel.DANGEROUS_EXECUTABLE) {
        QueueItemStatus.BLOCKED
    } else {
        QueueItemStatus.PENDING
    },
    val progress: TranscodeProgress? = null,
    val report: TranscodeReport? = null,
    val errorMessage: String? = null
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SafeReEncoderScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SafeReEncoderScreen() {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val transcoder = remember { SafeVideoTranscoder(context.applicationContext) }
    val prefs = remember {
        context.getSharedPreferences("safe_reencoder_prefs", Context.MODE_PRIVATE)
    }

    var customTreeUri by remember {
        mutableStateOf(
            prefs.getString("output_tree_uri", null)?.let { runCatching { Uri.parse(it) }.getOrNull() }
        )
    }
    var customFolderLabel by remember {
        mutableStateOf(prefs.getString("output_folder_label", "기본 폴더 (Movies/SafeReEncoder)") ?: "기본 폴더 (Movies/SafeReEncoder)")
    }
    var hasPromptedOutputFolder by remember {
        mutableStateOf(prefs.getBoolean("has_prompted_output_folder", false))
    }
    var showFirstRunFolderDialog by remember { mutableStateOf(false) }
    var startBatchAfterFolderPick by remember { mutableStateOf(false) }

    val queue = remember { mutableStateListOf<QueueItem>() }
    var selectedMode by remember { mutableStateOf(ProcessingMode.LOSSLESS_REMUX) }
    var selectedCodec by remember { mutableStateOf(OutputVideoCodec.H264) }
    var selectedQuality by remember { mutableStateOf(QualityPreset.ULTRA_PRESERVE) }

    var isInspecting by remember { mutableStateOf(false) }
    var isBatchRunning by remember { mutableStateOf(false) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var batchSummaryText by remember { mutableStateOf<String?>(null) }

    DisposableEffect(isBatchRunning) {
        if (isBatchRunning) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeJob?.cancel()
            transcoder.cancel()
        }
    }

    fun launchSequentialBatch() {
        if (isBatchRunning) return
        isBatchRunning = true
        batchSummaryText = null
        activeJob = scope.launch {
            var doneCount = 0
            var failCount = 0
            val targetIndices = queue.indices.filter { idx ->
                val st = queue[idx].status
                st == QueueItemStatus.PENDING ||
                    st == QueueItemStatus.FAILED ||
                    st == QueueItemStatus.CANCELLED
            }

            for (idx in targetIndices) {
                if (!isBatchRunning) break
                val current = queue[idx]
                val est = FileHeaderInspector.estimateOutput(
                    inspection = current.inspection,
                    processingMode = selectedMode,
                    codec = selectedCodec,
                    preset = selectedQuality
                )

                queue[idx] = current.copy(
                    status = QueueItemStatus.ENCODING,
                    progress = TranscodeProgress(0, 0L, "준비 중..."),
                    errorMessage = null
                )

                val outcome = transcoder.processFile(
                    inputUri = current.uri,
                    sourceName = current.inspection.fileName,
                    metadata = current.inspection.metadata,
                    processingMode = selectedMode,
                    codec = selectedCodec,
                    targetBitrateBps = est.targetVideoBitrateBps,
                    outputTreeUri = customTreeUri,
                    outputFolderLabel = customFolderLabel,
                    onProgress = { p ->
                        if (idx < queue.size) {
                            queue[idx] = queue[idx].copy(progress = p)
                        }
                    }
                )

                if (idx < queue.size) {
                    when (outcome) {
                        is TranscodeOutcome.Success -> {
                            doneCount++
                            queue[idx] = queue[idx].copy(
                                status = QueueItemStatus.DONE,
                                progress = null,
                                report = outcome.report
                            )
                        }
                        is TranscodeOutcome.Failure -> {
                            failCount++
                            queue[idx] = queue[idx].copy(
                                status = QueueItemStatus.FAILED,
                                progress = null,
                                errorMessage = outcome.reason
                            )
                        }
                        is TranscodeOutcome.Cancelled -> {
                            queue[idx] = queue[idx].copy(
                                status = QueueItemStatus.CANCELLED,
                                progress = null
                            )
                            break
                        }
                    }
                }
            }

            isBatchRunning = false
            batchSummaryText = "순차 작업 종료 · 성공 ${doneCount}건 / 실패 ${failCount}건"
        }
    }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        hasPromptedOutputFolder = true
        prefs.edit().putBoolean("has_prompted_output_folder", true).apply()

        if (treeUri != null) {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(treeUri, flags)
            }
            val label = formatTreeUriDisplayName(treeUri)
            customTreeUri = treeUri
            customFolderLabel = label
            prefs.edit()
                .putString("output_tree_uri", treeUri.toString())
                .putString("output_folder_label", label)
                .apply()
        }

        if (startBatchAfterFolderPick) {
            startBatchAfterFolderPick = false
            launchSequentialBatch()
        }
    }

    val multiFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            isInspecting = true
            batchSummaryText = null
            scope.launch {
                val existingUris = queue.map { it.uri }.toSet()
                val newUris = uris.filter { it !in existingUris }
                val inspectedItems = withContext(Dispatchers.IO) {
                    newUris.map { uri ->
                        val info = FileHeaderInspector.inspect(context, uri)
                        QueueItem(uri = uri, inspection = info)
                    }
                }
                queue.addAll(inspectedItems)
                isInspecting = false
            }
        }
    }

    val estimatesByUri = remember(queue.toList(), selectedMode, selectedCodec, selectedQuality) {
        queue.associate { item ->
            item.uri to FileHeaderInspector.estimateOutput(
                inspection = item.inspection,
                processingMode = selectedMode,
                codec = selectedCodec,
                preset = selectedQuality
            )
        }
    }

    val eligibleItems = queue.filter {
        it.status == QueueItemStatus.PENDING ||
            it.status == QueueItemStatus.FAILED ||
            it.status == QueueItemStatus.CANCELLED
    }

    // 최초 인코딩 실행 시 저장 폴더 선택 안내 다이얼로그
    if (showFirstRunFolderDialog) {
        AlertDialog(
            onDismissRequest = { showFirstRunFolderDialog = false },
            title = { Text("저장 위치 선택") },
            text = {
                Text("완료된 동영상을 저장할 폴더를 지정할 수 있습니다. 지금 원하는 폴더를 선택하시겠습니까?")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showFirstRunFolderDialog = false
                        startBatchAfterFolderPick = true
                        folderPicker.launch(customTreeUri)
                    }
                ) {
                    Text("폴더 선택하기")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showFirstRunFolderDialog = false
                        hasPromptedOutputFolder = true
                        prefs.edit().putBoolean("has_prompted_output_folder", true).apply()
                        launchSequentialBatch()
                    }
                ) {
                    Text("기본 폴더에 바로 저장")
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("SafeReEncoder v3 (무손실 리먹싱 지원)") }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. 다중 파일 추가 / 목록 비우기 버튼
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = { multiFilePicker.launch(arrayOf("*/*")) },
                    enabled = !isBatchRunning && !isInspecting,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (queue.isEmpty()) "동영상 파일 선택 (다중 가능)" else "+ 동영상 추가")
                }

                if (queue.isNotEmpty()) {
                    OutlinedButton(
                        onClick = {
                            queue.clear()
                            batchSummaryText = null
                        },
                        enabled = !isBatchRunning && !isInspecting
                    ) {
                        Text("전체 비우기")
                    }
                }
            }

            if (isInspecting) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("선택한 파일의 헤더, 해상도, 프레임 수를 안전하게 분석 중...")
                }
            }

            // 2. 저장 위치 설정 카드
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("출력 저장 위치", fontWeight = FontWeight.Bold)
                        Text(
                            text = customFolderLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            startBatchAfterFolderPick = false
                            folderPicker.launch(customTreeUri)
                        },
                        enabled = !isBatchRunning
                    ) {
                        Text("위치 변경")
                    }
                }
            }

            // 3. 처리 방식 및 인코딩 설정 카드
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("처리 방식 선택", fontWeight = FontWeight.Bold)
                    ProcessingMode.entries.forEach { mode ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            RadioButton(
                                selected = selectedMode == mode,
                                onClick = { if (!isBatchRunning) selectedMode = mode }
                            )
                            Column {
                                Text(mode.label, fontWeight = FontWeight.Medium)
                                Text(
                                    text = mode.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    if (selectedMode == ProcessingMode.REENCODE) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                        Text("출력 코덱", fontWeight = FontWeight.Bold)
                        OutputVideoCodec.entries.forEach { codec ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                RadioButton(
                                    selected = selectedCodec == codec,
                                    onClick = { if (!isBatchRunning) selectedCodec = codec }
                                )
                                Text(codec.label)
                            }
                        }

                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                        Text("화질 프리셋", fontWeight = FontWeight.Bold)
                        QualityPreset.entries.forEach { preset ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                RadioButton(
                                    selected = selectedQuality == preset,
                                    onClick = { if (!isBatchRunning) selectedQuality = preset }
                                )
                                Column {
                                    Text(preset.label, fontWeight = FontWeight.Medium)
                                    Text(
                                        text = preset.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4. 전체 대기열 용량 비교 요약 카드
            val validForTotal = queue.filter { it.status != QueueItemStatus.BLOCKED }
            if (validForTotal.isNotEmpty()) {
                val totalOriginalBytes = validForTotal.sumOf {
                    it.inspection.fileSizeBytes.coerceAtLeast(0L)
                }
                val estimatedEntries = validForTotal.mapNotNull { estimatesByUri[it.uri]?.estimatedBytes }
                val allEstimated = estimatedEntries.size == validForTotal.size && totalOriginalBytes > 0L

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "대기열 전체 용량 예측 (${validForTotal.size}개 항목)",
                            fontWeight = FontWeight.Bold
                        )
                        if (selectedMode == ProcessingMode.LOSSLESS_REMUX) {
                            Text("원본 합계 ${formatBytes(totalOriginalBytes)} → 무손실 재조립 (화질 손실 0% · 용량 동일)")
                        } else if (allEstimated) {
                            val totalEstimatedBytes = estimatedEntries.sum()
                            val totalDiff = ((totalEstimatedBytes - totalOriginalBytes).toDouble() / totalOriginalBytes) * 100.0
                            val sign = if (totalDiff >= 0) "+" else ""
                            Text(
                                text = "원본 합계 ${formatBytes(totalOriginalBytes)} → 예상 합계 ${formatBytes(totalEstimatedBytes)} ($sign${"%.1f".format(totalDiff)}%)"
                            )
                        } else {
                            Text("원본 합계: ${formatBytes(totalOriginalBytes)}")
                        }
                    }
                }
            }

            // 5. 순차 작업 실행 / 중단 버튼
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = {
                        if (!hasPromptedOutputFolder && customTreeUri == null) {
                            showFirstRunFolderDialog = true
                        } else {
                            launchSequentialBatch()
                        }
                    },
                    enabled = !isBatchRunning && !isInspecting && eligibleItems.isNotEmpty(),
                    modifier = Modifier.weight(1f)
                ) {
                    val label = if (isBatchRunning) {
                        val doneOrFailed = queue.count {
                            it.status == QueueItemStatus.DONE || it.status == QueueItemStatus.FAILED
                        }
                        val total = queue.count { it.status != QueueItemStatus.BLOCKED }
                        "순차 작업 진행 중 ($doneOrFailed / $total)"
                    } else if (selectedMode == ProcessingMode.LOSSLESS_REMUX) {
                        "무손실 리먹싱 시작 (${eligibleItems.size}개)"
                    } else {
                        "순차 재인코딩 시작 (${eligibleItems.size}개)"
                    }
                    Text(label)
                }

                if (isBatchRunning) {
                    OutlinedButton(
                        onClick = {
                            isBatchRunning = false
                            transcoder.cancel()
                            activeJob?.cancel()
                        }
                    ) {
                        Text("중단")
                    }
                }
            }

            batchSummaryText?.let { summary ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(summary, fontWeight = FontWeight.Bold)
                        Text(
                            text = "저장 위치: $customFolderLabel · 원본 파일은 휴지통까지 삭제한 뒤 결과 파일만 재생하세요.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            // 6. 대기열 파일별 상세 카드
            if (queue.isEmpty()) {
                Text(
                    text = "아직 추가된 파일이 없습니다. 위 버튼을 눌러 처리할 동영상을 1개 이상 선택해 주세요.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                queue.forEachIndexed { index, item ->
                    val estimate = estimatesByUri[item.uri]
                    QueueItemCard(
                        index = index,
                        item = item,
                        estimate = estimate,
                        canRemove = !isBatchRunning,
                        onRemove = { queue.removeAt(index) }
                    )
                }
            }
        }
    }
}

@Composable
private fun QueueItemCard(
    index: Int,
    item: QueueItem,
    estimate: SizeEstimate?,
    canRemove: Boolean,
    onRemove: () -> Unit
) {
    val info = item.inspection
    val meta = info.metadata

    val cardColor = when (item.status) {
        QueueItemStatus.BLOCKED, QueueItemStatus.FAILED -> MaterialTheme.colorScheme.errorContainer
        QueueItemStatus.DONE -> MaterialTheme.colorScheme.primaryContainer
        QueueItemStatus.ENCODING -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }

    val statusText = when (item.status) {
        QueueItemStatus.PENDING -> "대기 중"
        QueueItemStatus.BLOCKED -> "위험 파일 차단됨"
        QueueItemStatus.ENCODING -> "처리 중"
        QueueItemStatus.DONE -> "완료"
        QueueItemStatus.FAILED -> "실패"
        QueueItemStatus.CANCELLED -> "중단됨"
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = cardColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "${index + 1}. ${info.fileName}",
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "[$statusText]",
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.labelMedium
                )
                if (canRemove) {
                    TextButton(onClick = onRemove) {
                        Text("삭제")
                    }
                }
            }

            val resText = if (meta.width > 0 && meta.height > 0) "${meta.width}x${meta.height}" else "해상도 미확인"
            val fpsText = if (meta.fps > 0.0) "${"%.2f".format(Locale.US, meta.fps)} fps" else "FPS 미확인"
            val durText = if (meta.durationMs > 0L) formatDuration(meta.durationMs) else "길이 미확인"
            Text(
                text = "${info.detectedFormat} · $resText · $fpsText · $durText",
                style = MaterialTheme.typography.bodySmall
            )

            Text(
                text = "HEX: ${info.hexPreview}",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall
            )

            info.warningMessage?.let { warn ->
                Text(
                    text = warn,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // 예상 용량 비교 표시
            if (item.status != QueueItemStatus.BLOCKED && estimate != null) {
                val origStr = formatBytes(info.fileSizeBytes)
                val estStr = estimate.estimatedBytes?.let { formatBytes(it) } ?: "계산 불가"

                Text(
                    text = "원본 $origStr → 예상 $estStr",
                    fontWeight = FontWeight.Medium,
                    style = MaterialTheme.typography.bodySmall
                )

                val badgeColor = when (estimate.badge) {
                    EstimateBadge.LOSSLESS, EstimateBadge.OPTIMAL -> MaterialTheme.colorScheme.primary
                    EstimateBadge.BLOAT_WARNING -> MaterialTheme.colorScheme.error
                    EstimateBadge.QUALITY_LOSS_WARNING -> MaterialTheme.colorScheme.tertiary
                    EstimateBadge.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = estimate.summaryText,
                    color = badgeColor,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // 진행 중 상태 표시
            if (item.status == QueueItemStatus.ENCODING) {
                val p = item.progress
                Spacer(Modifier.height(4.dp))
                if (p?.percent != null) {
                    LinearProgressIndicator(
                        progress = { p.percent / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "${p.stageNote} · ${p.percent}% (${formatElapsed(p.elapsedSec)} 경과)",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = "${p?.stageNote ?: "처리 중..."} (${formatElapsed(p?.elapsedSec ?: 0L)} 경과)",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // 완료 리포트 (실제 출력 해상도, 프레임 수, 용량 변화 표시)
            item.report?.let { res ->
                val actualDiffText = if (info.fileSizeBytes > 0L) {
                    val diff = ((res.outputSizeBytes - info.fileSizeBytes).toDouble() / info.fileSizeBytes) * 100.0
                    val sign = if (diff >= 0) "+" else ""
                    " ($sign${"%.1f".format(diff)}%)"
                } else {
                    ""
                }
                val outResText = if (res.actualWidth > 0 && res.actualHeight > 0) {
                    "${res.actualWidth}x${res.actualHeight}"
                } else {
                    "해상도 미확인"
                }
                val outFpsText = if (res.actualFps > 0.0) {
                    "${"%.2f".format(Locale.US, res.actualFps)} fps"
                } else {
                    "FPS 미확인"
                }

                Spacer(Modifier.height(4.dp))
                HorizontalDivider()
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "처리 방식: ${res.modeBadge}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "출력 영상 스펙: $outResText · $outFpsText",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "출력 용량: ${formatBytes(res.outputSizeBytes)}$actualDiffText",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "저장 위치: ${res.savedDisplayName}",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // 오류 상세 표시
            item.errorMessage?.let { err ->
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "오류: $err",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

private fun formatTreeUriDisplayName(treeUri: Uri): String {
    return runCatching {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val parts = docId.split(":", limit = 2)
        if (parts.size == 2) {
            val root = if (parts[0].equals("primary", ignoreCase = true)) "내장 메모리" else parts[0]
            if (parts[1].isBlank()) root else "$root/${parts[1]}"
        } else {
            docId
        }
    }.getOrElse { treeUri.lastPathSegment ?: "사용자 지정 폴더" }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "알 수 없음"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) String.format(Locale.US, "%.2f MB", mb)
    else String.format(Locale.US, "%.1f KB", bytes / 1024.0)
}

private fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}

private fun formatElapsed(sec: Long): String {
    val m = sec / 60L
    val s = sec % 60L
    return String.format(Locale.US, "%02d:%02d", m, s)
}
