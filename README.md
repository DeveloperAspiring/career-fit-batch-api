# Career Fit · OpenDART 수집 배치

전체 상장기업 또는 단일 법인을 대상으로 공시 목록을 조회하고 원문 ZIP을 검증·저장하는 Spring Batch 작업이다. 상시 모드에서 MySQL에 수집 결과를 등록하면 [공통 마스터](https://github.com/DeveloperAspiring/career-fit-master)가 이를 감지해 1차와 2차 정제를 순서대로 배정한다.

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

3. 같은 창에서 아래 설정을 입력한다. 수집기는 `dart_collection_batch`, `dart_collection_item`, `dart_report`, `dart_document_version` 네 테이블에 대한 SELECT·INSERT·UPDATE 권한과 전용 폴더 쓰기 권한을 사용한다. 마스터에 지정한 `DART_WATCH_STORAGE`와 아래 `DART_STORAGE`가 같은 경로인지 확인한다. 이 예시는 **유가증권·코스닥·코넥스 전체 정기공시**를 수집한다. 기존 단일 법인 수집기를 종료하고 마스터와 1차 슬레이브도 최신 버전으로 갱신한다. 첫 조회 시작일을 비우면 한국 시간 어제부터 조회한다.

```powershell
$env:DART_COLLECTION_MODE = "opendart"
$env:DART_UNIVERSE = "LISTED"
Remove-Item Env:DART_CORP_CODE -ErrorAction SilentlyContinue
$env:DART_DAILY_BUDGET = "10000"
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

`WATCH START` 직후 첫 수집이 시작된다. `LISTED REGISTERED ... documents=...`는 해당 회차 원문 처리 건수, `WATCH WAIT`는 다음 조회 대기다. 0건도 정상이다. 신규 유효 원문은 마스터에서 `WATCH PRIMARY READY` → `PRIMARY CP4 ADOPTED` → `SECONDARY READY` → `SECONDARY CP4 ADOPTED` 순서로 확인한다. `enqueue` 명령은 생략한다. 수집기와 마스터의 실행 순서는 자유롭다.

### 전체 상장기업 수집 동작

- `DART_UNIVERSE=LISTED`는 법인별 호출 없이 [OpenDART 공시검색](https://opendart.fss.or.kr/guide/detail.do?apiGrpCd=DS001&apiId=2019001)에서 한국 시간 기준 하루씩 정기공시(A)를 요청한다. 한 페이지는 최대 100건이다. 법인구분 Y(유가증권), K(코스닥), N(코넥스)을 포함하고 E(기타)는 제외한다. 상장기업 전수 명부를 적재하는 작업은 수행하지 않는다.
- 첫 실행은 `DART_WATCH_FROM`부터 시작하며 기본값은 어제다. 이후 `listed\cursor.json`에 저장된 날짜와 페이지에서 이어간다. 당일까지 따라잡으면 어제와 오늘을 다시 조회한다. 첫 조회 중 목록이 늘면 뒷페이지도 계속 확인한다. 두 조회 결과가 다르면 해당 날짜를 재검사한다. 두 번의 목록 확인이 끝나기 전에도 검증한 페이지의 접수번호는 보존한다. 이미 저장된 접수번호는 원문을 다시 요청하지 않는다. 동일 접수번호의 원문 교체 여부 등 과거 전수 대조는 별도 단일 법인 작업으로 수행한다.
- 신규 접수번호마다 `dart_collection_batch`와 `dart_collection_item`에 `RUNNING/PENDING`을 기록하고 회차 예산 안에서 원문을 받는다. 대기 건이 있으면 남은 호출량의 절반 이상을 다운로드에 배분한다. 성공하면 원문 지문·권한·현재 버전과 수집 완료 상태를 한 트랜잭션으로 확정한다. `.json.entry`는 복구용 목록 정보이며 `.json`과 ZIP은 마스터 검증에 사용한다. DB와 저장 경로를 함께 백업한다.
- 자동 배정은 영문 대문자·숫자 6자리 종목코드가 있는 유효한 사업·반기·분기보고서 원본에 적용한다. 이전 보고서 연결이 확인되지 않은 정정·철회 건은 보류한다. 새로 관찰한 철회·정정 표시와 메타데이터 충돌은 해당 접수번호의 상태에 반영한다. 권한이 없거나 만료된 원문은 자동 배정하지 않는다.
- `LISTED DISCOVER`는 새로 등록한 접수번호 수, `LISTED SCAN`은 확인을 마친 하루의 전체·상장사 공시 건수, `LISTED STORED`는 개별 원문 등록, `LISTED CALLS`는 회차 및 당일 사용량을 보여준다. 여러 공시가 한 법인에 속할 수 있다.

### 호출 예산과 재시작

- `DART_POLL_SECONDS`는 한 회차 종료 후 지연 시간으로 60~86400초, 기본 1800초다. `DART_CALL_BUDGET`은 회차당 4~1000회, 기본 100회다. `DART_DAILY_BUDGET`은 전체 상장사 모드의 한국 시간 일별 자체 상한으로 1~20000회, 기본 10000회다. [공식 안내](https://opendart.fss.or.kr/guide/detail.do?apiGrpCd=DS001&apiId=2019001)에 따르면 일반적인 제한은 20000건이나 개별 한도는 다를 수 있다. 같은 키의 다른 사용량까지 고려해 낮게 지정한다.
- 전체 모드는 DB와 저장소 잠금을 잡는다. **동일 키는 하나의 상시 수집기에만 설정한다.** `listed\budget.json`에 목록·원문·재시도별로 호출 직전에 횟수를 기록한다. 다른 저장 경로나 단건·단일 법인 모드와 API 키의 사용량을 합산하지 않는다. 이 파일과 커서 파일을 삭제하거나 저장 경로를 바꾸면 이전 회차를 이어갈 수 없다.
- 요청 전 최소 400ms를 기다린다. 일시 오류는 한 회차에서 최대 세 번 시도하며, 원문 일시 실패는 한 시간 뒤 재시도하고 세 차례의 실패 회차 후 `HELD`로 전환한다. 예산 소진은 실패 회차로 세지 않는다. OpenDART `020`은 다음 한국 시간 자정까지, HTTP 429는 한 시간 동안 호출을 중지한다. 대기 중에는 `LISTED PAUSED`를 남기고 해당 공시의 실패 횟수를 늘리지 않는다. 이후 수집 주기에 다시 확인한다.
- 종료는 Ctrl+C, 재시작은 동일한 설정으로 실행한다. PC 재부팅 후 자동 시작은 별도 서비스 관리자가 필요하다. `WATCH RETRY`가 반복되면 DB·디스크·API 인증 및 호출 제한을 확인한다.
- 기존 한 법인 모드는 `DART_UNIVERSE=SINGLE`과 `DART_CORP_CODE`(8자리)를 설정한다. 이 모드는 기존 날짜 구간 조회·원문 재확인·`watch\<법인>\state.json` 복구 방식을 사용한다. 전체 상장사 모드와 동시에 실행하지 않는다.

- 두 단계에 대한 실제 승인 근거와 만료 시각이 모두 있을 때만 **새 버전**에 정제 권한을 기록한다. 근거 ID는 영문·숫자·점·밑줄·하이픈 1~128자다. 승인 미지정 또는 만료 시 `UNKNOWN`으로 보존한다. 기존 버전의 권한을 자동 갱신하지 않는다. 후속 승인은 관리자가 해당 버전의 권한·범위·증빙·시각·버전을 검토해 DB에 반영하면 마스터가 감지한다. 게시 권한은 부여하지 않는다.

- 선택 검사로 두 저장소가 이웃 폴더에 있을 때 `python -B scripts/check-watch.py`를 실행한다. 신뢰하는 마스터 복제본의 `scripts/isolated-mysql.py`와 Windows 기본 경로의 MySQL 8.0을 사용해 전용 임시 인스턴스에서 재생·중복·변경·권한·철회·다중 시장·페이지 변경과 예산 소진 후 재개를 확인하고 종료한다. 실제 OpenDART 키가 필요 없다.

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
