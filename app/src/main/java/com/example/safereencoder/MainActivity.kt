package com.example.safereencoder

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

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
    val scope = rememberCoroutineScope()
    val transcoder = remember { SafeVideoTranscoder(context.applicationContext) }

    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var inspection by remember { mutableStateOf<HeaderInspectionResult?>(null) }
    var selectedCodec by remember { mutableStateOf(OutputVideoCodec.H264) }
    var selectedQuality by remember { mutableStateOf(QualityPreset.HIGH) }

    var isEncoding by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var report by remember { mutableStateOf<TranscodeReport?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose { transcoder.cancel() }
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            selectedUri = uri
            report = null
            errorMessage = null
            progress = 0
            scope.launch {
                inspection = withContext(Dispatchers.IO) {
                    FileHeaderInspector.inspect(context, uri)
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("SafeReEncoder (오프라인 정화 인코더)") }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. 파일 선택 버튼
            Button(
                onClick = { filePicker.launch(arrayOf("*/*")) },
                enabled = !isEncoding,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("의심 동영상 파일 선택 (미리보기 없음)")
            }

            // 2. 헤더 검사 결과 카드
            inspection?.let { info ->
                val containerColor = when (info.riskLevel) {
                    HeaderRiskLevel.SAFE_VIDEO -> MaterialTheme.colorScheme.secondaryContainer
                    HeaderRiskLevel.UNKNOWN -> MaterialTheme.colorScheme.tertiaryContainer
                    HeaderRiskLevel.DANGEROUS_EXECUTABLE -> MaterialTheme.colorScheme.errorContainer
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = containerColor),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("파일 헤더 검사 결과", fontWeight = FontWeight.Bold)
                        Text("파일명: ${info.fileName}")
                        Text("용량: ${formatBytes(info.fileSizeBytes)}")
                        Text("실제 형식: ${info.detectedFormat}")
                        Text(
                            text = "HEX: ${info.hexPreview}",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall
                        )
                        info.warningMessage?.let { warn ->
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = warn,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            // 3. 인코딩 옵션 (코덱 & 비트레이트)
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("출력 코덱 (강제 재인코딩 고정)", fontWeight = FontWeight.Bold)
                    OutputVideoCodec.entries.forEach { codec ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            RadioButton(
                                selected = selectedCodec == codec,
                                onClick = { if (!isEncoding) selectedCodec = codec }
                            )
                            Text(
                                text = codec.label,
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                    Text("화질 프리셋 (원본 해상도·프레임 유지)", fontWeight = FontWeight.Bold)
                    QualityPreset.entries.forEach { preset ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            RadioButton(
                                selected = selectedQuality == preset,
                                onClick = { if (!isEncoding) selectedQuality = preset }
                            )
                            Text(
                                text = preset.label,
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                    }
                }
            }

            // 4. 변환 실행 / 취소 버튼
            val canStart = selectedUri != null &&
                !isEncoding &&
                inspection?.riskLevel != HeaderRiskLevel.DANGEROUS_EXECUTABLE

            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = {
                        val uri = selectedUri ?: return@Button
                        isEncoding = true
                        progress = 0
                        report = null
                        errorMessage = null

                        transcoder.start(
                            inputUri = uri,
                            codec = selectedCodec,
                            quality = selectedQuality,
                            scope = scope,
                            onProgress = { progress = it },
                            onSuccess = { result ->
                                isEncoding = false
                                report = result
                            },
                            onError = { err ->
                                isEncoding = false
                                errorMessage = err
                            }
                        )
                    },
                    enabled = canStart,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("완전 재인코딩 시작")
                }

                if (isEncoding) {
                    OutlinedButton(
                        onClick = {
                            transcoder.cancel()
                            isEncoding = false
                        }
                    ) {
                        Text("취소")
                    }
                }
            }

            // 5. 진행률 표시
            if (isEncoding) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("재인코딩 진행 중: $progress%")
                }
            }

            // 6. 오류 메시지
            errorMessage?.let { err ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = err,
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }

            // 7. 완료 리포트
            report?.let { res ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("정화 및 재인코딩 완료", fontWeight = FontWeight.Bold)
                        Text("저장 위치: ${res.savedDisplayName}")
                        Text("변환 용량: ${formatBytes(res.outputSizeBytes)}")
                        Text("비디오 인코더: ${res.videoEncoderName}")
                        Text("오디오 인코더: ${res.audioEncoderName}")
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "이제 다운로드 폴더에 있는 원본 파일을 휴지통까지 완전히 삭제한 뒤, 변환된 파일만 재생하세요.",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "알 수 없음"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) String.format(Locale.US, "%.2f MB", mb)
    else String.format(Locale.US, "%.1f KB", bytes / 1024.0)
}
