# shopping-kotlin

[![test](https://github.com/gotoUSA/shopping-kotlin/actions/workflows/test.yml/badge.svg)](https://github.com/gotoUSA/shopping-kotlin/actions/workflows/test.yml)

Django로 만든 쇼핑몰([gotoUSA/selfhealing](https://github.com/gotoUSA/selfhealing))의 주문 처리와 주문 API를 Kotlin과 Spring Boot로 옮긴 학습 프로젝트입니다. 동기 경로와 비동기 경로, 주문 생성과 조회 REST API를 옮겼습니다.
Django가 만든 PostgreSQL 스키마를 그대로 쓰고, Django 테스트와 같은 동시 주문 시나리오를 돌려 동작이 같은지 확인합니다.

Kotlin 2.4, Spring Boot 4.2, Spring MVC, Spring Security (OAuth2 Resource Server), Spring Data JPA (Hibernate 7), PostgreSQL 15, Testcontainers, JDK 21

## 범위

| Django ([`order_service.py`](https://github.com/gotoUSA/selfhealing/blob/b81f4353/shopping/services/order_service.py), [`order_tasks.py`](https://github.com/gotoUSA/selfhealing/blob/b81f4353/shopping/tasks/order_tasks.py)) | Kotlin |
|---|---|
| `create_order_from_cart`: 동기 경로. 트랜잭션 하나에서 주문 생성, 재고 차감, 장바구니 비우기 | `OrderService.createOrderFromCart` |
| `create_order_hybrid`: 실제 주문 API가 쓰는 경로. 주문만 기록하고 장바구니를 비활성화한 뒤 커밋 후 작업 발행 | `OrderService.createOrderHybrid`, `OrderPlacedListener` (`@TransactionalEventListener(AFTER_COMMIT)`) |
| Celery 작업 `process_order_heavy_tasks`: 주문 행 락, pending 재검사, 재고 처리, confirmed. 예외 시 10초 간격 3회 재시도 | `OrderProcessor.process`, `ExecutorOrderTaskDispatcher` (스레드 풀, 같은 재시도 설정) |
| `_restore_cart`: 실패 시 장바구니 반환. 그사이 새 장바구니가 생겼으면 상품을 옮김 | `OrderProcessor.restoreCart` |
| Celery Beat `republish_stalled_orders`: 2분마다 실행. 5분 넘게 처리되지 않은 주문은 재발행, 30분이 넘으면 실패 처리 | `StalledOrderRepublisher`, `@Scheduled` |
| `ShippingService.calculate_fee`: 배송비 | `ShippingFee` |
| [`OrderViewSet`](https://github.com/gotoUSA/selfhealing/blob/b81f4353/shopping/views/order_views.py) `create`: `POST /api/orders/`. 이메일 인증 확인(403), 입력 검사, 장바구니 검사 후 202. 장바구니가 비어 있으면 진행 중인 최근 주문을 200으로 반환(재전송 대비) | `OrderController.create` |
| `OrderCreateSerializer`: 필드 검사(필수, 공백, 최대 길이)와 장바구니 항목 검사(판매 중지, 품절, 재고 부족, 가격 변경) | `OrderCreateValidator` |
| `OrderViewSet` `retrieve`, `list`: `GET /api/orders/{id}/`, `GET /api/orders/`. 본인 주문만(관리자는 전체), 남의 주문은 404. 상태 필터, 정렬, 페이지 | `OrderController`, `OrderQueryService` |
| simplejwt `JWTAuthentication`: HS256 액세스 토큰 검증 후 사용자 조회 | `SecurityConfiguration`, `DjangoUserConverter` |

두 경로가 함께 쓰는 재고 처리(상품 ID 순 행 락, 락 뒤 재고 재검사, `stock = stock - n` 차감, 주문 항목 생성)는 `StockReservation` 하나로 만들어 양쪽에서 호출합니다.

API는 Django와 같은 URL, 상태 코드, JSON 필드 이름(snake_case), 오류 문구(DRF 한국어 번역 파일에서 확인)로 답합니다. 금액은 DRF처럼 문자열, 시각은 서울 시간 ISO 문자열입니다.

인증은 Django가 발급한 토큰을 그대로 받습니다. Django의 `SIMPLE_JWT` 설정(HS256, 서명 키 = `SECRET_KEY`)과 simplejwt 5.5.1 소스를 보고 같은 검사를 옮겼습니다: 서명, `exp`(여유 시간 0), `jti`, `token_type == "access"`(refresh 토큰 거부), `user_id`(5.5부터 문자열)의 사용자가 있고 활성 상태인지. simplejwt는 액세스 토큰을 블랙리스트에서 찾지 않으므로 여기서도 찾지 않습니다.

옮기지 않은 것: 포인트 사용과 적립(`use_points`는 0만 받음), 결제, 주문 취소와 만료(`POST /api/orders/{id}/cancel/`), 요청 수 제한(`OrderCreateRateThrottle`), 주문 항목의 상품 카드(`product_info`), 로그인과 토큰 발급

## 스키마

`src/test/resources/db/legacy-schema.sql`은 Django 데이터베이스(커밋 `b81f4353`, 마이그레이션 `shopping.0038`)에서 `pg_dump -s`로 추출한 7개 테이블입니다.
Hibernate는 `ddl-auto=validate`로만 동작합니다. 테이블을 만들거나 변경하지 않고, 엔티티 매핑이 스키마와 다르면 애플리케이션이 시작되지 않습니다.

## 검증

```
./gradlew test
```

JDK 21과 Docker가 필요합니다. Testcontainers가 `postgres:15-alpine`에 위 스키마를 올리고 40개 테스트를 실행합니다.

| 테스트 클래스 | 확인하는 것 |
|---|---|
| `OrderServiceTest` | 동기 경로. 금액, 배송비, 적립률 스냅샷, 주문번호 형식 / 재고 부족 시 전체 롤백 / 재고 1개에 2명 동시 주문 / 반대 순서로 담은 장바구니 2개 동시 주문 10회 |
| `OrderHybridTest` | 비동기 경로를 단계별로 실행. 커밋 후 발행 / 같은 장바구니 중복 주문 거부 / 같은 작업 두 번 실행 / 재고 부족 시 차감분 원복과 장바구니 반환 / 새 장바구니로 상품 이동 / 발행 실패 후 재발행 / 30분 초과 주문 실패 처리 |
| `OrderApiAuthTest` | simplejwt가 발급한 토큰 통과 / 토큰 없음, 만료, refresh 토큰, 다른 키 서명, 없는 사용자, 비활성 사용자는 401 |
| `OrderApiCreateTest` | 실제 HTTP로 주문. 202 응답 후 `status_url`을 따라가 confirmed 확인 / 재전송은 같은 주문을 200으로 / 같은 장바구니로 동시에 두 번 주문 5회와, 장바구니 락을 잡아 두 요청이 모두 검사를 통과한 뒤 락을 기다리게 만든 경우: 주문 1건, 두 응답 모두 그 주문(202, 200) / 빈 장바구니 400, 이메일 미인증 403, 필드 오류, 장바구니 항목 오류, 깨진 JSON |
| `OrderApiQueryTest` | 상세 응답 필드 형식 / 남의 주문 404, 관리자는 조회 가능 / 목록은 본인 것만, 항목 수, 정렬 / 페이지 링크, 상태 필터, 잘못된 페이지와 상태 값 |
| `OrderAsyncEndToEndTest` | 실제 스레드 풀로 실행. Django `TestOrderLockOrderInvariant`와 같은 시나리오(상품 2개를 반대 순서로 담은 장바구니 2개가 동시에 주문, 10회): 주문 20건 confirmed, 재고 정확히 20 감소, 재시도 0회 |

테스트에 쓰는 토큰(`src/test/resources/jwt/simplejwt-tokens.properties`)은 Kotlin에서 흉내 내지 않고 simplejwt 5.5.1로 직접 만들었습니다(`scripts/make_simplejwt_tokens.py`). 그래서 인증 테스트는 Django가 실제로 발급하는 토큰 형식을 기준으로 합니다.

테스트가 실제로 결함을 잡는지는 코드를 일부러 바꿔 확인했습니다. 확인 후 원래 코드로 되돌렸습니다.

| 바꾼 것 | 결과 |
|---|---|
| 잠금 순서를 상품 ID 순에서 Django 기본 정렬(담은 시각 역순)로 변경 | 동기 경로: 데드락 테스트 실패(`deadlock detected`)<br>비동기 경로: 주문 20건은 **모두 confirmed**로 끝났고, 재시도 횟수 단언(기대 0, 실제 10)에서만 실패 |
| `refresh(product, PESSIMISTIC_WRITE)`를 `@Lock` 조회 쿼리로 변경 | 재고 1개 테스트 실패. 늦게 온 쪽이 재고 부족 예외가 아니라 `shopping_product_stock_check` 제약 위반으로 실패 |
| 발행 시점을 `AFTER_COMMIT`에서 `BEFORE_COMMIT`으로 변경 | 커밋 후 발행 테스트 실패. 발행 시점에 다른 연결에서 주문이 조회되지 않음 |
| 작업의 pending 재검사 제거 | 같은 작업 두 번 실행 테스트 실패. 재고가 두 번 차감됨 |
| 토큰의 `token_type` 검사 제거 | 인증 테스트 실패. refresh 토큰으로 주문 목록이 200 |
| 주문 상세에서 본인 주문인지 확인하는 조건 제거 | 조회 테스트 실패. 다른 사용자 토큰으로 남의 주문이 200 |
| 주문 접수에서 비활성 장바구니 거부 제거 | 동시 주문 테스트 실패. 같은 장바구니로 주문 2건 |
| 락을 기다린 요청의 멱등 응답 제거(Django와 같은 동작) | 동시 주문 테스트 2개 실패. 늦은 요청이 400 |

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
8. **`task_id` 없음.** Django는 202 응답에 Celery 작업 ID를 넣습니다. 이 프로젝트는 스레드 풀에 넘기므로 작업 ID가 없어 이 필드를 뺐습니다.
9. **목록 정렬.** Django는 `created_at`만으로 정렬해 같은 시각의 주문은 페이지마다 순서가 달라질 수 있습니다. 이 프로젝트는 같은 시각이면 id로 정렬합니다.
10. **401 응답 문구.** 토큰이 없을 때는 DRF와 같은 문구이고, 토큰이 거부될 때는 거부 사유(서명, 만료, 사용자 없음 등)를 그대로 적습니다. simplejwt의 문구와 응답 형식(`code`, `messages`)은 옮기지 않았습니다.
11. **같은 장바구니로 동시에 들어온 두 번째 요청.** Django는 400, 이 프로젝트는 첫 요청의 주문을 200으로 반환합니다. 아래 "옮기면서 고친 동작"에 경위를 적었습니다.
12. **`use_points`.** Django는 100 이상이면 포인트를 차감합니다. 이 프로젝트는 포인트를 옮기지 않았으므로 0이 아니면 400으로 거절합니다. 무시하고 주문을 받으면 할인을 요청한 사용자에게 전액이 청구되기 때문입니다.

Django와 같게 옮긴 동작: 비동기 작업에서 두 번째 이후 상품의 재고가 부족하면, 앞에서 만든 주문 항목이 failed 주문에 포함된 상태로 커밋됩니다(차감한 재고는 원복).

## 옮기면서 고친 동작

**같은 장바구니로 동시에 두 번 주문하면 Django는 늦게 온 요청에 400을 반환합니다.** 주문은 1건만 생기므로 데이터 문제는 아니고 응답 코드 문제입니다. 사용자가 주문 버튼을 두 번 누르면 주문은 접수됐는데 화면에는 오류가 뜰 수 있습니다.

원인: Django 뷰는 재전송을 멱등 응답(200, 진행 중인 최근 주문)으로 처리하는데, 오류 문구에 "장바구니가 비어있습니다"가 있을 때만 그렇게 합니다. 천천히 다시 보낸 요청은 장바구니 검사에서 이미 비활성인 장바구니를 만나 이 문구가 나오므로 200입니다. 두 요청이 모두 장바구니 검사를 통과한 뒤 늦은 쪽이 장바구니 락을 기다리면, 락을 얻은 뒤 비활성 장바구니를 만나 서비스가 "이미 주문이 진행 중이거나 완료된 장바구니입니다."를 던집니다. 시리얼라이저가 이 오류를 `ValidationError`로 바꾸고, 뷰는 이 문구를 멱등 대상으로 보지 않아 400이 됩니다. 뷰의 `except OrderServiceError` 분기 주석에는 "이미 처리 중이면 최근 주문 반환"이라고 적혀 있지만, 주문 생성에서는 시리얼라이저가 오류 종류를 먼저 바꾸므로 이 분기가 실행되지 않습니다.

처음에는 Django와 같게 옮겼고, 동시 주문 테스트 5회에서 5회 모두 400이 나왔습니다. 원래 의도(뷰 주석)가 200이고, 원본 저장소에서 주문 생성의 이 400을 따로 처리하는 코드를 찾지 못해서(화면 코드는 결제 테스트 페이지뿐이고, 부하 테스트의 중복 요청 시나리오는 결제 API 대상) 이식하면서 고쳤습니다. `OrderController.create`가 `CartAlreadyOrderedException`을 받으면 진행 중인 최근 주문을 200으로 반환합니다. 진행 중인 주문이 없으면 Django처럼 400입니다.

테스트 두 개가 이 동작을 고정합니다. 타이밍에 맡긴 동시 요청 5회, 그리고 다른 연결에서 장바구니 행 락을 잡아 두 요청이 모두 검사를 통과한 뒤 락을 기다리게 만든 경우입니다. 수정을 빼면 두 테스트 모두 400으로 실패합니다.

## 실행

```
DJANGO_SECRET_KEY=<Django의 SECRET_KEY> ./gradlew bootRun
```

Django와 같은 데이터베이스를 쓰므로 `spring.datasource.*`도 Django 데이터베이스로 지정합니다. `DJANGO_SECRET_KEY`가 없으면 시작하지 않습니다.

## Windows에서 실행

Docker Desktop이 `\\.\pipe\docker_engine` 대신 `dockerDesktopLinuxEngine` 파이프만 여는 환경에서는 Testcontainers가 Docker를 찾지 못합니다. `~/.testcontainers.properties`에 다음 한 줄을 추가합니다.

```
docker.host=npipe:////./pipe/dockerDesktopLinuxEngine
```
