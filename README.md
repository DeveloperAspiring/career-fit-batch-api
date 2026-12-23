# Career Fit · OpenDART 수집 배치

법인과 접수 기간을 기준으로 공시 목록을 조회하고 원문 ZIP을 검증·저장하는 Spring Batch 작업이다. 수집과 정제는 별도로 실행한다. 저장본은 [공통 마스터](https://github.com/DeveloperAspiring/career-fit-master)가 정제 입력을 준비할 때 사용한다.

## 빠른 실행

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

결과는 저장소 경로 아래 `opendart/state.json`과 지문별 ZIP에 남는다. 수집기는 파일 기반이며 정제 작업을 자동으로 배정하지 않는다.
