# Career Fit · OpenDART 수집 배치

법인과 접수 기간을 기준으로 공시 목록을 조회하고 원문 ZIP을 검증·저장하는 Spring Batch 작업이다. 상시 모드에서 MySQL에 수집 결과를 등록하면 [공통 마스터](https://github.com/DeveloperAspiring/career-fit-master)가 이를 감지해 1차와 2차 정제를 순서대로 배정한다.

## 상시 수집과 마스터 자동 배정

Windows PowerShell과 JDK 21을 사용한다. 마스터 PC에서 전용 MySQL 8.0과 원문 디렉터리를 공유하는 두 프로세스를 실행한다. OpenDART HTTPS는 수집기에서만 호출한다. 슬레이브는 TLS로 마스터에 접속한다. 수집용 HTTP 서버나 슬레이브의 DB 계정은 필요 없다.

1. [마스터 README의 설치 및 자동 배정 절](https://github.com/DeveloperAspiring/career-fit-master#readme)에 따라 전용 스키마, 실제로 승인된 두 단계의 활성 규칙, 마스터와 두 슬레이브를 준비한다. 수집기가 DB나 규칙을 생성하지 않는다.
2. 마스터 PC의 **별도 PowerShell**에서 이 저장소를 빌드한다. 예시는 두 저장소와 데이터 폴더가 같은 상위 폴더에 있는 경우다. 기존 복제본은 저장소 루트에서 `git pull --ff-only` 후 빌드부터 진행한다.

```powershell
git clone https://github.com/DeveloperAspiring/career-fit-batch-api.git
Set-Location career-fit-batch-api
.\mvnw.cmd -B -ntp clean verify
if ($LASTEXITCODE -ne 0) { throw "빌드 실패" }
```

3. 같은 창에서 아래 설정을 입력한다. 수집기는 `dart_collection_batch`, `dart_collection_item`, `dart_report`, `dart_document_version` 네 테이블에 대한 SELECT·INSERT·UPDATE 권한과 전용 폴더 쓰기 권한을 사용한다. 마스터에 지정한 `DART_WATCH_STORAGE`와 아래 `DART_STORAGE`가 같은 경로인지 확인한다. **예시는 NAVER 정기공시 한 법인**이다. 첫 조회 시작일을 비우면 한국 시간 어제부터 조회한다.

```powershell
$env:DART_COLLECTION_MODE = "opendart"
$env:DART_CORP_CODE = "00266961"
$env:DART_TYPE = "A"
$env:DART_POLL_SECONDS = "1800"
$env:DART_CALL_BUDGET = "100"
$env:DART_STORAGE = [IO.Path]::GetFullPath((Join-Path $PWD "..\dart-storage"))
New-Item -ItemType Directory -Force -Path $env:DART_STORAGE | Out-Null
$env:DART_DB_NAME = Read-Host "마스터와 같은 MySQL DB 이름"
$env:DART_DB_PORT = "3306"
$env:DART_DB_USER = Read-Host "수집기 MySQL 계정"
foreach ($k in @("DART_FROM","DART_TO","DART_RUN_ID","DART_VERIFIED_LINKS","DART_WATCH_FROM","DART_RIGHTS_REF","DART_RIGHTS_UNTIL")) {
    Remove-Item "Env:$k" -ErrorAction SilentlyContinue
}
$from = Read-Host "첫 접수 시작일 YYYY-MM-DD, 기본값은 Enter"
if ($from) { $env:DART_WATCH_FROM = $from }
$ref = Read-Host "두 단계 정제 승인 근거 ID, 승인 전에는 Enter"
if ($ref) {
    $env:DART_RIGHTS_REF = $ref
    $env:DART_RIGHTS_UNTIL = Read-Host "승인 만료 UTC (YYYY-MM-DDTHH:mm:ssZ)"
}
try {
    $env:DART_DB_PASSWORD = [Net.NetworkCredential]::new("", (Read-Host "MySQL 암호" -AsSecureString)).Password
    $env:DART_API_KEY = [Net.NetworkCredential]::new("", (Read-Host "OpenDART 키" -AsSecureString)).Password
    java -jar api-collector/target/api-collector-0.1.0-SNAPSHOT.jar --watch
} finally {
    Remove-Item Env:DART_API_KEY,Env:DART_DB_PASSWORD -ErrorAction SilentlyContinue
}
```

`WATCH START` 직후 첫 수집이 시작된다. `WATCH REGISTERED ... state=COMPLETE items=...`는 DB 커밋 완료, `WATCH WAIT`는 다음 조회 대기다. 0건도 정상이다. 신규 유효 원문은 마스터에서 `WATCH PRIMARY READY` → `PRIMARY CP4 ADOPTED` → `SECONDARY READY` → `SECONDARY CP4 ADOPTED` 순서로 확인한다. `enqueue` 명령은 생략한다. 수집기와 마스터의 실행 순서는 자유롭다.

### 운영 기준

- 한 프로세스가 한 법인의 정기공시(`A`)를 조회한다. 사업·반기·분기보고서와 유효한 6자리 종목코드가 자동 정제 대상이다. 정정·철회·메타데이터 충돌은 자동 정제에서 제외한다. 철회·정정 표시는 관찰한 접수번호에만 적용된다. 과거 전체 공시와 미확인 정정 관계는 별도 대조가 필요하다.
- `DART_POLL_SECONDS`는 작업 종료 후 지연 시간으로 60~86400초, 기본 1800초다. `DART_CALL_BUDGET`은 회차당 4~1000회, 기본 100회다. 목록을 두 번 확인하며 겹치는 날짜의 ZIP도 변경 여부를 확인하기 위해 다시 받을 수 있다. 여러 법인은 각자 별도 프로세스에서 실행하고 키의 전체 호출량을 관리한다.
- `DART_WATCH_FROM`은 시작일 하한이다. 마지막 성공일 전날부터 오늘까지 최대 30일씩 따라잡는다. 수집 실패 시 성공일을 전진시키지 않고 지연을 늘린다. 같은 법인은 파일 잠금과 MySQL 잠금으로 동시에 실행되지 않는다. 실행 중단은 Ctrl+C, 재시작은 동일한 DB·저장 경로·설정으로 명령을 다시 실행한다. PC 재부팅 시 자동 시작은 별도 서비스 관리자가 필요하다.
- 두 단계에 대한 실제 승인 근거와 만료 시각이 모두 있을 때만 **새 버전**에 정제 권한을 기록한다. 근거 ID는 영문·숫자·점·밑줄·하이픈 1~128자다. 승인 미지정 또는 만료 시 `UNKNOWN`으로 보존한다. 기존 버전의 권한을 자동 갱신하지 않는다. 후속 승인은 관리자가 해당 버전의 권한·범위·증빙·시각·버전을 검토해 DB에 반영하면 마스터가 감지한다. 게시 권한은 부여하지 않는다.
- `watch\<법인>\state.json`은 미완료 회차 복구용이다. 커밋 성공 후 `watch\<법인>\<조회종료일>\<UUID>.json`과 해시별 ZIP을 보존한다. DB와 함께 백업한다. `WATCH RETRY`가 반복되면 상태 파일을 삭제하지 말고 DB 연결·디스크·원문 무결성을 점검한다. 같은 XML은 `REUSED`, 다른 XML은 새 버전으로 기록한다.
- 선택 검사로 두 저장소가 이웃 폴더에 있을 때 `python -B scripts/check-watch.py`를 실행한다. 신뢰하는 마스터 복제본의 `scripts/isolated-mysql.py`와 Windows 기본 경로의 MySQL 8.0을 사용해 전용 임시 인스턴스에서 재생·중복·변경·권한·철회 처리를 확인하고 종료한다. 실제 OpenDART 키가 필요 없다.

## 단건 모드 빠른 실행

Windows PowerShell, Git, JDK 21, Python 3.12를 사용한다. Maven Wrapper가 포함돼 있어 처음 빌드할 때 Maven Central에 연결할 수 있어야 한다. 새 PowerShell 세션에서 아래 명령을 실행한다.

```powershell
git clone https://github.com/DeveloperAspiring/career-fit-batch-api.git
Set-Location career-fit-batch-api
.\mvnw.cmd -B -ntp clean verify
Remove-Item Env:DART_COLLECTION_MODE -ErrorAction SilentlyContinue
java -jar api-collector/target/api-collector-0.1.0-SNAPSHOT.jar
python -B scripts/check-collector.py
```

빌드가 성공하고 JAR이 `code=CHECK_COMPLETED`를 출력하면 기동 확인이 끝난다. 마지막 명령은 합성 자료로 수집 JAR을 별도 프로세스에서 실행한다. `partial, resume, idempotent replay, new version passed`가 출력되면 부분 수집 실패·재개·중복 실행·원문 변경 검사가 통과한 것이다. 실제 API 키와 MySQL은 필요 없다.

## OpenDART로 수집하기

[환경변수와 재개 정책](api-collector/README.md)을 확인한다. `DART_COLLECTION_MODE=opendart`일 때만 실제 API를 호출한다. `DART_API_KEY`는 로컬 환경에서만 주입한다. `DART_CORP_CODE`는 종목코드가 아닌 8자리 고유번호다. `DART_FROM`과 `DART_TO`에는 접수일을 YYYY-MM-DD 형식으로 지정하고 `DART_STORAGE`는 쓰기 가능한 비공개 경로로 설정한다. 설정 후 위 JAR 명령만 실행한다.

결과는 저장소 경로 아래 `opendart/state.json`과 지문별 ZIP에 남는다. 단건 모드는 파일 기반이며 정제 작업을 자동으로 배정하지 않는다.
