package com.mybarista.api.bean.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mybarista.api.bean.config.BeanVisionProperties;
import com.mybarista.api.bean.service.ai.RawExtractedBeanSpec;
import com.mybarista.api.global.exception.BusinessException;
import com.mybarista.api.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@RequiredArgsConstructor
public class BeanExtractionGuardService {

    private static final String CACHE_KEY_PREFIX = "bean:vision:raw:v2:";
    private static final String RL_MIN_PREFIX = "bean:vision:rl:min:";
    private static final String RL_DAY_PREFIX = "bean:vision:rl:day:";

    private static final DateTimeFormatter MIN_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    private static final DateTimeFormatter DAY_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");

    private static final String RATE_LIMIT_LUA_SCRIPT =
            "local current = redis.call('INCR', KEYS[1]) " +
            "if tonumber(current) == 1 or redis.call('TTL', KEYS[1]) == -1 then " +
            "  redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1])) " +
            "end " +
            "return current";

    private static final DefaultRedisScript<Long> RATE_LIMIT_SCRIPT =
            new DefaultRedisScript<>(RATE_LIMIT_LUA_SCRIPT, Long.class);

    private final BeanVisionProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public ValidatedImage validateAndReadImage(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }

        if (file.getSize() > properties.maxImageBytes()) {
            throw new BusinessException(ErrorCode.FILE_SIZE_EXCEED);
        }

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            log.error("업로드된 이미지 바이트를 읽는 중 오류가 발생했습니다: {}", e.getMessage());
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }

        String mimeType = determineMimeTypeByMagicBytes(bytes);
        if (mimeType == null) {
            throw new BusinessException(ErrorCode.INVALID_FILE_TYPE);
        }

        String sha256 = calculateSha256(bytes);
        return new ValidatedImage(bytes, mimeType, sha256);
    }

    public RawExtractedBeanSpec getCachedResult(String sha256) {
        try {
            String json = redisTemplate.opsForValue().get(CACHE_KEY_PREFIX + sha256);
            if (json != null) {
                log.info("Bean Vision 캐시 Hit (v2 raw): sha256={}", sha256);
                return objectMapper.readValue(json, RawExtractedBeanSpec.class);
            }
        } catch (Exception e) {
            log.warn("Bean Vision 캐시 조회 중 오류 발생 (무시하고 계속 진행): {}", e.getMessage());
        }
        return null;
    }

    public void saveCache(String sha256, RawExtractedBeanSpec rawSpec) {
        try {
            String json = objectMapper.writeValueAsString(rawSpec);
            redisTemplate.opsForValue().set(
                    CACHE_KEY_PREFIX + sha256,
                    json,
                    properties.cacheTtlHours(),
                    TimeUnit.HOURS
            );
        } catch (Exception e) {
            log.warn("Bean Vision 캐시 저장 중 오류 발생: {}", e.getMessage());
        }
    }

    public void checkAndIncrementRateLimit(Long userId) {
        if (userId == null) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        String minKey = RL_MIN_PREFIX + userId + ":" + now.format(MIN_FORMATTER);
        String dayKey = RL_DAY_PREFIX + userId + ":" + now.format(DAY_FORMATTER);

        try {
            // 고정 윈도우 경계 시점의 레이스 컨디션 및 서버 간 미세 시각차로 인한 조기 만료를 방지하기 위해 여유 TTL(2분/2일)을 부여합니다.
            Long minCount = incrementAndSetExpire(minKey, 120);
            Long dayCount = incrementAndSetExpire(dayKey, 172800);

            if ((minCount != null && minCount > properties.rateLimitPerMinute()) ||
                    (dayCount != null && dayCount > properties.rateLimitPerDay())) {
                log.warn("Bean Vision Rate Limit 초과: userId={}, minCount={}, dayCount={}", userId, minCount, dayCount);
                throw new BusinessException(ErrorCode.BEAN_EXTRACTION_RATE_LIMIT_EXCEEDED);
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Redis Rate Limit 처리 중 예외 발생 (요청 허용): {}", e.getMessage());
        }
    }

    private Long incrementAndSetExpire(String key, long timeoutSeconds) {
        return redisTemplate.execute(
                RATE_LIMIT_SCRIPT,
                List.of(key),
                String.valueOf(timeoutSeconds)
        );
    }

    private String determineMimeTypeByMagicBytes(byte[] bytes) {
        if (bytes == null || bytes.length < 3) {
            return null;
        }

        // JPEG: FF D8 FF (3 bytes)
        if (bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF) {
            return "image/jpeg";
        }

        // PNG: 89 50 4E 47 (4 bytes)
        if (bytes.length >= 4
                && bytes[0] == (byte) 0x89 && bytes[1] == (byte) 0x50
                && bytes[2] == (byte) 0x4E && bytes[3] == (byte) 0x47) {
            return "image/png";
        }

        // WebP: RIFF .... WEBP (12 bytes)
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }

        return null;
    }

    private String calculateSha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 알고리즘을 찾을 수 없습니다.", e);
        }
    }

    public record ValidatedImage(byte[] bytes, String mimeType, String sha256) {}
}
