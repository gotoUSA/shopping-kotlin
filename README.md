# shopping-kotlin

[![test](https://github.com/gotoUSA/shopping-kotlin/actions/workflows/test.yml/badge.svg)](https://github.com/gotoUSA/shopping-kotlin/actions/workflows/test.yml)

Django로 만든 쇼핑몰([gotoUSA/selfhealing](https://github.com/gotoUSA/selfhealing))의 주문 처리를 Kotlin과 Spring Boot로 옮긴 학습 프로젝트입니다. 동기 경로와 비동기 경로를 모두 옮겼습니다.
Django가 만든 PostgreSQL 스키마를 그대로 쓰고, Django 테스트와 같은 동시 주문 시나리오를 돌려 동작이 같은지 확인합니다.

Kotlin 2.4, Spring Boot 4.2, Spring Data JPA (Hibernate 7), PostgreSQL 15, Testcontainers, JDK 21

## 범위

| Django ([`order_service.py`](https://github.com/gotoUSA/selfhealing/blob/b81f4353/shopping/services/order_service.py), [`order_tasks.py`](https://github.com/gotoUSA/selfhealing/blob/b81f4353/shopping/tasks/order_tasks.py)) | Kotlin |
|---|---|
| `create_order_from_cart`: 동기 경로. 트랜잭션 하나에서 주문 생성, 재고 차감, 장바구니 비우기 | `OrderService.createOrderFromCart` |
| `create_order_hybrid`: 실제 주문 API가 쓰는 경로. 주문만 기록하고 장바구니를 비활성화한 뒤 커밋 후 작업 발행 | `OrderService.createOrderHybrid`, `OrderPlacedListener` (`@TransactionalEventListener(AFTER_COMMIT)`) |
| Celery 작업 `process_order_heavy_tasks`: 주문 행 락, pending 재검사, 재고 처리, confirmed. 예외 시 10초 간격 3회 재시도 | `OrderProcessor.process`, `ExecutorOrderTaskDispatcher` (스레드 풀, 같은 재시도 설정) |
| `_restore_cart`: 실패 시 장바구니 반환. 그사이 새 장바구니가 생겼으면 상품을 옮김 | `OrderProcessor.restoreCart` |
| Celery Beat `republish_stalled_orders`: 2분마다 실행. 5분 넘게 처리되지 않은 주문은 재발행, 30분이 넘으면 실패 처리 | `StalledOrderRepublisher`, `@Scheduled` |
| `ShippingService.calculate_fee`: 배송비 | `ShippingFee` |

두 경로가 함께 쓰는 재고 처리(상품 ID 순 행 락, 락 뒤 재고 재검사, `stock = stock - n` 차감, 주문 항목 생성)는 `StockReservation` 하나로 만들어 양쪽에서 호출합니다.

옮기지 않은 것: 포인트 사용과 적립, 결제, 주문 취소와 만료, HTTP API, 인증

## 스키마

`src/test/resources/db/legacy-schema.sql`은 Django 데이터베이스(커밋 `b81f4353`, 마이그레이션 `shopping.0038`)에서 `pg_dump -s`로 추출한 7개 테이블입니다.
Hibernate는 `ddl-auto=validate`로만 동작합니다. 테이블을 만들거나 변경하지 않고, 엔티티 매핑이 스키마와 다르면 애플리케이션이 시작되지 않습니다.

## 검증

```
./gradlew test
```

JDK 21과 Docker가 필요합니다. Testcontainers가 `postgres:15-alpine`에 위 스키마를 올리고 23개 테스트를 실행합니다.

| 테스트 클래스 | 확인하는 것 |
|---|---|
| `OrderServiceTest` | 동기 경로. 금액, 배송비, 적립률 스냅샷, 주문번호 형식 / 재고 부족 시 전체 롤백 / 재고 1개에 2명 동시 주문 / 반대 순서로 담은 장바구니 2개 동시 주문 10회 |
| `OrderHybridTest` | 비동기 경로를 단계별로 실행. 커밋 후 발행 / 같은 장바구니 중복 주문 거부 / 같은 작업 두 번 실행 / 재고 부족 시 차감분 원복과 장바구니 반환 / 새 장바구니로 상품 이동 / 발행 실패 후 재발행 / 30분 초과 주문 실패 처리 |
| `OrderAsyncEndToEndTest` | 실제 스레드 풀로 실행. Django `TestOrderLockOrderInvariant`와 같은 시나리오(상품 2개를 반대 순서로 담은 장바구니 2개가 동시에 주문, 10회): 주문 20건 confirmed, 재고 정확히 20 감소, 재시도 0회 |

테스트가 실제로 결함을 잡는지는 코드를 일부러 바꿔 확인했습니다. 확인 후 원래 코드로 되돌렸습니다.

| 바꾼 것 | 결과 |
|---|---|
| 잠금 순서를 상품 ID 순에서 Django 기본 정렬(담은 시각 역순)로 변경 | 동기 경로: 데드락 테스트 실패(`deadlock detected`)<br>비동기 경로: 주문 20건은 **모두 confirmed**로 끝났고, 재시도 횟수 단언(기대 0, 실제 10)에서만 실패 |
| `refresh(product, PESSIMISTIC_WRITE)`를 `@Lock` 조회 쿼리로 변경 | 재고 1개 테스트 실패. 늦게 온 쪽이 재고 부족 예외가 아니라 `shopping_product_stock_check` 제약 위반으로 실패 |
| 발행 시점을 `AFTER_COMMIT`에서 `BEFORE_COMMIT`으로 변경 | 커밋 후 발행 테스트 실패. 발행 시점에 다른 연결에서 주문이 조회되지 않음 |
| 작업의 pending 재검사 제거 | 같은 작업 두 번 실행 테스트 실패. 재고가 두 번 차감됨 |

첫 번째 실험의 비동기 결과처럼, 예외마다 재시도하는 작업에서는 데드락이 데이터 오류로 나타나지 않습니다. 그래서 비동기 테스트는 결과 상태와 함께 재시도 횟수도 단언합니다. Django 테스트는 작업을 eager 모드로 실행해 재시도가 예외로 올라오게 하는 방식으로 같은 문제를 드러냅니다.

코드는 Claude로 작성했고, 동작은 위 테스트와 고의 변경 실험으로 확인했습니다.

## Django와 다르게 동작한 점

1. **잠근 뒤 다시 읽기.** Django `select_for_update().get()`은 매번 DB에서 새 값을 읽습니다. JPA는 영속성 컨텍스트에 이미 있는 엔티티를 잠금 쿼리로 다시 조회하면 SQL은 실행되지만 엔티티 필드는 갱신하지 않습니다. 장바구니 항목을 조회할 때 상품을 함께 읽었기 때문에, 재고 검사가 잠그기 전 값을 사용하게 됩니다. `refresh(entity, PESSIMISTIC_WRITE)`로 락을 걸면서 다시 읽도록 했습니다.
2. **잠금 종류.** Django `select_for_update()`는 `FOR UPDATE`, Hibernate `PESSIMISTIC_WRITE`는 PostgreSQL에서 `FOR NO KEY UPDATE`를 실행합니다. 두 락은 서로 충돌하므로 주문끼리는 똑같이 순서대로 처리됩니다. 차이는 `FOR NO KEY UPDATE`가 해당 행을 참조하는 행의 삽입(외래 키 검사)을 막지 않는다는 것입니다.
3. **작업 큐의 내구성.** Celery는 메시지를 브로커에 저장하고 처리 후 ack(`acks_late`)하므로 워커가 죽어도 메시지가 큐로 돌아갑니다. 이 프로젝트의 스레드 풀 큐는 메모리에 있어서 프로세스가 멈추면 대기 중인 작업이 사라집니다. 이런 주문은 pending 상태에 주문 항목 0개로 남아, 5분 뒤 재발행 대상이 됩니다.
4. **기본값 위치.** Django 모델 기본값(`payment_method = ""`, `earned_points = 0` 등)은 Python 코드에만 있고 테이블에는 없습니다. Kotlin 엔티티와 테스트 데이터가 NOT NULL 열을 모두 직접 채웁니다.
5. **주문번호 날짜.** Django는 `timezone.now()`(UTC) 날짜로 주문번호를 만들기 때문에, 한국 시간 오전 9시 전 주문에는 전날 날짜가 붙습니다. Kotlin도 같은 결과가 나오도록 UTC 날짜를 씁니다.
6. **금액 계산 시점.** Django `create_order_hybrid`는 장바구니 락을 걸기 전에 금액을 계산하고, 이 프로젝트는 락을 건 뒤 계산합니다.
7. **주문 항목 가격을 읽는 시점.** Django는 락을 걸기 전에 읽은 상품 가격을, 이 프로젝트는 락을 건 뒤 다시 읽은 가격을 주문 항목에 저장합니다. 주문 처리 중 가격이 바뀌지 않으면 결과는 같습니다.

Django와 같게 옮긴 동작 중 하나: 비동기 작업에서 두 번째 이후 상품의 재고가 부족하면, 앞에서 만든 주문 항목이 failed 주문에 포함된 상태로 커밋됩니다(차감한 재고는 원복).

## Windows에서 실행

Docker Desktop이 `\\.\pipe\docker_engine` 대신 `dockerDesktopLinuxEngine` 파이프만 여는 환경에서는 Testcontainers가 Docker를 찾지 못합니다. `~/.testcontainers.properties`에 다음 한 줄을 추가합니다.

```
docker.host=npipe:////./pipe/dockerDesktopLinuxEngine
```
