# PhoneRelay v7.0 (단일 스레드 epoll NIO / 무누수 Android APK)

원본 `phon_relay_main.py` (v7.0 Final) 아키텍처와 동작을 **Android 네이티브 Kotlin NIO (`Selector` = Linux `epoll`)** 단일 스레드 비동기 엔진으로 1:1 완전 포팅한 프로젝트입니다.

## 핵심 개선 및 원본 일치 항목
- **단일 스레드 비동기 `epoll` 엔진**: 기존 `Dispatchers.IO` 블로킹 스레드 풀 고갈(프리징/자동 정지) 완전 제거, `MAX_CONNECTIONS = 300`(1초 대기큐) + `BUFFER_SIZE = 64KB` + `BACKLOG = 512`.
- **TTL(60s) 다중 IP DNS 캐시 (최대 1000개)**: `network.getAllByName()`(LTE/5G 강제) + IPv4/IPv6 자동 폴백 + 전체 실패 시 캐시 무효화.
- **Half-Close(10s) & `abort()`(SO_LINGER=0 RST)**: 정상 EOF 시 잔여 응답만 최대 10초 대기, 오류·타임아웃(`HANDSHAKE=8s`, `CONNECT=10s`, `IDLE=180s`) 시 즉시 RST 회수.
- **익명성 & 프로토콜 완비**: 추적/홉 헤더 **18종** 전면 제거 + Plain HTTP `Connection: close` 강제 + 상대경로/`Host` 헤더 추출 + IPv6 리터럴 파싱 + SOCKS5 `idna`/`atyp 0x08`/포트 범위 검증.
- **커널 Keep-Alive 튜닝 & 무로그(Zero-Log)**: `TCP_NODELAY=1`, `SO_KEEPALIVE=1`, `TCP_KEEPIDLE=30`, `TCP_KEEPINTVL=10`, `TCP_KEEPCNT=3`.
- **자동 정지 방지**: Android 14+ `foregroundServiceType="specialUse"`, `SharedPreferences` 설정 영속화, `PARTIAL_WAKE_LOCK`, `onTaskRemoved()` 예외 방어, 배터리 최적화 상태 배지/설정 버튼.

## GUI 기능
- **실행 / 정지 버튼**: 명확한 분리 버튼 및 상태·가동시간(Uptime) 표시
- **현재 네트워크 상태**: 망 종류(5G/LTE/Wi-Fi), 통신사/인터페이스, 바인딩 상태, 추정 대역폭, 외부 공인 IP(탭하여 복사) 및 이전 IP 비교, 테더링 주소 원터치 복사
- **아이피 바꾸기**: DNS/세션 즉시 초기화 + 모바일 데이터 재연결(루팅: `svc data` 자동 OFF→3s→ON, ADB `WRITE_SECURE_SETTINGS`: 비행기 모드 자동 전환, 일반 앱: 모바일 데이터 설정 화면 자동 이동 + 재연결 시 새 IP 자동 감지)
- **현재 연결된 디바이스**: 프록시에 접속 중인 각 기기 IP, 활성/누적 세션, ↑/↓ 전송량, 마지막 활동 시간 실시간 표시
