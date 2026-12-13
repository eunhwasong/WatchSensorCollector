# WatchSensorCollector

Galaxy Watch에서 센서 데이터를 10분 단위 CSV로 수집하고 Firebase Storage와
Cloud Firestore에 백업하는 Wear OS 앱입니다.

수집 가능한 센서는 워치가 지원하는 범위에서 다음과 같습니다.

- Accelerometer
- Heart rate와 IBI
- PPG (green, red, infrared)
- Skin temperature
- EDA

## 개발 환경

- Android Studio (Android Gradle Plugin 9.2.1을 지원하는 버전)
- JDK 21 (Gradle 실행용)
- Android SDK Platform 36.1
- 인터넷 연결 (Gradle 의존성 다운로드와 Firebase 업로드)
- Wear OS API 30 이상의 호환 Samsung Galaxy Watch 실기기

프로젝트는 Gradle 9.4.1 wrapper를 사용합니다. 센서 수집은 호환 Galaxy Watch
실기기에서 실행하세요.

## 1. 프로젝트 받기

```bash
git clone https://github.com/eunhwasong/WatchSensorCollector.git
cd WatchSensorCollector
```

1. [Samsung Developer의 SDK 다운로드 페이지](https://developer.samsung.com/health/sensor/process.html#sdk-download)에서 **Samsung Health Sensor SDK v1.4.1**을 내려받아 압축을 풉니다.
2. 저장소에 `app/libs/` 폴더를 만들고, 압축에서 꺼낸 `samsung-health-sensor-api-1.4.1.aar`를 그 폴더에 복사합니다. 이 파일은 Git에서 제외됩니다.
3. 아래 Firebase 연결 절차에 따라 `app/google-services.json`을 준비한 뒤 Android Studio에서 저장소 루트를 열고 Gradle sync를 실행합니다.

Android SDK 또는 JDK가 없다는 메시지가 나오면 SDK Manager에서 Android API 36.1을
설치하고 Gradle JDK를 21로 지정하세요. Android Studio가 PC의 SDK 경로에 맞춰
`local.properties`를 생성합니다.

명령줄에서 빌드가 되는지 먼저 확인할 수도 있습니다.

Windows:

```powershell
.\gradlew.bat assembleDebug
```

macOS/Linux:

```bash
./gradlew assembleDebug
```

## 2. Firebase 연결

`app/google-services.json`은 보안과 환경 분리를 위해 Git에서 제외되어 있습니다.
새 PC에서는 기존 Firebase 프로젝트의 설정 파일을 다시 받아야 합니다.

1. [Firebase Console](https://console.firebase.google.com/)에서 이 앱이 사용하는
   프로젝트를 엽니다.
2. Project settings > Your apps에서 Android 앱을 선택합니다. 등록된 package name은
   `com.example.watchsensorcollector`입니다.
3. `google-services.json`을 내려받아 `app/google-services.json`에 둡니다.
4. Authentication > Sign-in method에서 Anonymous 로그인을 활성화합니다.
5. Cloud Firestore와 Cloud Storage를 생성합니다.
6. [Firebase 규칙 안내](firebase-rules.md)에 따라 워치의 Firebase Auth UID를
   해당 참가자에 등록하고 Firestore 및 Storage 규칙을 적용합니다. 기존 프로젝트를
   여러 앱이 공유한다면 기존 규칙에 워치 설정을 병합하세요.

다른 Firebase 프로젝트를 사용한다면 동일한 package name으로 Android 앱을 새로
등록하고 위 설정을 모두 적용하세요. `google-services.json`은 공개 저장소에
커밋하지 마세요.

## 3. Galaxy Watch 연결

1. 워치의 설정에서 개발자 옵션을 활성화합니다.
2. 개발자 옵션에서 ADB debugging과 Wireless debugging을 켭니다.
3. PC와 워치를 같은 네트워크에 연결합니다.
4. Android Studio의 Device Manager에서 Pair using Wi-Fi를 선택해 워치를
   페어링합니다.
5. 실행 대상에서 연결된 워치를 선택하고 `app` 구성을 실행합니다.

기기와 Wear OS 버전에 따라 메뉴 이름은 조금 다를 수 있습니다. 워치가 Android
Studio에 나타나지 않으면 Wireless debugging 화면의 새 pairing code로 다시
연결하세요.

명령줄 설치가 필요하면 워치가 `adb devices`에 표시되는 상태에서 다음을 실행합니다.

Windows:

```powershell
.\gradlew.bat installDebug
```

macOS/Linux:

```bash
./gradlew installDebug
```

## 4. 최초 실행과 권한 설정

앱을 처음 실행한 뒤 화면의 버튼을 순서대로 진행합니다.

1. `기본 권한 요청`: 신체 센서, 활동 인식, Samsung 추가 건강 데이터, 알림 권한을
   허용합니다.
2. `백그라운드 센서 권한 요청`: 앱 권한 설정에서 백그라운드 건강 데이터 접근을
   허용합니다.
3. `알람 권한 설정 열기`: 정확한 알람 예약을 허용합니다.
4. `10분 테스트`: 참가자 ID를 입력하고 센서 수집과 Firebase 업로드를 확인합니다.
5. `실험 시작`: 참가자 ID와 시작일/종료일을 입력해 정기 수집을 예약합니다.

권한 버튼 앞의 표시가 모두 완료 상태인지 확인하세요. 숫자 참가자 ID는 저장 시
`P` 접두사와 두 자리 이상 형식으로 정규화됩니다. 예를 들어 `1`은 `P01`이 됩니다.

정기 수집은 선택한 기간의 평일 09:00, 11:00, 13:00, 15:00, 17:00, 19:00에
각 10분씩 실행됩니다. 워치의 시간대와 날짜가 정확해야 합니다.

## 5. 업로드 확인

10분 테스트가 끝난 뒤 Firebase Console에서 다음 위치를 확인합니다.

- Storage: `backups/{participantId}/WatchSensorCollector/*.csv`
- Firestore 파일 메타데이터:
  `users/{participantId}/watch_uploads/{fileName}`
- Firestore 일별 요약: `users/{participantId}/watch_daily/{date}`
- Authentication: 익명 사용자가 생성되어 있어야 합니다.

완료된 CSV는 업로드 전까지 워치 앱의 내부 저장소 `files/epochs/`에 보관됩니다.
네트워크가 끊기면 파일을 유지하고 연결이 복구된 뒤 재업로드를 시도합니다. 앱 데이터
삭제 또는 앱 제거 시 아직 업로드되지 않은 내부 파일도 함께 삭제될 수 있습니다.

## 문제 해결

### `google-services.json` 관련 빌드 오류

파일 경로가 정확히 `app/google-services.json`인지, Firebase에 등록한 package name이
`com.example.watchsensorcollector`인지 확인합니다.

### Gradle 또는 Java 버전 오류

Android Studio의 Settings > Build, Execution, Deployment > Build Tools > Gradle에서
Gradle JDK를 21로 설정한 뒤 다시 sync합니다.

### 센서가 unsupported로 기록됨

Samsung Health Sensor SDK의 해당 tracker를 지원하는 Galaxy Watch 실기기인지
확인합니다. 워치 모델에 없는 센서는 건너뛰고 지원되는 센서만 수집합니다.

### 예약 수집이 시작되지 않음

앱 화면에서 백그라운드 센서 권한과 정확한 알람 권한이 완료 상태인지 확인하고,
워치의 배터리 절약 설정이 앱의 백그라운드 실행을 제한하지 않는지 확인합니다.

### Firebase 업로드 실패

워치의 네트워크 연결, Anonymous Authentication 활성화 여부, Firestore/Storage 생성
여부, 그리고 [firebase-rules.md](firebase-rules.md) 규칙 적용 여부를 확인합니다.

건강 데이터가 포함되는 프로젝트이므로 운영 Firebase 프로젝트와 Console 접근
권한은 승인된 연구 담당자에게만 제공하세요.
