# Test Execution Guide

## 01. Prerequisites

- Java 21 JDK, Python 3.11 이상, Docker Compose
- Linux·macOS에서 테스트 자격 생성에 사용하는 OpenSSL
- 고정 MySQL 8.4.13.1. 개발용과 테스트용 Compose는 같은 OCI 인덱스를 사용한다.

```text
mysql:8.4.13.1@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00
Linux amd64 manifest sha256:f0c7a4430d773ef8433aae82e08cb02ade4a6ad806a18b1610a48a1728fbdfd5
```

공개용 282건의 실행 검증은 Linux amd64, JDK 21, Gradle 9.8.2와 같은 MySQL 배포본의 별도 프로세스에서 관리 소켓 경로로 수행했다. 아래 Docker Compose 및 Windows·macOS 명령은 환경별 사용 예시다.

## 02. Test Environment

개발 DB는 `127.0.0.1:3307`, 테스트 DB는 `127.0.0.1:3308`을 사용한다. 설정·계정·프로젝트·볼륨을 분리한다. 아래 명령은 저장소 루트에서 실행한다. 새 프로젝트의 경우 시작 전에 `COMPOSE_PROJECT_NAME`을 지정하고 포트 3308이 비어 있는지 확인한다. 기존 테스트 볼륨을 재사용할 때는 최초 초기화에 사용한 자격 파일을 불러온다.

### Linux and macOS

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
```

### Windows PowerShell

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
```

## 03. Test Execution

단일 MySQL에서 282개 필수 사례를 선택한다. 기존 목록의 완전한 클래스명으로 Gradle `--tests`를 만들고, 중첩 클래스는 바깥 클래스로 묶는다. 이 설정은 Python 러너와 Gradle 모두에 적용된다. 제외 대상은 별도 물리 대조 서버를 요구하는 `PhysicalMysqlProxyIntegrationTest#rejectsWrongPhysicalServerBeforeFlywayCanWrite` 한 건이다. 기존 전체 회귀 283/283에는 그 시험이 포함된다.

2026-12-13 Linux amd64의 관리 소켓 환경에서 이 필터로 282/282건이 통과했다. 실행 ID는 `de611419a4e1`이며 실패·오류·건너뜀·누락·중복·예상 외 사례는 0건이다.

### Linux and macOS

새 증적 디렉터리의 절대 경로를 지정한다. 경로는 저장소 밖에 있어야 한다.

```bash
unset PAYOUT_TEST_CONTROL_PORT
out="$PWD/../event-payout-evidence-$(date -u +%Y%m%dT%H%M%SZ)"
test_filters=()
while IFS= read -r test_class; do
    test_filters+=(--tests "$test_class")
done < <(awk -F'#' '$1 !~ /[.]PhysicalMysqlProxyIntegrationTest$/ {split($1, name, /[$]/); print name[1]}' \
    docker/test-mysql/required-test-cases.txt | LC_ALL=C sort -u)
python3 docker/test-mysql/run-evidence-tests.py --container "$primary" --output "$out" -- "${test_filters[@]}"
```

Compose 관리 대신 기존 관리 소켓을 사용할 때도 같은 필터를 적용한다. 테스트 주 인스턴스는 같은 버전·자격 정책으로 루프백 3308에 준비한다. MySQL 프로세스의 환경에는 Compose와 같이 `TZ=UTC`를 지정하고 전역 서버 시간대는 `+00:00`으로 설정한다. `socket`은 그 인스턴스의 관리자 소켓이며 `mysql_bin`은 해당 배포본의 `mysql`과 `mysqldump` 디렉터리다.

```bash
python3 docker/test-mysql/run-evidence-tests.py --socket "$socket" --mysql-bin "$mysql_bin" \
    --output "$out" -- "${test_filters[@]}"
```

### Windows PowerShell

```powershell
Remove-Item Env:PAYOUT_TEST_CONTROL_PORT -ErrorAction SilentlyContinue
$out = Join-Path (Split-Path -Parent $PWD.Path) ("event-payout-evidence-" + (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssZ'))
$classes = Get-Content docker/test-mysql/required-test-cases.txt | ForEach-Object {
    $name = ($_ -split '#', 2)[0]
    if ($name -notmatch '[.]PhysicalMysqlProxyIntegrationTest$') { ($name -split '\$', 2)[0] }
} | Sort-Object -Unique
$testFilters = foreach ($testClass in $classes) { '--tests'; $testClass }
python docker/test-mysql/run-evidence-tests.py --container $primary --gradle "$PWD\gradlew.bat" `
    --output $out -- @testFilters
```

## 04. Selective Testing

테스트 환경을 준비한 셸에서 실행한다. 매 실행에 사용하지 않은 외부 출력 경로를 지정한다. Windows에서는 Python 호출을 `python`으로 바꾸고 `--gradle "$PWD\gradlew.bat"`을 전달한다.

```bash
python3 docker/test-mysql/run-evidence-tests.py --container "$primary" \
    --output "$PWD/../event-payout-isolation-$(date -u +%Y%m%dT%H%M%SZ)" -- \
    --tests '*TestIsolationIntegrationTest'

python3 docker/test-mysql/run-evidence-tests.py --container "$primary" \
    --output "$PWD/../event-payout-tcp-$(date -u +%Y%m%dT%H%M%SZ)" -- \
    --tests '*tx2DisconnectBeforeCommitLeavesPayoutUnpaidUntilReconciliation' \
    --tests '*tx2CommitResponseLossIsReconciledWithoutAnotherTransfer' \
    --tests '*tx3CommitFaultPreservesTx2ErrorAndReconcilesUnpaidPayout'
```

TCP 시험은 주 MySQL에 대한 실제 TCP 연결에서 TX2·TX3의 COMMIT 전달 전 연결 단절과 응답 유실을 검증한다.

## 05. Physical DB Verification

전체 283건 실행에는 같은 고정 MySQL 버전의 물리 대조 인스턴스와 `PAYOUT_TEST_CONTROL_PORT`가 필요하다. 주 인스턴스와 데이터 볼륨·Compose 프로젝트·서버 UUID가 달라야 한다. 별도 루프백 포트를 지정한다. 예를 들어 Compose 추가 설정의 `mysql-test.ports`에 `!override ["127.0.0.1:3318:3306"]`을 적용한다. 두 인스턴스에는 같은 테스트 부트스트랩 자격과 설치 표식을 적용한다. 대조군에는 Flyway V1~V7을 적용하고 합성 계좌와 입출금 원장을 준비한다. 준비 도구 `SeedProxyControl.java`는 저장소에 포함되어 있지 않다. [과거 준비 및 검증 기록](HANDOFF.md#phase-6-1-검증-및-인수인계)

아래 명령은 준비가 끝난 환경의 예시다. 러너는 필터 없는 실행에서 대조 포트 환경변수를 요구한다.

```bash
export PAYOUT_TEST_CONTROL_PORT=3318
python3 docker/test-mysql/run-evidence-tests.py --container "$primary" \
    --output "$PWD/../event-payout-full-$(date -u +%Y%m%dT%H%M%SZ)"
```

## 06. Evidence Preservation

러너는 실행 ID마다 새 스키마와 전용 계정을 구성한다. JUnit XML, 사례 ID, 실행 로그, 스키마별 SQL 덤프, `lifecycle.json`과 SHA-256 목록을 지정한 외부 디렉터리에 저장한다. 종료 코드와 함께 실행 사례, 실패·오류·건너뜀, 필수 ID 누락·중복, 예상 외 ID 및 종료 후 연결 수를 확인한다. 성공·실패·중단 시에도 확정 행과 실행 스키마·계정·볼륨을 보존한다.

## 07. Precautions

- 테스트는 마이그레이션 전에 접속 대상, UUID, 인스턴스 표식과 권한을 검증한다. 개발용 DB에 테스트 자격을 적용하지 않는다.
- 동일 셸에서 다른 프로젝트로 전환할 때 그 프로젝트의 `.env.test`를 다시 불러온다. 자격 파일·비밀번호·시험 SQL 덤프는 비공개로 관리한다.
- 데이터 보존이 필요한 환경에서는 아래 명령으로 컨테이너만 정지한다.

```bash
docker compose --env-file .env.test -f compose.test.yaml stop
```
