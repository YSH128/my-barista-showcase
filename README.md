# My Barista — Core Code Showcase (Backend & E2E Image Pipeline)

> **안내**: 본 저장소는 비공개 원본 저장소(`my-barista-server`, `my-barista-web`)에서 포트폴리오 및 기술 검토를 위해 발췌한 **핵심 코드 쇼케이스(Excerpt)**입니다.  
> 백엔드 핵심 도메인·동시성·아키텍처 테스트 코드(16개)를 중심으로, 포트폴리오 이미지 업로드 양단 최적화(-72%)의 클라이언트 측 병목(무압축 업링크) 해소를 증빙하는 프론트엔드 핵심 코드(3개)를 함께 수록했습니다.  
> 보안 및 서비스 보호를 위해 민감 설정 파일(`application.yml`, `.env`), 빌드 스크립트, 전체 UI/도메인 코드는 제외되어 있으며 단독 빌드용 저장소가 아닙니다.

---

## 저장소 구조

```text
my-barista-showcase/
├── README.md
├── backend/                 # [주력] Spring Boot 3.5 · Java 21 핵심 도메인, 동시성, 인프라 튜닝, 아키텍처 테스트 (16개)
│   └── src/
│       ├── main/java/com/mybarista/api/...
│       └── test/java/com/mybarista/api/...
└── frontend/                # [E2E 병목 증빙] React · TypeScript 클라이언트 WebP 압축 & 동시성 세마포어 (3개)
    └── src/shared/
        ├── hooks/useMultiImageUpload.ts
        └── utils/{asyncConcurrency,imageResize}.ts
```

---

## 포트폴리오 핵심 영역별 코드 매핑

| 핵심 도메인 / 트러블슈팅 | Backend (`backend/`) | Frontend (`frontend/`) |
| :--- | :--- | :--- |
| **1. 이미지 업로드 양단(E2E) 최적화 & SDK 튜닝** | [`CloudinaryConfig.java`](backend/src/main/java/com/mybarista/api/global/image/config/CloudinaryConfig.java)<br>[`CloudinaryService.java`](backend/src/main/java/com/mybarista/api/global/image/service/CloudinaryService.java)<br>[`ImageValidator.java`](backend/src/main/java/com/mybarista/api/global/image/validator/ImageValidator.java) | [`imageResize.ts`](frontend/src/shared/utils/imageResize.ts)<br>[`asyncConcurrency.ts`](frontend/src/shared/utils/asyncConcurrency.ts)<br>[`useMultiImageUpload.ts`](frontend/src/shared/hooks/useMultiImageUpload.ts) |
| **2. 비동기 Moderation Webhook · Race Condition 방어** | [`CloudinaryWebhookService.java`](backend/src/main/java/com/mybarista/api/global/image/service/CloudinaryWebhookService.java)<br>[`ImageModerationStatusResolver.java`](backend/src/main/java/com/mybarista/api/global/image/service/ImageModerationStatusResolver.java)<br>[`CloudinaryPublicIdExtractor.java`](backend/src/main/java/com/mybarista/api/global/image/util/CloudinaryPublicIdExtractor.java) | — |
| **3. 원두 라벨 Vision AI 추출 & 커넥션 풀 보호** | [`BeanExtractionFacade.java`](backend/src/main/java/com/mybarista/api/bean/service/BeanExtractionFacade.java)<br>[`BeanExtractionGuardService.java`](backend/src/main/java/com/mybarista/api/bean/service/BeanExtractionGuardService.java) | — |
| **4. 카페 지도 · 무상태 `placeToken` · 동시성 Upsert** | [`CafeVisitFacade.java`](backend/src/main/java/com/mybarista/api/cafevisit/service/CafeVisitFacade.java)<br>[`PlaceTokenService.java`](backend/src/main/java/com/mybarista/api/cafe/service/PlaceTokenService.java)<br>[`CafeMasterUpsertService.java`](backend/src/main/java/com/mybarista/api/cafe/service/CafeMasterUpsertService.java)<br>[`CafeMasterTxService.java`](backend/src/main/java/com/mybarista/api/cafe/service/CafeMasterTxService.java) | — |
| **5. AI 맞춤 레시피 변환 · 13종 그라인더 보간** | [`GrinderInterpolationEngine.java`](backend/src/main/java/com/mybarista/api/recipe/service/GrinderInterpolationEngine.java)<br>[`RecipeAdaptationService.java`](backend/src/main/java/com/mybarista/api/recipe/service/RecipeAdaptationService.java) | — |
| **6. 아키텍처 제약 자동화 · 실환경 통합 테스트 하네스** | [`ArchitectureConstraintTest.java`](backend/src/test/java/com/mybarista/api/architecture/ArchitectureConstraintTest.java)<br>[`AbstractContainerBaseTest.java`](backend/src/test/java/com/mybarista/api/global/support/AbstractContainerBaseTest.java) | — |

---

## 핵심 설계 포인트 상세

### 1. 이미지 업로드 양단(E2E) 최적화 · SDK 커넥션 풀 · 다층 검증
- **Backend — [`CloudinaryConfig.java`](backend/src/main/java/com/mybarista/api/global/image/config/CloudinaryConfig.java) · [`CloudinaryService.java`](backend/src/main/java/com/mybarista/api/global/image/service/CloudinaryService.java) · [`ImageValidator.java`](backend/src/main/java/com/mybarista/api/global/image/validator/ImageValidator.java)**
  - `Configuration.update(Map)`이 최상위 `connectionManager` 키를 무시하는 SDK 동작을 우회해 `properties` 하위 맵에 `PoolingHttpClientConnectionManager`(`maxTotal=40`, `defaultMaxPerRoute=20`)를 전달합니다.
  - `applyHttpTimeouts(options)`로 `connect`(5s) / `connectionRequest`(5s) / `socket`(30s) 타임아웃을 주입하고, `Files.createTempFile` + `finally` 명시 삭제로 JVM 힙 OOM과 `DeleteOnExitHook` 누수를 차단하며 `[UPLOAD_TIMING_SVC]` 나노초 단위 지연 시간을 분리 계측합니다.
  - Apache Tika `TIKA.detect(InputStream)`으로 확장자·`Content-Type` 헤더 위변조를 방어하는 바이너리 Magic Byte MIME 검증(`image/jpeg`, `image/png`, `image/webp`)을 수행합니다.
- **Frontend (E2E 병목 해소 증빙) — [`imageResize.ts`](frontend/src/shared/utils/imageResize.ts) · [`asyncConcurrency.ts`](frontend/src/shared/utils/asyncConcurrency.ts) · [`useMultiImageUpload.ts`](frontend/src/shared/hooks/useMultiImageUpload.ts)**
  - `imageResize.ts`: 도메인별 프리셋(`feed` 1920px WebP, `avatar` 512px WebP, `ocr` 1024px JPEG) 기반 Canvas 압축, WebP 우선 인코딩 시 투명 PNG 알파 채널 보존(JPEG 폴백 시에만 `#FFFFFF` 배경 채움), 용량 역전 스킵 가드 및 디코딩·인코딩 실패 시 검증된 원본 `File` 폴백을 구현합니다.
  - `asyncConcurrency.ts` & `useMultiImageUpload.ts`: `AbortSignal`을 지원하는 경량 FIFO 세마포어(`createConcurrencyLimiter`)로 다중 이미지 압축(최대 2) 및 업로드(최대 2) 동시성을 제어해 모바일 대역폭 경합과 메인 스레드 부하를 차단합니다.

### 2. 비동기 Moderation Webhook & Race Condition 방어 (`global/image`)
- **[`CloudinaryWebhookService.java`](backend/src/main/java/com/mybarista/api/global/image/service/CloudinaryWebhookService.java)** · **[`ImageModerationStatusResolver.java`](backend/src/main/java/com/mybarista/api/global/image/service/ImageModerationStatusResolver.java)** · **[`CloudinaryPublicIdExtractor.java`](backend/src/main/java/com/mybarista/api/global/image/util/CloudinaryPublicIdExtractor.java)**
  - 7200초 유효기간 HMAC 서명 검증 후, 확장자 유무·이중 확장자(`.png.png`) 후보군으로 DB 벌크 갱신(`@Modifying(clearAutomatically = true)`)과 Redis `24h` TTL 사전 캐싱(`MGET` 일괄 조회)을 병행합니다.
  - 2-Step 업로드 환경에서 DB 갱신 건수가 0건이고 Redis 캐싱마저 실패할 경우 HTTP `500`을 반환해 Cloudinary Exponential Backoff 재시도를 유도합니다.

### 3. 원두 라벨 Vision AI 추출 & 커넥션 풀 보호 (`bean`)
- **[`BeanExtractionFacade.java`](backend/src/main/java/com/mybarista/api/bean/service/BeanExtractionFacade.java)** · **[`BeanExtractionGuardService.java`](backend/src/main/java/com/mybarista/api/bean/service/BeanExtractionGuardService.java)**
  - 외부 멀티모달 LLM HTTP I/O 동안 DB 커넥션 풀을 점유하지 않도록 Non-Transactional 퍼사드로 분리하고, 이미지 SHA-256 해시 Redis 캐싱(`bean:vision:raw:v2:`) 및 Redis Lua 스크립트 기반 분당/일일 Rate Limit을 원자적으로 처리합니다.

### 4. 카페 지도 · 무상태 `placeToken` · 동시성 Upsert (`cafe`, `cafevisit`)
- **[`CafeVisitFacade.java`](backend/src/main/java/com/mybarista/api/cafevisit/service/CafeVisitFacade.java)** · **[`PlaceTokenService.java`](backend/src/main/java/com/mybarista/api/cafe/service/PlaceTokenService.java)** · **[`CafeMasterUpsertService.java`](backend/src/main/java/com/mybarista/api/cafe/service/CafeMasterUpsertService.java)** · **[`CafeMasterTxService.java`](backend/src/main/java/com/mybarista/api/cafe/service/CafeMasterTxService.java)**
  - 외부 장소 검색 응답을 Redis에 캐싱하지 않고 상수 시간 HMAC-SHA256 서명 검증(`MessageDigest.isEqual`)과 도메인 분리 파생키(`deriveKey`)로 무상태 검증을 수행합니다.
  - 미등록 동일 카페 동시 첫 등록 시 발생하는 `DataIntegrityViolationException`을 `REQUIRES_NEW` 독립 트랜잭션으로 격리해 상위 트랜잭션의 `rollback-only` 오염 없이 재조회로 멱등 복구하며, 수정 시 소유권 선검증으로 고아 `cafes` 행 커밋 악용을 차단합니다.

### 5. AI 맞춤 레시피 · 그라인더 보간 & 아키텍처 테스트 하네스 (`recipe`, `architecture`, `support`)
- **[`GrinderInterpolationEngine.java`](backend/src/main/java/com/mybarista/api/recipe/service/GrinderInterpolationEngine.java)** · **[`RecipeAdaptationService.java`](backend/src/main/java/com/mybarista/api/recipe/service/RecipeAdaptationService.java)**: 13종 그라인더 공인 표준 데이터셋 기반 다구간 선형 보간, 7일 Redis 캐싱(`cache:adapted_recipe:v6:`) 및 HOT/ICED 동시 변환, 저장 시 `DataIntegrityViolationException` 멱등 복구를 수행합니다.
- **[`ArchitectureConstraintTest.java`](backend/src/test/java/com/mybarista/api/architecture/ArchitectureConstraintTest.java)** · **[`AbstractContainerBaseTest.java`](backend/src/test/java/com/mybarista/api/global/support/AbstractContainerBaseTest.java)**: ArchUnit 7대 하드 제약(`Controller → Repository` 차단, `@Entity` 반환 및 일반 Setter 차단, 일반 `@Service` `@Transactional` 강제 vs `*Facade` `@Transactional` 금지 등)과 Testcontainers(`mysql:8.0.36`, `redis:7-alpine`) 실환경 테스트 베이스를 제공합니다.

---

## Tech Stack
- **Backend**: Java 21 · Spring Boot 3.5.x · Spring Data JPA · QueryDSL 5 · Flyway 11 · MySQL 8 · Redis 7 · Cloudinary SDK · Apache Tika · ArchUnit · Testcontainers
- **Frontend (Image Pipeline Excerpt)**: TypeScript · React · Canvas / ImageBitmap API
