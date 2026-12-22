# 06. 로컬 실행과 스모크 테스트

승인·취소 API를 내 컴퓨터에 띄우고, 실제 HTTP 요청으로 기본 거래를 확인하는 방법이다. Docker와 JDK 21만 있으면 되고 홈랩이나 외부 서비스는 쓰지 않는다.

## 1. 구성

| 프로세스 | 띄우는 명령 | 주소 |
|---|---|---|
| Oracle | `docker compose up -d` | `127.0.0.1:1521` |
| 가상 카드사 (simulator) | `./gradlew :simulator:run` | TCP `8583` |
| 승인·취소 API (online-api) | `./gradlew :online-api:bootRun` | HTTP `8080` |

[scripts/smoke-test.sh](../scripts/smoke-test.sh)가 API에 curl로 요청한다. API는 카드사에 0100(승인)·0400(취소) 전문을 보내고 결과를 Oracle에 남긴다.

## 2. 준비

- Docker, JDK 21 (Gradle 툴체인이 21로 컴파일한다)
- `jq` (`brew install jq`), `curl`, `uuidgen` (macOS 기본 포함)

`.env.example`을 루트에 `.env`로 복사하고 값을 채운다. compose와 앱이 같은 파일을 읽는다. `.env`는 `.gitignore`에 있어 커밋되지 않는다 ([ADR-0005](adr/0005-card-data-protection.md)).

| 항목 | 용도 | 만드는 법 |
|---|---|---|
| `ORACLE_PASSWORD`, `APP_USER`, `APP_USER_PASSWORD` | compose가 만드는 Oracle 관리자·앱 계정 | 직접 정한다 |
| `CARD_ENCRYPTION_KEY` | 카드번호·지급 계좌 암호화 (AES-256-GCM) | `openssl rand -base64 32` |
| `CARD_HMAC_KEY` | 같은 카드를 찾는 HMAC. 암호화 키와 다른 값이어야 한다 | `openssl rand -base64 32` |
| `LOCAL_MERCHANT_API_KEY` | 로컬 가맹점 M000000001의 API 키 | `openssl rand -hex 32` |

키를 추가할 때는 값이 화면에 남지 않게 파일에 바로 넣는다. 앞의 `\n`은 `.env` 마지막 줄에 줄바꿈이 없을 때를 대비한 것이다.

```bash
printf '\nLOCAL_MERCHANT_API_KEY=%s\n' "$(openssl rand -hex 32)" >> .env
```

## 3. 띄우기

터미널 3개에서 순서대로 띄운다.

1. `docker compose up -d`: 처음 띄우면 DB가 준비될 때까지 1~2분 걸린다. `docker compose ps`에 `healthy`가 보이면 다음으로 넘어간다.
2. `./gradlew :simulator:run`: 로그에 `카드사 시뮬레이터 시작: port=8583`이 나온다.
3. `./gradlew :online-api:bootRun`: `local` 프로필로 뜬다 ([online-api/build.gradle.kts](../online-api/build.gradle.kts)의 bootRun 설정).

bootRun은 기동하면서 두 가지를 한다.

- Flyway가 아직 적용하지 않은 마이그레이션을 적용한다 ([ADR-0006](adr/0006-schema-migration.md)).
- [LocalDataSeeder](../online-api/src/main/java/io/github/kkw855/settlement/online/local/LocalDataSeeder.java)가 가맹점 M000000001(홍길동카페, [02-message-spec.md](02-message-spec.md)의 골든 샘플)을 넣는다. 처음 띄울 때 `Started OnlineApiApplication` 다음 줄에 `로컬 가맹점 M000000001을 넣었다`가 나온다.
  - API 키는 SHA-256만 저장한다 ([03-api.md](03-api.md) 6장). 지급 계좌는 `CARD_ENCRYPTION_KEY`로 암호화해서 넣으므로 지급 파일 잡이 로컬에서도 복호화할 수 있다.
  - 가맹점이 이미 있으면 로그 없이 넘어간다. 이때 DB의 키 해시가 `.env`의 키와 같은지 확인하고, 다르면 기동을 멈춘다 (6장).

IntelliJ에서 `OnlineApiApplication`을 직접 실행할 때는 두 가지를 맞춘다.

- Active profiles에 `local`을 넣는다 (또는 VM 옵션 `-Dspring.profiles.active=local`).
- Working directory를 프로젝트 루트로 한다. 앱은 `.env`를 실행 위치에서 찾는다 (`spring.config.import: optional:file:.env[.properties]`).

## 4. 스모크 테스트

```bash
scripts/smoke-test.sh
```

| # | 확인 | 요청 | 기대 응답 |
|---|---|---|---|
| 1 | 승인 | 10,000원, 일시불 | 201 `APPROVED` / `0000` |
| 2 | 멱등 재현 | 1과 같은 키·같은 본문 | 201, 1과 같은 `txnId`·상태, `Idempotent-Replayed: true` |
| 3 | 조회 | `GET /v1/payments/{txnId}` | 200, `cardMasked` = `411111******1111` |
| 4 | 카드사 거절 | 10,001원 (끝자리 001) | 201 `DECLINED` / `1001` |
| 5 | 카드사 응답 지연 → 망취소 | 10,009원 (끝자리 009) | 201 `NET_CANCELLED` / `P002` |
| 6 | 인증 실패 | 틀린 API 키 | 401 `UNAUTHORIZED` |
| 7 | 소수 금액 | `10000.5` | 400 `VALIDATION_FAILED` |
| 8 | 할부 제한 | 10,000원, 3개월 | 422 `INSTALLMENT_NOT_ALLOWED` |
| 9 | 키 재사용 | 1과 같은 키, 20,000원 | 422 `IDEMPOTENCY_KEY_REUSED` |
| 10 | 취소 | 1의 결제, 10,000원 | 200, 결제·취소 `CANCELLED`, 취소 결과 `0000`, 취소 승인번호 |
| 11 | 같은 취소를 다시 | 10과 같은 요청 | 200, 10과 같은 `cancelTxnId` (카드사에 다시 보내지 않는다) |
| 12 | 취소 뒤 조회 | `GET /v1/payments/{txnId}` | 200, 결제 `CANCELLED`, `cancel`은 10의 취소 |
| 13 | 취소할 수 없는 결제 | 4의 결제(거절), 10,001원 | 409 `NOT_CANCELLABLE`, `currentStatus` = `DECLINED` |

- 모두 맞으면 `ok` 13줄이 나오고 종료 코드는 0이다. 하나라도 틀리면 `FAIL` 줄에 실제 응답을 찍고 종료 코드 1로 끝난다. 그래서 CI나 다른 스크립트에서도 그대로 쓸 수 있다.
- 3~4초 걸린다 (2026-12-10 확인: 3.5초. 앱을 띄우고 처음 돌리면 3.8~4.2초). 그중 3초는 5번에서 PG가 카드사 응답을 기다리는 시간(read timeout)이다. 시뮬레이터는 5초 뒤에야 응답한다. 이어서 보내는 망취소(0420)에는 바로 답(0430)이 온다. 취소(0400)에도 바로 답(0410)이 온다.
- 5번은 결과를 모르는 거래를 망취소로 정리한 결과다. PG는 `UNKNOWN`을 먼저 저장하고 0420을 보낸다. 시뮬레이터가 원장의 승인을 무효로 만들고 0430으로 답하면 `NET_CANCELLED`로 바꾼다 ([05-approval-flow.md](05-approval-flow.md)).
- 5번이 `UNKNOWN` / `P003`으로 FAIL이고 20초 넘게 걸렸다면 망취소가 4번 모두 실패한 것이다. 승인 API 로그의 `망취소 실패` 줄에 이유가 남는다.
- 10~13번은 취소다. 기존 확인의 순서를 바꾸지 않도록 끝에 붙였다. 11번은 재현이라 취소 행을 새로 만들지 않고, 13번은 저장하기 전에 409로 막힌다.
- 멱등 키는 DB에 영구 보관되므로 실행마다 `uuidgen`으로 새 키를 만든다. 결제는 실행마다 3건(1·4·5번), 취소는 1건(10번)씩 쌓인다. 1번 결제는 10번에서 `CANCELLED`가 된다.
- 금액 불일치(422)와 취소의 망취소(원전문구분코드 `0400`인 0420)는 넣지 않았다. 422는 저장 전에 막히는 검사라 단위 테스트([CancelServiceTest](../online-api/src/test/java/io/github/kkw855/settlement/online/payment/CancelServiceTest.java) U11, [PaymentControllerTest](../online-api/src/test/java/io/github/kkw855/settlement/online/payment/PaymentControllerTest.java) C19)로 충분하다. 취소의 망취소는 만들 수 없다. 시뮬레이터에 0410을 늦추는 규칙이 없다 (5장).
- 다른 주소로 띄웠으면 `BASE_URL=http://localhost:18080 scripts/smoke-test.sh`처럼 넘긴다.
- 금액 끝자리 규칙은 [02-message-spec.md](02-message-spec.md) 4장에 있다.

### 결제 하나의 전문을 승인부터 취소까지 보기

취소의 전문은 결제가 아니라 취소의 거래고유번호로 남는다 ([05-approval-flow.md](05-approval-flow.md)의 "로그를 읽을 때 주의할 점"). 가장 최근에 취소한 결제의 전문을 이어서 보려면 프로젝트 루트에서 실행한다.

```bash
docker compose exec -T oracle bash -c 'sqlplus -s "$APP_USER/$APP_USER_PASSWORD@//localhost/FREEPDB1"' <<'SQL'
SET PAGESIZE 50 LINESIZE 120 FEEDBACK OFF
COLUMN txn_id FORMAT A20
COLUMN msg_type FORMAT A8
COLUMN direction FORMAT A9
COLUMN response_code FORMAT A13
WITH target AS (SELECT payment_id FROM payment_cancel ORDER BY cancel_id DESC FETCH FIRST 1 ROW ONLY)
SELECT l.txn_id, l.msg_type, l.direction, l.response_code
  FROM message_log l
 WHERE l.txn_id IN (SELECT p.txn_id FROM payment p JOIN target t ON t.payment_id = p.payment_id
                    UNION ALL
                    SELECT c.cancel_txn_id FROM payment_cancel c JOIN target t ON t.payment_id = c.payment_id)
 ORDER BY l.log_id;
SQL
```

새 DB에서 스모크 테스트를 한 번 돌린 직후의 결과다 (2026-12-10). 앞 2행은 1번 결제의 번호, 뒤 2행은 10번 취소의 번호로 남았다.

```text
TXN_ID               MSG_TYPE DIRECTION RESPONSE_CODE
-------------------- -------- --------- -------------
P2026121000000000001 0100     SEND
P2026121000000000001 0110     RECV      0000
P2026121000000000006 0400     SEND
P2026121000000000006 0410     RECV      0000
```

번호는 실행마다 다르다. 승인과 취소가 같은 시퀀스를 쓰고, 재현(2·11번)과 키 재사용(9번)처럼 INSERT에서 막힌 요청도 번호를 하나씩 쓰기 때문이다.

### 망취소가 끝까지 실패하는 경우 (끝자리 119)

스크립트에는 넣지 않았다. 22초가 걸리고, 재시도 횟수와 대기 시간은 단위 테스트([NetCancellerTest](../online-api/src/test/java/io/github/kkw855/settlement/online/card/NetCancellerTest.java) R3, [ApprovalServiceTest](../online-api/src/test/java/io/github/kkw855/settlement/online/payment/ApprovalServiceTest.java) V14)가, 실제 시뮬레이터와 주고받는 흐름은 [SimulatorE2ETest](../online-api/src/test/java/io/github/kkw855/settlement/online/SimulatorE2ETest.java) E5가 이미 확인한다 (응답 대기를 1초로 줄여 5초). 직접 보려면 3장대로 띄운 상태에서 프로젝트 루트에서 실행한다.

```bash
time (curl -sS -X POST http://localhost:8080/v1/payments \
  -H "X-Api-Key: $(sed -n 's/^LOCAL_MERCHANT_API_KEY=//p' .env)" \
  -H "Idempotency-Key: $(uuidgen)" -H 'Content-Type: application/json' \
  -d '{"cardNumber":"4111111111111111","cardExpiry":"2812","installmentMonths":0,"amount":10119}' | jq -c '{txnId, status, result}')
```

- 22초쯤 뒤 `UNKNOWN` / `P003`이 나온다 (2026-11-24 확인). 0100 응답 대기 3초 + 0420 4번 × 응답 대기 3초 + 재시도 대기 (1 + 2 + 4)초 = 22초다.
- 승인 API 로그에는 `망취소 실패. 1000ms 뒤 다시 보낸다` WARN이 1000ms·2000ms·4000ms로 3줄, 마지막에 `망취소를 확인하지 못했다. UNKNOWN으로 남긴다` ERROR가 1줄 남는다.
- `message_log`에는 0100 `SEND` 1행과 0420 `SEND` 4행이 남고 `RECV`는 없다. 가장 최근의 119 결제를 아래처럼 조회한다.

```bash
docker compose exec -T oracle bash -c 'sqlplus -s "$APP_USER/$APP_USER_PASSWORD@//localhost/FREEPDB1"' <<'SQL'
SET PAGESIZE 50 FEEDBACK OFF
COLUMN msg_type FORMAT A8
SELECT msg_type, direction, response_code, elapsed_ms FROM message_log
 WHERE txn_id = (SELECT MAX(txn_id) FROM payment WHERE amount = 10119)
 ORDER BY log_id;
SQL
```

끝자리 109는 PG에서 5번과 같은 `NET_CANCELLED` / `P002`다 (3.0초). 시뮬레이터가 실제로는 취소하지 않은 것은 다음 날 대사에서 드러난다 (Phase 3). `./gradlew test`의 [SimulatorE2ETest](../online-api/src/test/java/io/github/kkw855/settlement/online/SimulatorE2ETest.java) E4가 009와 함께 확인한다.

## 5. 통합 테스트·E2E 테스트와 무엇이 다른가

`./gradlew test`에는 두 종류가 들어 있다. 통합 테스트는 분기와 경계값을 하나씩 확인한다. E2E 테스트([SimulatorE2ETest](../online-api/src/test/java/io/github/kkw855/settlement/online/SimulatorE2ETest.java))는 PG를 실제 시뮬레이터에 붙여 금액 끝자리 시나리오를 확인한다. 스모크 테스트는 실제로 실행하는 모습 그대로 기본 거래가 되는지 본다.

| | 통합 테스트 | E2E 테스트 | 스모크 테스트 |
|---|---|---|---|
| DB | Testcontainers가 띄운 Oracle | Testcontainers가 띄운 Oracle | compose Oracle |
| HTTP | MockMvc (서블릿 컨테이너 없이 호출) | MockMvc | 실제 Tomcat에 curl |
| 카드사 | `CardCompanyClient`를 Mockito로 대신한다 | 같은 JVM에 띄운 시뮬레이터와 실제 TCP (포트는 OS가 고른다) | 시뮬레이터 프로세스와 실제 TCP |
| 설정 | 테스트 전용 키, 망취소 대기 0초 (`IntegrationTest`) | 통합 테스트 설정 + 응답 대기 1초, 시뮬레이터 지연 2초 | `.env`, `local` 프로필, bootRun 설정 |

PG([CardMessageLayouts](../online-api/src/main/java/io/github/kkw855/settlement/online/card/CardMessageLayouts.java))와 시뮬레이터([MessageLayouts](../simulator/src/main/java/io/github/kkw855/settlement/simulator/MessageLayouts.java))는 전문 정의를 따로 갖는다 ([ADR-0002](adr/0002-modules-online-batch.md)). 각 쪽의 단위 테스트는 자기 정의로 쓰고 자기 정의로 읽으므로, 두 정의가 서로 어긋나도 통과한다. 어긋남은 아래 두 테스트가 잡는다.

- **골든 샘플 테스트**: 명세의 0100 샘플([02-message-spec.md](02-message-spec.md) 3장)로 PG는 쓰기를([CardMessageLayoutsTest](../online-api/src/test/java/io/github/kkw855/settlement/online/card/CardMessageLayoutsTest.java)), 시뮬레이터는 읽기를([GoldenSampleTest](../simulator/src/test/java/io/github/kkw855/settlement/simulator/GoldenSampleTest.java)) 확인한다. 샘플은 0100에만 있다.
- **E2E 테스트**: 실제 소켓으로 0100·0110, 0400·0410, 0420·0430을 모두 주고받는다. 승인 시나리오(E1~E5)가 0100·0110과 0420·0430을, 취소(E6)가 0400·0410을 지나간다.

필드 두 개의 자리를 맞바꾼 변이 4개(PG와 시뮬레이터에 2개씩)로 확인했다 (2026-12-21). 기존 테스트는 4개 모두 통과해서 하나도 잡지 못했다. 골든 샘플 테스트와 E2E 테스트는 4개를 모두 잡았다. PG의 0400·0420 변이는 샘플이 없어서 E2E 테스트만 잡았다.

E2E 테스트가 스모크 테스트를 대신하지는 않는다. 같은 JVM 안에서 돌기 때문에 시뮬레이터의 시작 코드(`SimulatorApplication`), bootRun 설정, `.env`, 실제 Tomcat은 스모크 테스트에서만 지나간다. 스모크 테스트에서는 0400·0410은 10번이, 0420·0430은 5번(끝자리 009)이 지나간다.

원전문구분코드가 `0400`인 0420(취소의 망취소)은 E2E 테스트로도 스모크 테스트로도 만들 수 없다. 시뮬레이터에는 0110을 늦추는 끝자리 규칙(009·109·119)만 있고 0410을 늦추는 규칙은 없어서, 취소의 결과를 모르는 상황이 생기지 않는다. 0420의 전문 정의는 원전문구분코드의 값만 다르므로, 정의의 어긋남은 E2E 테스트의 0420(원전문 `0100`)이 잡는다. 취소를 되돌리는 처리는 양쪽 단위 테스트가 각자 확인한다 ([CancelServiceTest](../online-api/src/test/java/io/github/kkw855/settlement/online/payment/CancelServiceTest.java) U5, 시뮬레이터 [CancellationTest](../simulator/src/test/java/io/github/kkw855/settlement/simulator/CancellationTest.java) N7).

## 6. 문제 해결

| 증상 | 원인 | 해결 |
|---|---|---|
| bootRun이 `LOCAL_MERCHANT_API_KEY가 없다`를 남기고 멈춘다 | `.env`에 키가 없다 | 2장대로 넣는다 |
| bootRun이 `M000000001의 API 키가 LOCAL_MERCHANT_API_KEY와 다르다`를 남기고 멈춘다 | `.env`의 키를 바꿨는데 DB에는 예전 키의 해시가 있다 | 키를 되돌린다. 아니면 `docker compose down -v`로 DB 볼륨을 지우고 다시 띄운다 (스키마와 데이터가 모두 지워진다) |
| 1~5번과 10~12번이 FAIL이고 승인 응답이 `DECLINED` / `P001` | 시뮬레이터가 꺼져 있어 카드사에 보내지 못했다. 1번 결제가 `DECLINED`라 그 결제의 취소(10·11번)는 409이고, 12번 조회에도 취소가 없다 | `./gradlew :simulator:run` |
| 6번만 ok이고 나머지는 HTTP 401 | 키에 맞는 가맹점이 없다. 새 DB에 `local` 프로필 없이 띄우면 생긴다 | 3장의 프로필 설정 |
| `curl: (7) Failed to connect`를 찍고 바로 끝난다 | API(online-api)가 떠 있지 않다 | `./gradlew :online-api:bootRun` |
| 직접 보낸 취소가 200인데 `cancel.status`가 `FAILED`, `cancel.result.code`가 `2001` | 시뮬레이터를 재시작했다. 카드사 원장은 메모리에만 있어서, 재시작 전에 승인한 결제는 카드사에 원거래가 없다 | 시뮬레이터를 띄운 뒤 새로 승인한 결제로 취소한다. 재시작 전 결제는 다시 취소해도 `2001`이다 |
| 직접 보낸 취소가 200인데 `cancel.result.code`가 `P001` | 시뮬레이터가 꺼져 있어 0400을 보내지 못했다. 취소만 `FAILED`이고 결제는 `APPROVED` 그대로다 (2026-12-10 확인: 0.05초) | `./gradlew :simulator:run`. 꺼지기 전에 승인한 결제는 위 줄처럼 `2001`이 된다 |

## 7. 설계 이유

- **시드를 Flyway SQL이 아니라 Java로 넣는다.** 지급 계좌 암호문과 API 키 해시는 각자의 `.env` 키로 만들어야 하는데, 키는 커밋하지 않으므로 SQL 파일에 고정 값으로 둘 수 없다. 또 Flyway 마이그레이션은 모든 환경에 같은 이력으로 적용되므로, SQL로 넣으면 테스트 가맹점이 운영 DB에도 들어간다.
- **`local` 프로필에서만 돈다.** 운영 jar에 들어 있어도 `local` 프로필이 아니면 빈이 만들어지지 않는다. `application-local.yaml`은 `.gitignore`에 있어 쓰지 않고, `@Value`로 `.env`의 이름을 바로 읽는다.
- **키가 다르면 기동을 멈춘다 (fail fast).** 그대로 뜨면 스모크 테스트가 이유 없이 401만 받는다. 원인과 해결 방법을 기동할 때 알려 준다.
