# 이벤트 당첨금 이체 시스템

출석 이벤트 당첨금을 고객 계좌에 지급하는 금융 백엔드 포트폴리오입니다. 동일 고객의 동시 요청, 계좌 잔액 경합, 커밋 응답 유실 상황에서 지급 결과를 원장과 이력으로 확인할 수 있도록 설계했습니다.

신규 접수는 한국시간 00:00 이상 23:56 미만에 처리합니다. 최초 접수일과 지급 기간은 KST로 정하고 처리 시각은 UTC로 저장합니다. 지급액은 1원부터 상품 상한액까지 균등하게 추첨하며, 같은 지급 건의 명시적 재거래에서는 최초 금액을 유지합니다.

## 거래 정합성

| 단계 | 트랜잭션에서 확정하는 내용 |
| --- | --- |
| TX1 선점 | 고객·이벤트 상품·지급 기간의 업무 키를 UNIQUE로 보호합니다. `PROCESSING` 마스터와 최초 이력을 먼저 커밋합니다. |
| TX2 지급 | 출금·입금 잔액, 같은 UUID의 원장 2행, `COMPLETED` 마스터와 완료 이력을 하나의 물리 트랜잭션에서 커밋합니다. |
| TX3 실패 기록 | TX2 전체 롤백과 미지급을 확인한 뒤 별도 트랜잭션에서 `FAILED`와 실패 이력을 기록합니다. |
| TX4 대사 | 지급 마스터를 `NOWAIT`로 잠그고 UUID·계좌·금액·일자·상태 이력을 대조합니다. 완료, 미지급, 운영 검토 필요를 구분합니다. 600초가 지난 `PROCESSING`은 미지급을 확인한 경우에만 `FAILED`로 확정합니다. |

- 두 계좌를 계좌번호 순서로 잠급니다. JPA `@Version`으로 상위 트랜잭션이 앞서 읽은 계좌의 버전 충돌을 검출하고 해당 물리 트랜잭션 전체를 롤백합니다.
- 업무 키는 지급 건을 식별하고 UUID는 실제 거래 시도를 식별합니다. `(tran_uuid, tran_type)` UNIQUE가 원장의 같은 유형 중복을 막습니다. 이체와 대사에서 DEBIT 음수, CREDIT 양수 각 한 행과 금액 합계 0을 검증합니다.
- 커밋 결과가 불명확하면 자동 재이체를 금지합니다. TX4가 재요청을 허용한 경우 고객의 별도 요청에서 기존 지급 조건을 확인해 새 UUID와 시도 번호를 발급합니다. `REVIEW_REQUIRED`는 운영 검토 대상으로 격리합니다.

## 데이터 모델

```mermaid
erDiagram
    customers ||--o{ accounts : "소유"
    accounts ||--o{ account_entries : "입출금"
    accounts ||--o{ event_main : "지급계좌"
    event_main ||--o{ event_products : "상품"
    event_products ||--o{ events_payouts : "지급조건"
    customers ||--o{ events_payouts : "지급대상"
    accounts ||--o{ events_payouts : "출금·수취계좌"
    events_payouts ||--o{ events_payouts_history : "시도이력"
```

`customers`와 `accounts`는 고객·계좌와 현재 잔액을, `account_entries`는 금융거래 입출금을 기록합니다. `event_main`과 `event_products`는 행사와 지급 조건을, `events_payouts`는 업무 키별 현재 지급 상태를 기록합니다. `events_payouts_history`는 상태 변경 이력을 추가합니다. 대사에서는 지급 이력과 원장을 UUID로 연결합니다.

## 실행 환경

Java 21 JDK, Spring Boot 4.1.2, Spring Data JPA, Flyway, Gradle Wrapper, Docker Compose가 필요합니다. 검증한 DB는 Linux amd64의 공식 MySQL **8.4.13.1**입니다(`@@GLOBAL.version_with_update` 기준). 개발용과 테스트용 Compose는 같은 OCI 이미지 인덱스를 사용합니다.

```text
mysql:8.4.13.1@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00
Linux amd64 manifest sha256:f0c7a4430d773ef8433aae82e08cb02ade4a6ad806a18b1610a48a1728fbdfd5
```

### 개발용 앱 실행

새 개발 DB를 만드는 경우 `.env.example`을 `.env`로 복사하고 루트와 앱 비밀번호를 각각 설정합니다. `MYSQL_DATABASE=event_payout`을 사용합니다. Gradle을 실행할 셸의 `DB_USERNAME`과 `DB_PASSWORD`에 각각 `MYSQL_USER`와 `MYSQL_PASSWORD` 값을 설정합니다.

```bash
docker compose --env-file .env up -d --wait
bash gradlew bootRun
```

Windows에서는 `.\gradlew.bat bootRun`을 사용합니다. HTTP 확인 경로는 `GET http://127.0.0.1:8080/api/v1/health`입니다. 지급·재거래·대사는 내부 서비스 메서드로 제공됩니다. 실제 개발 DB의 이미지 및 마이그레이션 전환에는 [데이터베이스 적용 절차](DATABASE.md)를 따릅니다.

### 격리 통합 테스트

개발용 포트는 **3307**, 테스트 전용 포트는 **3308**입니다. 각 환경은 루프백으로 노출되며 프로젝트·볼륨·계정이 분리됩니다. 테스트는 마이그레이션 전에 접속 대상, 인스턴스 표식 및 권한을 검사합니다. 아래 명령은 저장소 루트에서 실행합니다.

**Linux·macOS**

Python 3.11 이상과 Java 21, Docker Compose가 필요합니다. 자격정보와 인스턴스 표식 생성에 `openssl`을 사용합니다.

```bash
if [ ! -f .env.test ]; then
    (
        umask 077
        for key in PAYOUT_TEST_MYSQL_ROOT_PASSWORD PAYOUT_TEST_APP_PASSWORD \
                   PAYOUT_TEST_OBSERVER_PASSWORD PAYOUT_TEST_INSTANCE_TOKEN; do
            printf '%s=%s\n' "$key" "$(openssl rand -hex 32)"
        done > .env.test
    )
fi
set -a
. ./.env.test
set +a
docker compose --env-file .env.test -f compose.test.yaml up -d --wait
primary=$(docker compose --env-file .env.test -f compose.test.yaml ps -q mysql-test)
python3 docker/test-mysql/run-evidence-tests.py --container "$primary" --output /절대경로/검수/isolation -- \
  --tests '*TestIsolationIntegrationTest'
```

**Windows PowerShell**

```powershell
if (-not (Test-Path .env.test)) {
    $keys = 'PAYOUT_TEST_MYSQL_ROOT_PASSWORD', 'PAYOUT_TEST_APP_PASSWORD',
            'PAYOUT_TEST_OBSERVER_PASSWORD', 'PAYOUT_TEST_INSTANCE_TOKEN'
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $keys | ForEach-Object {
            $key = $_
            $bytes = New-Object byte[] 32
            $rng.GetBytes($bytes)
            "$key=$(-join ($bytes | ForEach-Object { $_.ToString('x2') }))"
        } | Set-Content -Encoding ascii .env.test
    } finally {
        $rng.Dispose()
    }
}
Get-Content .env.test | ForEach-Object {
    $key, $value = $_ -split '=', 2
    [Environment]::SetEnvironmentVariable($key, $value, 'Process')
}
docker compose --env-file .env.test -f compose.test.yaml up -d --wait
$primary = docker compose --env-file .env.test -f compose.test.yaml ps -q mysql-test
python docker/test-mysql/run-evidence-tests.py --container $primary --gradle "$PWD\gradlew.bat" `
    --output C:\검수\isolation -- --tests '*TestIsolationIntegrationTest'
```

위 명령은 매번 새 스키마와 전용 계정을 만들고 실행 ID, JUnit 결과, SQL 덤프 및 SHA-256을 저장합니다. 테스트 종료 후 커밋된 행·스키마·계정·볼륨은 보존됩니다. 전체 회귀는 별도 물리 대조 DB와 `PAYOUT_TEST_CONTROL_PORT`가 필요합니다. [전체 실행 절차](HANDOFF.md#phase-6-5-증거-보존형-시험-실행)

기존 테스트 볼륨을 재사용할 때는 최초 생성에 사용한 `.env.test`를 사용합니다. 같은 셸에서 프로젝트를 바꾸면 해당 프로젝트의 `.env.test`를 다시 불러옵니다. 별도 검증 프로젝트를 만들 때는 시작 전 `COMPOSE_PROJECT_NAME`을 지정하고 포트 3308을 확보합니다. 테스트 DB만 멈추고 데이터를 보존하려면 다음 명령을 사용합니다.

```bash
docker compose --env-file .env.test -f compose.test.yaml stop
```

### 대표 시험

테스트 환경을 준비한 셸에서 실행합니다.

```bash
primary=$(docker compose --env-file .env.test -f compose.test.yaml ps -q mysql-test)
python3 docker/test-mysql/run-evidence-tests.py --container "$primary" --output /절대경로/검수/tcp -- \
  --tests '*tx2DisconnectBeforeCommitLeavesPayoutUnpaidUntilReconciliation' \
  --tests '*tx2CommitResponseLossIsReconciledWithoutAnotherTransfer' \
  --tests '*tx3CommitFaultPreservesTx2ErrorAndReconcilesUnpaidPayout'
```

## 검증 결과

| 기준 형상 | 실행과 결과 |
| --- | --- |
| 초기 독립 재검수 `3758328` | 기존 244건 통과. 별도 재현에서 테스트 데이터 삭제, 오래된 계좌 잔액 사용, 일반 이체 UUID 중복을 확인했습니다. |
| Phase 4 병합 `8b91ad1` 기준 README 재현 | 빈 테스트 볼륨에 Flyway V1–V9 적용 성공. 전체 **271건 통과**(실패·오류·건너뜀 0). UUID 대표 2건과 TCP 대표 4건을 별도 실행해 모두 통과했습니다. |

README 재현은 2026-11-28 Linux amd64에서 Temurin 21.0.13.1, Gradle 9.8.2, Docker 29.9.2, Compose 2.40.3으로 실행했습니다. Windows·macOS 명령은 환경별 실행 예시입니다. 대표 시험은 전체 회귀에 포함된 사례를 다시 실행한 결과입니다. [README 재현 기준 커밋](https://github.com/raki-choi/event-payout-system/commit/8b91ad118d495a89cb5694c147f5b6759f2efebc)

- F02에서 상품 PK 충돌 뒤 기존 완료 지급 1건과 지급 이력·원장이 보존됐습니다. 잘못된 개발 DB 접속 및 전용 자격 누락은 마이그레이션 전에 차단했습니다. [Phase 1 결과](https://github.com/raki-choi/event-payout-system/pull/12)
- F01에서 선행 이체 뒤 오래된 계좌로 시도한 후행 이체는 전체 롤백됐습니다. 세 계좌의 잔액은 90원·110원·100원, 총액 300원이며 선행 원장 2행이 남았습니다. [Phase 2 결과](https://github.com/raki-choi/event-payout-system/pull/13)
- F03에서 서로 다른 계좌쌍의 동일 UUID가 실제 UNIQUE 인덱스에서 경합했습니다. 승자 원장 2행과 패자 계좌의 잔액·버전 보존을 확인했습니다. 같은 계좌쌍의 다른 UUID 6건은 원장 12행과 양쪽 계좌의 순번 1–6을 남겼습니다. [Phase 3 결과](https://github.com/raki-choi/event-payout-system/pull/14)
- I01에서 TX2·TX3의 COMMIT 전달 전 단절과 성공 응답 유실을 실제 TCP에 주입했습니다. 독립 연결로 결과를 읽고, TX4가 완료된 지급은 `ALREADY_COMPLETED`, 확인된 미지급은 `RETRY_ALLOWED`로 판정함을 확인했습니다. [Phase 4 결과](https://github.com/raki-choi/event-payout-system/pull/15)

공통 지급계좌의 행 잠금으로 동시 지급이 직렬화됩니다. 대사는 고객 요청에 따라 실행됩니다. 장시간 대표 부하, HA·복제 승격·백업 복원, 운영자 대사 승인과 상세 이미지 보안 검증은 후속 과제입니다. 위 결과는 격리 환경의 자체 회귀를 포함하며 최종 독립 종합 검수는 별도 단계입니다.

### Phase 6-5 B안 자체 검증

테스트 증거 보존 구조의 단순화를 완료했습니다. 행·스키마·계정 자동 삭제를 폐지하고, 새 실행 스키마와 실제 커밋 시험의 클래스별 격리로 시험 종료 후 금융거래 증거를 보존합니다. Gradle 종료 코드가 0이고 JUnit에 건너뜀이 있을 때 환경을 삭제하던 N05 발생 경로를 제거했습니다.

기존 332건에서 승인된 정리 전용 시험 59건을 제외하고 환경 안전성 8건과 TX4 금융 검증 2건을 추가했습니다. 별도 물리 MySQL 인스턴스 두 개를 로컬 소켓 관리 경로로 구성한 자체 검증에서 전체 283건과 별도 영향 범위 61건이 통과했습니다. 두 실행의 실패·오류·건너뜀·필수 시험 누락은 0건이며 실제 물리 MySQL TCP 프록시를 포함했습니다.

Docker 정상 관리 경로는 검수 환경의 저장 공간 제약으로 미검증입니다. 2026-11-30 사용자 승인에 따라 해당 경로는 프로젝트 최종 완료의 필수 조건에서 제외하고 선택적 후속 검증으로 유지합니다. 최종 독립 검수는 병합 형상을 기준으로 별도 수행하며, 그 전까지 Quality Gate는 HOLD입니다. [격리 시험 및 Docker 실행 절차](HANDOFF.md#phase-6-5-증거-보존형-시험-실행)

## 상세 문서

- [ARCHITECTURE.md](ARCHITECTURE.md) — 트랜잭션 경계, 상태 전이, 원장 불변조건
- [DATABASE.md](DATABASE.md) — 스키마, 계좌 버전과 UUID 제약, 마이그레이션 적용 절차
- [HANDOFF.md](HANDOFF.md) — 단계별 구현·검증과 시험 환경 인수인계
- [AGENTS.md](AGENTS.md) — 변경 범위, 테스트 및 검수 절차

### 이전 검수 기록

Phase 6-1에서 기존 271건과 신규 7건, 별도 영향 범위 23건을 실행해 통과했습니다. [Phase 6-1 검수](HANDOFF.md#phase-6-1-검증-및-인수인계)

Phase 6-3의 정리 회귀와 시험 환경 기록은 HANDOFF에 보존합니다. Phase 6-5의 현재 절차는 실제 금융 단언과 격리를 유지하고 테스트 종료 후 자동 삭제를 폐지합니다. [현재 증거 보존형 실행](HANDOFF.md#phase-6-5-증거-보존형-시험-실행)
