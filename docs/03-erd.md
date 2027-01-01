# 03. ERD (서비스별 DB 분리)

MSA 원칙에 따라 각 서비스가 자기 DB 만 소유한다. 유저 정보는 Kafka `user.created` / `user.updated` / `user.deleted` 이벤트로 각 서비스의 로컬 `users` 테이블에 동기화된다.

```
db_api          ← User
db_reservation  ← UserSync, Merchant, Resource, AvailableTime, Reservation, DailyMerchantStats, Review (review 서비스 소유, DB만 공유)
db_payment      ← UserSync, Payment
db_notification ← UserSync, Notification
```

> `Review`는 review 서비스가 소유하는 테이블이지만 별도 DB를 만들지 않고 `db_reservation`을 reservation 서비스와 공유한다. review 서비스는 이 테이블에만 쓰기 권한이 있고, `Merchant`/`Reservation`/`Resource`는 읽기 전용으로만 조회한다.

> `DailyMerchantStats`는 batch 모듈이 매일 새벽 1시 배치로 집계/저장하고, reservation 서비스는 조회만 한다. batch 도 별도 DB 없이 `db_reservation`을 공유한다.

> 다른 서비스 도메인의 식별자(예: `user_id`, `resource_id`)는 단순 BIGINT 컬럼으로 보유한다. **FK 제약은 걸지 않는다** — 물리적으로 다른 DB이기 때문.

---

## BaseEntity (공통 — core 라이브러리)

모든 테이블은 BaseEntity 를 상속받아 created_at, updated_at 을 자동으로 포함한다.

```java
@MappedSuperclass
@EntityListeners(AuditingEntityListener.class)
public abstract class BaseEntity {

    @CreatedDate
    @Column(updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    private LocalDateTime updatedAt;
}
```

---

## db_api (api 서비스 소유)

### User (예약자 / 일반 사용자)
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK |
| name | VARCHAR | 이름 |
| email | VARCHAR | 이메일 (UNIQUE) |
| phone | VARCHAR | 전화번호 |
| password | VARCHAR | bcrypt 해시 |
| role | ENUM | USER / MERCHANT / ADMIN |
| created_at | DATETIME | |
| updated_at | DATETIME | |

> `role` 은 JWT 클레임에 포함되어 각 서비스로 전파됨.

---

## db_reservation (reservation 서비스 소유)

### UserSync (유저 동기화 캐시)
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK — db_api.User.id 그대로 사용 (AUTO_INCREMENT X) |
| name | VARCHAR | 이름 |
| email | VARCHAR | 이메일 |
| phone | VARCHAR | 전화번호 |
| created_at | DATETIME | |
| updated_at | DATETIME | |

> `user.created` / `user.updated` / `user.deleted` Kafka 이벤트로 동기화. 예약 목록 조회 시 예약자 이름 표시에 사용.

### Merchant (업체/호스트)
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK |
| user_id | BIGINT | db_api.User.id (FK X) — 업체 운영자 계정 |
| name | VARCHAR | 업체명 |
| phone | VARCHAR | 전화번호 |
| type | ENUM | PENSION / CLASS / FACILITY |
| created_at | DATETIME | |
| updated_at | DATETIME | |

> 한 User 가 여러 Merchant 를 소유할 수 있음 (1:N). 다른 서비스 DB 이므로 FK 없이 user_id 를 BIGINT 로 보유.

### Resource (예약 대상)
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK |
| merchant_id | BIGINT | FK → Merchant |
| name | VARCHAR | 대상명 |
| description | TEXT | 설명 |
| price | BIGINT | 가격 |
| max_capacity | INT | 최대 수용 인원 |
| created_at | DATETIME | |
| updated_at | DATETIME | |

### AvailableTime (예약 가능 시간대)
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK |
| resource_id | BIGINT | FK → Resource |
| start_time | DATETIME | 시작 시간 |
| end_time | DATETIME | 종료 시간 |
| status | ENUM | OPEN / BLOCKED |
| created_at | DATETIME | |
| updated_at | DATETIME | |

> AvailableTime.status 는 운영자가 임의로 시간대를 막을 때(`BLOCKED`) 사용. 실제 예약 점유는 Reservation 으로 판단.
> reservation 서비스가 Merchant/Resource/AvailableTime 을 직접 소유하므로 cross-service REST 검증 불필요.

### Reservation
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK |
| available_time_id | BIGINT | FK → AvailableTime |
| user_id | BIGINT | db_api.User.id (FK X) |
| resource_id | BIGINT | FK → Resource |
| resource_name | VARCHAR | 예약 시점의 설비명 snapshot |
| start_time | DATETIME | 예약 시작 |
| end_time | DATETIME | 예약 종료 |
| status | ENUM | PENDING / CONFIRMED / CANCELLED |
| head_count | INT | 인원 수 |
| amount | BIGINT | **예약 시점의 가격 snapshot** (불변, 청구 기준값) |
| reminder_sent_at | DATETIME | nullable — 리마인더 발송 전에는 NULL, 발송 후 영구히 채워짐(재발송 없음) |
| created_at | DATETIME | |
| updated_at | DATETIME | |

> INDEX: `(resource_id, start_time, end_time)` — 시간 겹침 쿼리 성능
> INDEX: `(user_id)` — 내 예약 조회
>
> **`Reservation.amount` vs `Payment.amount` 역할 구분**
> - `Reservation.amount`: 예약 시점에 api 의 Resource.price 를 복사 (snapshot). 청구 기준이 되는 **약속된 가격**. Resource.price 가 나중에 바뀌어도 영향 없음.
> - `Payment.amount`: 실제 결제 시도된 금액. 보통은 `Reservation.amount` 와 동일하지만, 부분 결제/할인 적용 등으로 달라질 수 있는 **결제 사실값**.

### DailyMerchantStats (업체 일별 예약 통계 — batch 모듈이 집계)
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK |
| stat_date | DATE | 집계 대상 일자 |
| merchant_id | BIGINT | FK → Merchant |
| confirmed_count | INT | 해당일 CONFIRMED 예약 건수 |
| cancelled_count | INT | 해당일 CANCELLED 예약 건수 |
| total_revenue | BIGINT | 해당일 CONFIRMED 예약 매출 합계 |

> UNIQUE: `(stat_date, merchant_id)`. batch 모듈의 `dailyMerchantStatsJob`이 매일 새벽 1시 전일자 데이터를 집계해 저장하고, reservation 서비스는 `GET /api/v1/merchants/{merchantId}/stats/daily` 로 조회만 한다.

### Review (review 서비스 소유 — `db_reservation` 공유)
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK |
| reservation_id | BIGINT | Reservation.id (FK X), UNIQUE — 예약 1건당 리뷰 1개 |
| merchant_id | BIGINT | Merchant.id (FK X) — 작성 시점에 조회한 snapshot |
| user_id | BIGINT | db_api.User.id (FK X) — 작성자 |
| content | TEXT | 코멘트 (별점 없음) |
| created_at | DATETIME | |
| updated_at | DATETIME | |

> `Reservation`이 이후 `CANCELLED` 되어도 리뷰는 그대로 유지된다 (별도 이벤트 구독 없음).

---

## db_payment (payment 서비스 소유)

### UserSync (유저 동기화 캐시)
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK — db_api.User.id 그대로 사용 (AUTO_INCREMENT X) |
| name | VARCHAR | 이름 |
| email | VARCHAR | 이메일 |
| phone | VARCHAR | 전화번호 |
| created_at | DATETIME | |
| updated_at | DATETIME | |

> `user.created` / `user.updated` / `user.deleted` Kafka 이벤트로 동기화.

### Payment
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK |
| reservation_id | BIGINT | db_reservation.Reservation.id (FK X), UNIQUE |
| user_id | BIGINT | db_api.User.id (FK X) |
| amount | BIGINT | **실제 결제 시도/완료된 금액** (Reservation.amount 와 같지 않을 수 있음 — 할인/부분 결제 등) |
| status | ENUM | PENDING / COMPLETED / FAILED / REFUNDED |
| paid_at | DATETIME | 결제 시각 |
| failed_reason | VARCHAR | 실패 사유 (nullable) |
| pg_transaction_id | VARCHAR | Mock PG 승인 거래 ID (nullable) |
| created_at | DATETIME | |
| updated_at | DATETIME | |

---

## db_notification (notification 서비스 소유)

### UserSync (유저 동기화 캐시)
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK — db_api.User.id 그대로 사용 (AUTO_INCREMENT X) |
| name | VARCHAR | 이름 |
| email | VARCHAR | 이메일 |
| phone | VARCHAR | 전화번호 |
| created_at | DATETIME | |
| updated_at | DATETIME | |

> `user.created` / `user.updated` / `user.deleted` Kafka 이벤트로 동기화. 알림 발송 시 이메일/전화번호 조회에 사용.

### Notification
| 컬럼 | 타입 | 설명 |
|------|------|------|
| id | BIGINT | PK |
| user_id | BIGINT | db_api.User.id (FK X) |
| reservation_id | BIGINT | db_reservation.Reservation.id (FK X), nullable — ADMIN_MESSAGE 는 예약과 무관 |
| message | TEXT | 메시지 본문 (nullable) — 주로 ADMIN_MESSAGE 에 사용 |
| type | ENUM | CONFIRMED / CANCELLED / ADMIN_MESSAGE |
| channel | ENUM | EMAIL / SMS / KAKAO / LOG |
| status | ENUM | SENT / FAILED |
| sent_at | DATETIME | |
| read_at | DATETIME | nullable — 읽음 처리 전에는 NULL |
| created_at | DATETIME | |
| updated_at | DATETIME | |

> UNIQUE: `(reservation_id, type)` — 동일 예약에 같은 타입의 알림 중복 저장 방지.

---

## 도메인 간 관계 (논리적)

물리적 FK 가 아닌 논리적 참조 관계.

```
User (api)
  └─ 1:N → Reservation (reservation)
  └─ 1:N → Payment (payment)
  └─ 1:N → Notification (notification)
  └─ 1:N → Merchant (reservation)

Merchant (reservation)
  └─ 1:N → Resource (reservation)
  └─ 1:N → DailyMerchantStats (reservation, batch 가 집계)

Resource (reservation)
  └─ 1:N → AvailableTime (reservation)
  └─ 1:N → Reservation (reservation)

Reservation (reservation)
  └─ 1:1 → Payment (payment)
  └─ 1:N → Notification (notification)
  └─ 1:1(optional) → Review (review)
```

---

## 상태 전이

### Reservation Status
```
PENDING → CONFIRMED             (payment.completed 이벤트 수신 시)
PENDING → CANCELLED             (payment.failed 이벤트 수신 시)
PENDING → CANCELLED             (batch: booking.batch.pending-expiry-minutes 경과 시 자동 만료, 기본 10분 — 재시도 없음)
PENDING/CONFIRMED → CANCELLED   (사용자/관리자 취소 요청 시 — `Reservation.cancel()`에 상태 가드 없음, PENDING도 바로 취소 가능)
```

> `CANCELLED`는 최종 상태다. 취소·만료된 예약은 `payment.completed`가 늦게 도착해도 확정하지 않으며(결제는 남으므로 환불 필요), 수동 확정은 409 RSV_009로 거절한다.

> `findOverlapping()`은 `CANCELLED`가 아닌 모든 예약(PENDING 포함)의 `head_count`를 점유량으로 합산한다 — 결제 대기 중인 PENDING도 정원을 차지한다(오버셀링 방지 목적). 자세한 동작은 `06-2-module-reservation.md` 참고.

### Payment Status
```
PENDING → COMPLETED  (Mock 결제 성공)
PENDING → FAILED     (Mock 결제 실패)
COMPLETED → REFUNDED (환불)
```
