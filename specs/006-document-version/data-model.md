# 로컬 검증용 투영
dart_collection_batch의 범위·페이지·요청을 실행별로, dart_collection_item의 취득 정보·실패를 접수별로 관리한다. dart_report의 법인과 접수를 고정하고 원문 버전은 dart_document_version의 접수+내용 지문으로 구분한다. 자료 기준일과 사용권은 취득일로부터 추정하지 않는다. 재다운로드는 같은 XML이어도 ACQUIRED다. 재개 시 이미 취득한 항목은 새 취득 시각을 만들지 않는다. 로컬 ID는 DB 물리 키가 아니다.

## ERD 변경 검토

| 실제 수집 사실 | 기존 002 자리 | 판단 |
|---|---|---|
| 실행 ID·범위·초기 법인 ZIP 지문·페이지 검산 | dart_collection_batch의 request_key, scope_ref, expected_pages, received_pages, failure_code | 실행 요청과 범위 명세에서 표현한다. 고유번호 전체 마스터를 새로 만들지 않는다. |
| 파일 부재 014, 보류·실패 사유, 실제 취득 및 재취득 | dart_collection_item의 state, response_code, reason_code, attempted_at, acquired_at, archive_hash, version_id | 부재는 HELD와 014로 구분한다. 실패는 취득일을 남기지 않는다. |
| 같은 XML의 다른 ZIP | 항목별 archive_hash, dart_document_version의 content_hash 및 archive_hash | 버전은 XML 기준 하나, 실제로 받은 포장본은 각 항목에서 추적한다. |
| 정정·철회 및 원공시 교체 | dart_report의 change_type, previous_receipt_no, previous_report_id, current_version_id, state, reason_code | 동일 법인의 선행 접수를 검증하고 승인 근거 식별자는 범위 명세에서 보존한다. |
| 여러 HTTP 호출 및 재시도 | 범위 명세의 calls, 항목별 attempts | 현행 UNIQUE(batch_id,target_key)는 한 대상의 여러 시도를 같은 테이블의 별도 행으로 표현하지 못한다. HTTP 단위 SQL 조회 또는 독립 보관이 요구되면 별도 시도 이력표를 검토한다. |
| 다른 호스트의 같은 범위 병행 | 동일 request_key는 유일하지만 다른 요청 ID로 같은 범위를 시작할 수 있다. | 분산 실행 시 범위별 직렬화 기준을 결정한다. 별도 임대·유일 제약은 운영 동시성 요구가 정해질 때 검토한다. |

현재 기능에 필수인 DDL 변경은 없다. JSON은 수집기 검증용이며 MySQL 적용본이 아니다. 부분 실패 중 확정된 원문은 최종 목록을 대조하기 전까지 임시 취득 기록이다. DB 구현 시에는 확정 단계에서 버전과 대상 항목을 함께 기록하고, 마스터의 효력 검사와 동일한 잠금 기준을 따른다. 대규모 원문 보관·파생본 무효화·게시 차단 실제 시험은 이 범위에서 수행하지 않았다.
