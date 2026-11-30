# SafeReEncoder

안드로이드 오프라인 전용 저손실 동영상 재인코딩(CDR) 앱입니다.

- **무권한·완전 오프라인**: `INTERNET` 권한 없이 SAF로 선택한 파일만 처리합니다.
- **위장 파일 사전 차단**: 앞 16바이트(매직 바이트)를 검사해 `.exe`, `.apk`, `.elf`, 쉘 스크립트 위장 파일을 미리 차단합니다.
- **강제 재인코딩**: Media3 Transformer의 스트림 복사(Transmuxing)를 차단하고 모든 영상/음성 프레임을 처음부터 디코딩 후 재인코딩해 `Movies/SafeReEncoder`에 저장합니다.
