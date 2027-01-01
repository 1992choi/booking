# 04. API 명세

각 endpoint 가 어느 서비스에 속하는지 표기한다. 클라이언트는 ALB/Gateway 를 거쳐 path 기반으로 라우팅된 서비스에 도달한다.

> api/reservation/payment/notification은 springdoc-openapi로 Swagger UI(`/swagger-ui.html`)와 OpenAPI 스펙(`/v3/api-docs`)을 실행 중인 코드 기준으로 제공한다(접근 자체는 인증 없이 가능). `core`가 JWT Bearer 시큐리티 스킴을 전역 등록해두어 Swagger UI 우측 상단 **Authorize**에 토큰만 넣으면 인증 필요한 API도 바로 호출해볼 수 있다(사용법은 `README.md` 참고). 이 문서는 서비스 소유권 등 코드에서 안 드러나는 맥락 위주로 보고, 엔드포인트 요청/응답 상세는 Swagger UI를 참고.

| Path 패턴 | 라우팅 대상 서비스 |
|-----------|---------------------|
| `/api/v1/auth/**`, `/api/v1/users/**` | api |
| `/api/v1/admin/users/**` | api |
| `/api/v1/merchants/**`, `/api/v1/resources/**`, `/api/v1/available-times/**` | reservation |
| `/api/v1/reservations/**` | reservation |
| `/api/v1/admin/reservations/**` | reservation |
| `/api/v1/payments/**` | payment |
| `/api/v1/notifications/**` | notification |
| `/api/v1/reviews/**` | review |

> pg 서버(`localhost:8090`)는 ALB 뒤에 없는 독립 서버다. payment 서비스가 내부적으로 직접 호출하며, 외부 클라이언트는 접근하지 않는다.

---

## 공통

### Base URL
```
http://localhost/api/v1   (로컬: ALB 없이 각 포트 직접)
```

### 응답 정책

- **성공**: 적절한 2xx + DTO 직접 반환 (envelope 없음)
  ```json
  { "userId": 1, "email": "hong@example.com", "name": "홍길동" }
  ```
- **실패**: 적절한 4xx/5xx + RFC 9457 `application/problem+json`
  ```json
  {
    "type": "about:blank",
    "title": "Conflict",
    "status": 409,
    "detail": "이미 예약된 시간대입니다.",
    "code": "RSV_001",
    "instance": "/api/v1/reservations"
  }
  ```

### 에러 코드

| code | HTTP | 설명 | 정의 위치 |
|------|------|------|------------|
| AUTH_001 | 401 | 인증 실패 | core (CommonErrorCode) |
| AUTH_002 | 403 | 권한 없음 | core |
| COMMON_001 | 404 | 리소스 없음 | core |
| COMMON_400 | 400 | 잘못된 요청 | core |
| COMMON_500 | 500 | 서버 오류 | core |
| API_001 | 409 | 이메일 중복 | api |
| API_002 | 401 | 이메일/비밀번호 불일치 | api |
| API_003 | 429 | 요청 횟수 초과 | api |
| API_004 | 503 | 알림 서비스 일시 불가 (서킷 오픈) | api |
| API_005 | 503 | AI 어시스턴트(LiteLLM) 일시 불가 (서킷 오픈) | api |
| RSV_001 | 409 | 시간대 중복 | reservation |
| RSV_002 | 409 | 동시 요청 락 실패 | reservation |
| RSV_003 | 422 | 인원 초과 (max_capacity) | reservation |
| RSV_004 | 404 | 예약 없음 | reservation |
| RSV_005 | 403 | 본인 예약 아님 | reservation |
| RSV_006 | 404 | 업체 없음 | reservation |
| RSV_007 | 404 | 예약 대상 없음 | reservation |
| RSV_008 | 404 | 가능 시간 없음 | reservation |
| RSV_009 | 409 | 이미 취소된 예약 | reservation |
| PAY_001 | 422 | 결제 실패 (비즈니스 결과) | payment |
| PAY_002 | 409 | 환불 불가 상태 | payment |
| PAY_003 | 404 | 결제 내역 없음 | payment |
| PAY_004 | 422 | 환불 처리 실패 | payment |
| REVIEW_001 | 404 | 리뷰 없음 | review |
| REVIEW_002 | 403 | 본인 리뷰 아님 | review |
| REVIEW_003 | 409 | 이미 리뷰 작성됨 | review |
| REVIEW_004 | 422 | 예약이 CONFIRMED 상태 아님 | review |

> 결제 실패는 5xx(서버 오류) 가 아니라 422(처리 가능하나 비즈니스 룰로 거절). 클라이언트가 인지하고 재시도/안내해야 함.

---

## 인증 API (api 서비스)

### 회원가입
```
POST /api/v1/auth/signup

Request:
{
  "name": "홍길동",
  "email": "hong@example.com",
  "password": "password123",
  "phone": "010-1234-5678"
}

Response 201:
{
  "id": 1,
  "name": "홍길동",
  "email": "hong@example.com",
  "phone": "010-1234-5678",
  "role": "USER",
  "createdAt": "2026-05-01T10:00:00"
}
```

> 응답은 `UserResponse`를 그대로 반환한다(`GET /api/v1/users/me`와 동일한 형식).

### 로그인
```
POST /api/v1/auth/login

Request:
{
  "email": "hong@example.com",
  "password": "password123"
}

Response 200:
{
  "accessToken": "eyJhbGci...",
  "refreshToken": "eyJhbGci...",
  "expiresIn": 3600
}
```

> refreshToken은 Stateless JWT (type=refresh claim). 로그아웃 시 JTI를 Redis 블랙리스트에 등록 (TTL = refresh token 잔여 만료 시간).

### 토큰 갱신
```
POST /api/v1/auth/refresh

Request:
{
  "refreshToken": "eyJhbGci..."
}

Response 200:
{
  "accessToken": "eyJhbGci...",
  "expiresIn": 3600
}

Error 401 (refresh token이 유효하지 않거나 access token을 사용한 경우):
{
  "status": 401,
  "code": "AUTH_001"
}
```

### 로그아웃
```
POST /api/v1/auth/logout

Request:
{
  "refreshToken": "eyJhbGci..."
}

Response 204 (No Content)
```

> 유효하지 않거나 이미 만료된 토큰도 204 반환 (멱등성 보장). refresh token의 JTI를 Redis 블랙리스트에 등록.

---

## 유저 API (api 서비스)

### 내 정보 조회
```
GET /api/v1/users/me
Authorization: Bearer {jwt}

Response 200:
{
  "id": 1,
  "name": "홍길동",
  "email": "hong@example.com",
  "phone": "010-1234-5678",
  "role": "USER",
  "createdAt": "2026-05-01T10:00:00"
}
```

### 내 정보 수정
```
PUT /api/v1/users/me
Authorization: Bearer {jwt}

Request:
{
  "name": "홍길순",
  "phone": "010-9999-8888"
}

Response 200:
{
  "id": 1,
  "name": "홍길순",
  "email": "hong@example.com",
  "phone": "010-9999-8888",
  "role": "USER",
  "createdAt": "2026-05-01T10:00:00"
}
```

> 수정 성공 시 `user.updated` Kafka 이벤트 발행 → 각 서비스의 로컬 users 테이블 동기화.

### 회원 탈퇴
```
DELETE /api/v1/users/me
Authorization: Bearer {jwt}

Response 204 (No Content)
```

> 탈퇴 성공 시 `user.deleted` Kafka 이벤트 발행 → 각 서비스의 로컬 users 테이블에서 삭제.

---

## 관리자 유저 API (api 서비스)

ADMIN 역할이 있는 JWT 필요. 비인가 시 403 반환.

### 유저 목록 조회
```
GET /api/v1/admin/users?role={USER|MERCHANT|ADMIN}
Authorization: Bearer {jwt}  (ADMIN 역할)

Response 200:
[
  {
    "id": 1,
    "name": "홍길동",
    "email": "hong@example.com",
    "phone": "010-1234-5678",
    "role": "USER",
    "createdAt": "2026-05-01T10:00:00"
  }
]

Error 403 (AUTH_002): ADMIN 역할이 아닌 경우
Error 400 (COMMON_400): role 값이 유효하지 않은 경우
```

### 유저에게 메시지 발송
```
POST /api/v1/admin/users/{userId}/message
Authorization: Bearer {jwt}  (ADMIN 역할)

Request:
{
  "message": "안녕하세요, 공지사항입니다."
}

Response 204 (No Content)

Error 503 (API_004): 서킷브레이커 OPEN 상태 — notification 서비스 호출 차단됨
```

> api 서비스가 notification 서비스에 HTTP(`POST /api/v1/internal/messages`)로 발송을 위임한다.
> notification 서비스는 발송 결과를 `notifications` 테이블에 `ADMIN_MESSAGE` 타입으로 저장한다.

> `role` 쿼리 파라미터를 생략하면 전체 유저 반환. `USER`, `MERCHANT`, `ADMIN` 중 하나를 지정하면 해당 역할만 필터링.

---

## AI 어시스턴트 API (api 서비스)

### 사용법 안내 챗봇

```
POST /api/v1/assistant/chat
Authorization: Bearer {jwt}

Request:
{
  "message": "예약은 어떻게 취소해?",
  "history": [
    { "role": "user", "content": "이전 질문" },
    { "role": "assistant", "content": "이전 답변" }
  ]
}

Response 200:
{
  "reply": "내 예약 목록(/my/reservations)에서 취소할 수 있어요."
}

Error 503 (API_005): LiteLLM 게이트웨이 서킷브레이커 OPEN 상태 — AI 어시스턴트 호출 차단됨
```

> `history`는 선택이며, 이전 대화 턴을 프론트가 매 요청에 함께 보낸다(서버는 대화 기록을 영속화하지 않음). `role`은 `"user"`/`"assistant"` 중 하나.
> api 서비스가 LiteLLM 게이트웨이(OpenAI 호환 `POST /chat/completions`)에 위임하며, LiteLLM이 Claude(Anthropic) 또는 로컬 Ollama 모델로 라우팅한다. 모델이 필요하면 tool-use로 `get_my_reservations`(본인 예약 조회)·`find_recent_reservation_error`(본인의 최근 예약 실패 원인 조회)를 호출해 실데이터 기반으로 답변한다. **호출자가 ADMIN이면** 추가로 `run_sql`(DB에 SELECT 전용 임의 쿼리)·`run_logql`(Loki에 범위 제한 없는 임의 LogQL)도 사용 가능 — CS 상담용, USER/MERCHANT에게는 이 두 tool의 존재 자체가 노출되지 않음. 설계는 `docs/99-backlog.md`의 "AI 사용법 안내 챗봇" 참고.

---

## Merchant API (reservation 서비스)

### 업체 등록
```
POST /api/v1/merchants
Authorization: Bearer {jwt}

Request:
{
  "name": "한옥 펜션",
  "phone": "010-1234-5678",
  "type": "PENSION"
}

Response 201:
{
  "id": 1,
  "userId": 10,
  "name": "한옥 펜션",
  "phone": "010-1234-5678",
  "type": "PENSION",
  "createdAt": "2026-05-01T10:00:00"
}
```

> 한 User 가 여러 업체를 등록할 수 있음 (1:N). 중복 등록 제한 없음.

### 내 업체 목록 조회
```
GET /api/v1/merchants/me
Authorization: Bearer {jwt}

Response 200:
[
  {
    "id": 1,
    "userId": 10,
    "name": "한옥 펜션",
    "phone": "010-1234-5678",
    "type": "PENSION",
    "createdAt": "2026-05-01T10:00:00"
  }
]
```

### 전체 업체 목록 조회
```
GET /api/v1/merchants?type=PENSION&page=0&size=10

- type: PENSION/CLASS/FACILITY (생략 시 전체 조회)

Response 200:
{
  "content": [
    {
      "id": 1,
      "name": "한옥 펜션",
      "type": "PENSION"
    }
  ],
  "page": 0,
  "size": 10,
  "totalElements": 1,
  "totalPages": 1
}
```

### 업체 상세 조회
```
GET /api/v1/merchants/{merchantId}

Response 200:
{
  "id": 1,
  "name": "한옥 펜션",
  "type": "PENSION",
  "resources": []
}
```

### 업체 수정
```
PUT /api/v1/merchants/{merchantId}
Authorization: Bearer {jwt}

Request:
{
  "name": "한옥 펜션 (리뉴얼)",
  "phone": "010-9999-8888",
  "type": "PENSION"
}

Response 200:
{
  "id": 1,
  "userId": 10,
  "name": "한옥 펜션 (리뉴얼)",
  "phone": "010-9999-8888",
  "type": "PENSION",
  "createdAt": "2026-05-01T10:00:00"
}

Error 403: 본인 소유가 아닌 업체 수정 시도
Error 404 (RSV_006): 업체 없음
```

### 업체별 예약 목록 조회
```
GET /api/v1/merchants/{merchantId}/reservations?status=CONFIRMED&page=0&size=10
Authorization: Bearer {jwt}  (해당 업체 소유자만 가능)

Response 200:
{
  "content": [
    {
      "id": 1,
      "status": "CONFIRMED",
      "resourceName": "별채 A",
      "startTime": "2026-05-01T14:00:00",
      "endTime": "2026-05-01T15:00:00",
      "headCount": 2,
      "amount": 150000,
      "userId": 10,
      "userName": "홍길동"
    }
  ],
  "page": 0,
  "size": 10,
  "totalElements": 1,
  "totalPages": 1
}

Error 403 (AUTH_002): 본인 소유 업체가 아닌 경우
Error 404 (RSV_006): 업체 없음
```

> reservation 서비스가 merchantId 로 resourceId 목록을 조회한 뒤 직접 예약 목록을 반환. 리소스가 없으면 빈 페이지를 반환. 응답은 `AdminReservationResponse`(관리자 예약 API와 동일한 DTO) — `userName`은 `UserSync`에서 조회해 채운다.

### 업체 일별 통계 조회
```
GET /api/v1/merchants/{merchantId}/stats/daily?year=2026&month=5
Authorization: Bearer {jwt}  (해당 업체 소유자만 가능)

Response 200:
[
  {
    "statDate": "2026-05-01",
    "confirmedCount": 3,
    "cancelledCount": 1,
    "totalRevenue": 450000
  }
]

Error 403 (AUTH_002): 본인 소유 업체가 아닌 경우
Error 404 (RSV_006): 업체 없음
```

> `daily_merchant_stats`는 batch 모듈이 매일 새벽 1시 배치로 전일자 데이터를 집계해 저장한 결과이며, 이 API 는 조회만 한다.

---

## Resource API (reservation 서비스)

### 예약 대상 등록
```
POST /api/v1/merchants/{merchantId}/resources

Request:
{
  "name": "별채 A",
  "description": "2인실 독채",
  "price": 150000,
  "maxCapacity": 2
}

Response 201:
{
  "id": 1,
  "merchantId": 1,
  "name": "별채 A",
  "description": "2인실 독채",
  "price": 150000,
  "maxCapacity": 2
}
```

### 가능 시간 등록
```
POST /api/v1/resources/{resourceId}/available-times

Request:
{
  "startTime": "2026-05-01T14:00:00",
  "endTime": "2026-05-01T15:00:00"
}

Response 201:
{
  "id": 1,
  "startTime": "2026-05-01T14:00:00",
  "endTime": "2026-05-01T15:00:00",
  "status": "OPEN"
}
```

### 예약 대상 수정
```
PUT /api/v1/resources/{resourceId}
Authorization: Bearer {jwt}  (업체 소유자(MERCHANT 역할)만 가능 — 본인 소유 resource)

Request:
{
  "name": "별채 B",
  "description": "리모델링 완료",
  "price": 200000,
  "maxCapacity": 4
}

Response 200:
{
  "id": 1,
  "merchantId": 1,
  "name": "별채 B",
  "description": "리모델링 완료",
  "price": 200000,
  "maxCapacity": 4
}

Error 403: 본인 소유가 아닌 resource 수정 시도
```

### 예약 대상 삭제
```
DELETE /api/v1/resources/{resourceId}
Authorization: Bearer {jwt}  (업체 소유자(MERCHANT 역할)만 가능 — 본인 소유 resource)

Response 204

Error 403: 본인 소유가 아닌 resource 삭제 시도
```

### 가능 시간 수정
```
PUT /api/v1/available-times/{id}
Authorization: Bearer {jwt}  (업체 소유자(MERCHANT 역할)만 가능 — 본인 소유 resource)

Request:
{
  "startTime": "2026-05-01T15:00:00",
  "endTime": "2026-05-01T16:00:00"
}

Response 200:
{
  "id": 1,
  "startTime": "2026-05-01T15:00:00",
  "endTime": "2026-05-01T16:00:00",
  "status": "OPEN"
}

Error 403: 본인 소유가 아닌 resource 의 가능 시간 수정 시도
Error 404 (RSV_008): 가능 시간 없음
```

### 가능 시간 삭제
```
DELETE /api/v1/available-times/{id}
Authorization: Bearer {jwt}  (업체 소유자(MERCHANT 역할)만 가능 — 본인 소유 resource)

Response 204

Error 403: 본인 소유가 아닌 resource 의 가능 시간 삭제 시도
Error 404 (RSV_008): 가능 시간 없음
```

### 가능 시간 조회
```
GET /api/v1/resources/{resourceId}/available-times?date=2026-05-01

Response 200:
[
  {
    "id": 1,
    "startTime": "2026-05-01T14:00:00",
    "endTime": "2026-05-01T15:00:00",
    "status": "OPEN"
  }
]
```

---

## Reservation API (reservation 서비스)

### 예약 요청 (핵심 — 동시성 처리)
```
POST /api/v1/reservations
Authorization: Bearer {jwt}
Idempotency-Key: {임의의 고유 문자열}  (선택 — 동일 키로 재요청 시 재생성 없이 기존 응답 반환, TTL 10분)

Request:
{
  "resourceId": 1,
  "availableTimeIds": [1, 2],
  "headCount": 2
}

Response 201 (슬롯당 1개 생성, 배열 반환):
[
  {
    "id": 1,
    "status": "PENDING",
    "resourceName": "별채 A",
    "startTime": "2026-05-01T14:00:00",
    "endTime": "2026-05-01T15:00:00",
    "headCount": 2,
    "amount": 150000,
    "userId": 10
  }
]

Error 409 (application/problem+json):
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "이미 예약된 시간대입니다.",
  "code": "RSV_001"
}
```

> reservation 서비스가 Resource/AvailableTime 을 직접 소유하므로 cross-service 검증 호출 없이 로컬 DB 조회로 resource 검증 (가격, max_capacity) 및 슬롯 상태 확인.

### 예약 상세 조회
```
GET /api/v1/reservations/{reservationId}

Response 200:
{
  "id": 1,
  "status": "CONFIRMED",
  "resourceName": "별채 A",
  "startTime": "2026-05-01T14:00:00",
  "endTime": "2026-05-01T15:00:00",
  "headCount": 2,
  "amount": 150000,
  "userId": 10
}
```

> 예약한 본인만 조회할 수 있다. 아니면 403 AUTH_002.
>
> 결제 정보가 함께 필요하면 클라이언트가 `/payments/{reservationId}` 를 별도 호출. 서비스 간 합성을 reservation 에서 하지 않음 (BFF 또는 클라이언트 책임).

### 내 예약 목록
```
GET /api/v1/reservations/me?status=CONFIRMED&page=0&size=10

Response 200:
{
  "content": [
    {
      "id": 1,
      "status": "CONFIRMED",
      "resourceName": "별채 A",
      "startTime": "2026-05-01T14:00:00",
      "endTime": "2026-05-01T15:00:00",
      "headCount": 2,
      "amount": 150000,
      "userId": 10
    }
  ],
  "page": 0,
  "size": 10,
  "totalElements": 5,
  "totalPages": 1
}
```

> 목록 항목은 `ReservationResponse`(상세 조회·예약 요청과 동일한 DTO) — 결제 정보와 `resourceId`/`createdAt`은 포함되지 않음. 결제 상세가 필요하면 `/payments/{reservationId}` 별도 호출.
> `resourceName` 은 예약 시점에 reservation 서비스가 로컬 Resource 에서 읽어 snapshot 으로 저장. 이후 Resource.name 이 변경되어도 불변.

### 예약 취소
```
PUT /api/v1/reservations/{reservationId}/cancel

Response 200:
{
  "id": 1,
  "status": "CANCELLED",
  "resourceName": "별채 A",
  "startTime": "2026-05-01T14:00:00",
  "endTime": "2026-05-01T15:00:00",
  "headCount": 2,
  "amount": 150000,
  "userId": 10
}
```

---

## Payment API (payment 서비스)

### 결제 내역 조회
```
GET /api/v1/payments/{reservationId}

Response 200:
{
  "id": 1,
  "reservationId": 1,
  "amount": 150000,
  "status": "COMPLETED",
  "paidAt": "2026-05-01T13:00:00"
}
```

> 결제한 본인만 조회할 수 있다. 아니면 403 AUTH_002.

### 환불 요청
```
POST /api/v1/payments/{reservationId}/refund

Response 200:
{
  "id": 1,
  "reservationId": 1,
  "amount": 150000,
  "status": "REFUNDED",
  "paidAt": "2026-05-01T13:00:00"
}

Error 409 (status 가 COMPLETED 가 아닐 때):
{
  "status": 409,
  "code": "PAY_002",
  "detail": "환불 가능 상태가 아닙니다."
}
```

> 결제한 본인만 환불할 수 있다. 아니면 403 AUTH_002.

---

## Review API (review 서비스)

별점 없음 — 텍스트 코멘트만 남기는 리뷰. `reservationId` 당 리뷰 1개만 작성 가능하며, 본인이 `CONFIRMED` 예약을 한 경우에만 작성할 수 있다.

### 리뷰 작성
```
POST /api/v1/reviews
Authorization: Bearer {jwt}

Request:
{
  "reservationId": 1,
  "content": "정말 좋았어요!"
}

Response 201:
{
  "id": 1,
  "reservationId": 1,
  "merchantId": 5,
  "userId": 2,
  "content": "정말 좋았어요!",
  "createdAt": "2026-05-01T14:00:00",
  "updatedAt": "2026-05-01T14:00:00"
}

Error 403 (AUTH_002): 본인 예약이 아닌 reservationId
Error 404 (COMMON_001): reservationId 에 해당하는 예약 없음
Error 409 (REVIEW_003): 이미 리뷰를 작성한 예약
Error 422 (REVIEW_004): 예약이 CONFIRMED 상태가 아님
```

> `merchantId`는 review 서비스가 `db_reservation`을 직접 읽기 전용 조회(`reservations.resource_id` → `resources.merchant_id`)해서 저장한 snapshot이다.

### 업체별 리뷰 목록
```
GET /api/v1/reviews?merchantId={id}

Response 200:
[
  {
    "id": 1,
    "reservationId": 1,
    "merchantId": 5,
    "userId": 2,
    "content": "정말 좋았어요!",
    "createdAt": "2026-05-01T14:00:00",
    "updatedAt": "2026-05-01T14:00:00"
  }
]
```

### 리뷰 수정
```
PATCH /api/v1/reviews/{reviewId}
Authorization: Bearer {jwt}  (작성자 본인만 가능)

Request:
{
  "content": "수정된 리뷰입니다"
}

Response 200:
{
  "id": 1,
  "reservationId": 1,
  "merchantId": 5,
  "userId": 2,
  "content": "수정된 리뷰입니다",
  "createdAt": "2026-05-01T14:00:00",
  "updatedAt": "2026-05-01T15:00:00"
}

Error 403 (REVIEW_002): 작성자 본인이 아님
Error 404 (REVIEW_001): 리뷰 없음
```

### 리뷰 삭제
```
DELETE /api/v1/reviews/{reviewId}
Authorization: Bearer {jwt}  (작성자 본인만 가능)

Response 204 (No Content)

Error 403 (REVIEW_002): 작성자 본인이 아님
Error 404 (REVIEW_001): 리뷰 없음
```

---

## 관리자 예약 API (reservation 서비스)

reservation 서비스가 직접 처리한다. MERCHANT 역할이 있는 JWT 필요.

### 캘린더 뷰
```
GET /api/v1/admin/reservations/calendar?year=2026&month=5
Authorization: Bearer {jwt}  (MERCHANT 역할)

Response 200:
{
  "2026-05-01": [
    {
      "reservationId": 1,
      "resourceName": "별채 A",
      "startTime": "14:00",
      "endTime": "15:00",
      "status": "CONFIRMED"
    }
  ]
}
```

### 예약 수동 확정
```
PUT /api/v1/admin/reservations/{reservationId}/confirm

Response 200:
{
  "id": 1,
  "status": "CONFIRMED",
  "resourceName": "별채 A",
  "startTime": "2026-05-01T14:00:00",
  "endTime": "2026-05-01T15:00:00",
  "headCount": 2,
  "amount": 150000,
  "userId": 10,
  "userName": "홍길동"
}
```

### 예약 취소 처리
```
PUT /api/v1/admin/reservations/{reservationId}/cancel

Response 200:
{
  "id": 1,
  "status": "CANCELLED",
  "resourceName": "별채 A",
  "startTime": "2026-05-01T14:00:00",
  "endTime": "2026-05-01T15:00:00",
  "headCount": 2,
  "amount": 150000,
  "userId": 10,
  "userName": "홍길동"
}
```

> 두 엔드포인트 모두 `AdminReservationResponse`를 반환한다(위 "업체별 예약 목록 조회"와 동일한 DTO).
> 본인이 소유한 업체의 예약만 처리할 수 있다. 아니면 403 AUTH_002.
> 이미 취소된 예약은 확정할 수 없다. 409 RSV_009.

---

## Notification API (notification 서비스)

### 내 알림 목록
```
GET /api/v1/notifications/me
Authorization: Bearer {jwt}

Response 200:
[
  {
    "id": 1,
    "reservationId": 1,
    "message": null,
    "type": "CONFIRMED",
    "channel": "LOG",
    "status": "SENT",
    "sentAt": "2026-05-01T14:00:00",
    "readAt": null
  }
]
```

> type: `CONFIRMED` / `CANCELLED` / `ADMIN_MESSAGE` / `REMINDER` (`ADMIN_MESSAGE`는 `reservationId` 없이 `message` 필드에 본문이 채워짐)
> channel: `EMAIL` / `SMS` / `KAKAO` / `LOG`
> status: `SENT` / `FAILED`
> readAt: 읽음 처리 전에는 `null`

### 알림 읽음 처리
```
PATCH /api/v1/notifications/{notificationId}/read
Authorization: Bearer {jwt}

Response 200
```

> 본인 소유 알림이 아니면 403, 존재하지 않으면 404.

### 실시간 알림 스트림 (SSE)
```
GET /api/v1/notifications/stream?token={accessToken}

Response: Content-Type: text/event-stream (연결 유지, 최대 30분)

event: notification
data: {"id":1,"reservationId":1,"message":null,"type":"CONFIRMED","channel":"LOG","status":"SENT","sentAt":"2026-05-01T14:00:00","readAt":null}
```

> 브라우저 `EventSource`는 커스텀 헤더를 지원하지 않아 JWT를 쿼리 파라미터로 받는다 — 이 엔드포인트만 Spring Security에서 `permitAll()`이고, 인증은 컨트롤러 안에서 `JwtVerifier`로 직접 수행한다.
> `data`의 페이로드는 `GET /api/v1/notifications/me` 응답의 원소 하나와 동일한 형식(`NotificationResponse`).
> `NotificationService.send()`/`sendAdminMessage()`가 알림을 저장한 트랜잭션이 커밋된 후(`@TransactionalEventListener(AFTER_COMMIT)`) 연결된 모든 세션(같은 유저의 여러 탭/기기 포함)에 push. 서버 재시작 시 누락된 이벤트를 다시 보내주는 기능은 없음(연결돼 있는 동안만 수신).

---

## Mock PG API (pg 서버 — payment 서비스 전용)

pg 서버는 외부 PG 시뮬레이션 용도다. payment 서비스만 호출하며, 인증 없이 동작한다. 요청의 20% 는 `402 Payment Required` 로 실패한다.

### 거래 승인
```
POST /pg/approve
Host: localhost:8090

Request:
{
  "transactionId": "pay-1",
  "amount": 50000
}

Response 200:
{
  "pgTransactionId": "PG-550e8400-e29b-...",
  "approvedAt": "2026-05-01T13:00:00"
}

Response 402 (20% 확률):
{
  "code": "TRANSACTION_DECLINED",
  "message": "잔액 부족"
}
```

> `transactionId`: payment 서비스 내부 식별자 (멱등성 참조용).
> `pgTransactionId`: pg 서버가 발급하는 PG 측 거래 ID. payment 서비스가 저장해 취소 시 사용.
> 실패 메시지 예: `잔액 부족`, `카드 한도 초과`, `카드 정지`, `일시적 오류`

### 거래 취소
```
POST /pg/cancel
Host: localhost:8090

Request:
{
  "pgTransactionId": "PG-550e8400-e29b-..."
}

Response 200:
{
  "pgTransactionId": "PG-550e8400-e29b-...",
  "cancelledAt": "2026-05-01T15:00:00"
}

Response 402 (20% 확률):
{
  "code": "TRANSACTION_DECLINED",
  "message": "취소 불가 거래"
}
```

> 실패 메시지 예: `취소 불가 거래`, `이미 취소된 거래`, `일시적 오류`

---

## 내부 API (서비스 간 호출 전용)

`/api/v1/internal/**` 는 외부 노출 X (보안 그룹 / Gateway 에서 차단). 인증 없이 서비스 간 직접 호출.

### api 서비스 내부 API

| Endpoint | 용도 |
|----------|------|
| `GET /api/v1/internal/users/{id}` | 사용자 정보 조회 |

### notification 서비스 내부 API

| Endpoint | 호출 서비스 | 용도 |
|----------|-------------|------|
| `POST /api/v1/internal/messages` | api | 관리자 메시지 발송 |
| `POST /api/v1/internal/dlt/{dltTopic}/replay` | 운영 도구(수동 호출) | DLT 토픽 메시지를 원본 토픽으로 재발행 |

```
POST /api/v1/internal/messages
Host: notification:8083

Request:
{
  "userId": 1,
  "message": "안녕하세요, 공지사항입니다."
}

Response 204 (No Content)
```

```
POST /api/v1/internal/dlt/{dltTopic}/replay
Host: notification:8083

Response 200:
{
  "dltTopic": "user.created-dlt",
  "replayedCount": 2
}
```

> `dltTopic`은 허용된 토픽명(`user.created-dlt`/`user.updated-dlt`/`user.deleted-dlt`/`payment.completed-dlt`/`reservation.cancelled-dlt`/`reservation.reminder-dlt`)만 받는다. 그 외는 400. 호출 시점에 토픽에 있던 메시지만 재발행하며, 재발행 후 다시 실패해 같은 DLT 토픽으로 돌아온 메시지는 이번 호출에서 쫓아가지 않는다(다음 호출에서 처리).
