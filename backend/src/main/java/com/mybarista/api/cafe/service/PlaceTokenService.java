package com.mybarista.api.cafe.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mybarista.api.cafe.config.PlaceTokenProperties;
import com.mybarista.api.cafe.domain.PlaceProvider;
import com.mybarista.api.cafe.dto.CafePlaceCandidate;
import com.mybarista.api.cafe.dto.VerifiedCafePlace;
import com.mybarista.api.global.exception.BusinessException;
import com.mybarista.api.global.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Base64;
import java.util.Objects;

/**
 * 외부 장소 검색 응답을 Redis에 캐싱하지 않고 무상태(Stateless)로 검증하기 위한 단기 HMAC-SHA256 토큰 서비스.
 */
@Slf4j
@Service
public class PlaceTokenService {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String ISSUER = "my-barista-place";
    private static final int TOKEN_VERSION = 1;
    private static final int MAX_TOKEN_LENGTH = 2048;
    private static final int MIN_SECRET_BYTES = 32;
    private static final String DERIVED_SECRET_CONTEXT = "mybarista:place-token:v1";

    private static final BigDecimal MIN_LAT = new BigDecimal("-90");
    private static final BigDecimal MAX_LAT = new BigDecimal("90");
    private static final BigDecimal MIN_LNG = new BigDecimal("-180");
    private static final BigDecimal MAX_LNG = new BigDecimal("180");

    private final ObjectMapper objectMapper;
    private final long ttlSeconds;
    private final Clock clock;
    private final byte[] secretKeyBytes;

    @Autowired
    public PlaceTokenService(
            PlaceTokenProperties properties,
            @Value("${jwt.secret:}") String jwtSecret,
            ObjectMapper objectMapper,
            Environment environment
    ) {
        this(properties, jwtSecret, objectMapper, environment, Clock.systemUTC());
    }

    public PlaceTokenService(
            PlaceTokenProperties properties,
            String jwtSecret,
            ObjectMapper objectMapper,
            Environment environment,
            Clock clock
    ) {
        this.objectMapper = objectMapper;
        this.ttlSeconds = properties.ttlSeconds() > 0 ? properties.ttlSeconds() : 1200L;
        this.clock = clock;
        this.secretKeyBytes = resolveSecretKeyBytes(properties.secret(), jwtSecret, environment);
    }

    public String issue(Long userId, CafePlaceCandidate candidate) {
        if (userId == null || candidate == null) {
            throw new IllegalArgumentException("placeToken 발급에는 userId와 candidate가 필수입니다.");
        }
        long iat = clock.instant().getEpochSecond();
        long exp = iat + ttlSeconds;

        PlaceTokenPayload payload = new PlaceTokenPayload(
                TOKEN_VERSION,
                ISSUER,
                userId,
                iat,
                exp,
                candidate.provider(),
                candidate.externalPlaceId(),
                candidate.name(),
                candidate.roadAddress(),
                candidate.jibunAddress(),
                candidate.latitude(),
                candidate.longitude(),
                candidate.categoryName(),
                candidate.phone(),
                candidate.placeUrl()
        );

        try {
            byte[] jsonBytes = objectMapper.writeValueAsBytes(payload);
            String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes);
            byte[] signature = sign(encodedPayload.getBytes(StandardCharsets.US_ASCII));
            String encodedSignature = Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
            return encodedPayload + "." + encodedSignature;
        } catch (Exception e) {
            throw new IllegalStateException("placeToken 생성 중 오류가 발생했습니다.", e);
        }
    }

    public VerifiedCafePlace verify(String token, Long requesterUserId) {
        if (!StringUtils.hasText(token) || token.length() > MAX_TOKEN_LENGTH || requesterUserId == null) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }

        int dotIndex = token.indexOf('.');
        if (dotIndex <= 0 || dotIndex >= token.length() - 1 || token.indexOf('.', dotIndex + 1) != -1) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }

        String encodedPayload = token.substring(0, dotIndex);
        String encodedSignature = token.substring(dotIndex + 1);

        // 미서명 토큰을 이용한 만료 여부 탐색(Oracle)을 차단하기 위해 HMAC 서명 상수 시간 검증을 최우선 수행합니다.
        byte[] expectedSignature = sign(encodedPayload.getBytes(StandardCharsets.US_ASCII));
        byte[] providedSignature;
        try {
            providedSignature = Base64.getUrlDecoder().decode(encodedSignature);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }
        if (!MessageDigest.isEqual(expectedSignature, providedSignature)) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }

        PlaceTokenPayload payload;
        try {
            byte[] jsonBytes = Base64.getUrlDecoder().decode(encodedPayload);
            payload = objectMapper.readValue(jsonBytes, PlaceTokenPayload.class);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }

        if (payload.v() != TOKEN_VERSION || !ISSUER.equals(payload.iss())) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }

        long now = clock.instant().getEpochSecond();
        if (payload.exp() < now) {
            throw new BusinessException(ErrorCode.PLACE_TOKEN_EXPIRED);
        }

        if (!Objects.equals(payload.uid(), requesterUserId)) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }

        validatePayloadFields(payload);

        return new VerifiedCafePlace(
                payload.provider(),
                payload.externalPlaceId().trim(),
                payload.name().trim(),
                normalizeOptional(payload.roadAddress()),
                normalizeOptional(payload.jibunAddress()),
                payload.latitude(),
                payload.longitude(),
                normalizeOptional(payload.categoryName()),
                normalizeOptional(payload.phone()),
                normalizeOptional(payload.placeUrl())
        );
    }

    private void validatePayloadFields(PlaceTokenPayload payload) {
        if (payload.provider() == null
                || !StringUtils.hasText(payload.externalPlaceId())
                || !StringUtils.hasText(payload.name())
                || payload.latitude() == null
                || payload.longitude() == null) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }

        if (payload.latitude().compareTo(MIN_LAT) < 0 || payload.latitude().compareTo(MAX_LAT) > 0
                || payload.longitude().compareTo(MIN_LNG) < 0 || payload.longitude().compareTo(MAX_LNG) > 0) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }

        String normalizedPlaceUrl = normalizeOptional(payload.placeUrl());
        if (normalizedPlaceUrl != null
                && !normalizedPlaceUrl.startsWith("http://")
                && !normalizedPlaceUrl.startsWith("https://")) {
            throw new BusinessException(ErrorCode.INVALID_PLACE_TOKEN);
        }
    }

    private String normalizeOptional(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private byte[] sign(byte[] data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secretKeyBytes, HMAC_ALGORITHM));
            return mac.doFinal(data);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 서명 계산에 실패했습니다.", e);
        }
    }

    private static byte[] resolveSecretKeyBytes(String configuredSecret, String jwtSecret, Environment environment) {
        boolean isProd = environment != null && environment.acceptsProfiles(Profiles.of("prod"));
        if (StringUtils.hasText(configuredSecret)) {
            byte[] keyBytes = configuredSecret.trim().getBytes(StandardCharsets.UTF_8);
            if (keyBytes.length < MIN_SECRET_BYTES) {
                throw new IllegalStateException("cafe.place-token.secret은 최소 32바이트 이상이어야 합니다.");
            }
            return keyBytes;
        }

        if (isProd) {
            throw new IllegalStateException("prod 프로파일에서는 CAFE_PLACE_TOKEN_SECRET이 필수입니다.");
        }

        if (StringUtils.hasText(jwtSecret)) {
            log.warn("cafe.place-token.secret이 비어 있어 JWT_SECRET 기반 도메인 분리 파생키를 사용합니다. 운영 배포 전 전용 시크릿을 설정하세요.");
            return deriveKey(jwtSecret.trim().getBytes(StandardCharsets.UTF_8));
        }

        throw new IllegalStateException("cafe.place-token.secret 또는 jwt.secret이 설정되어 있어야 합니다.");
    }

    private static byte[] deriveKey(byte[] masterKey) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(masterKey, HMAC_ALGORITHM));
            return mac.doFinal(DERIVED_SECRET_CONTEXT.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("파생 비밀키 생성에 실패했습니다.", e);
        }
    }

    private record PlaceTokenPayload(
            int v,
            String iss,
            Long uid,
            long iat,
            long exp,
            PlaceProvider provider,
            String externalPlaceId,
            String name,
            String roadAddress,
            String jibunAddress,
            BigDecimal latitude,
            BigDecimal longitude,
            String categoryName,
            String phone,
            String placeUrl
    ) {}
}
