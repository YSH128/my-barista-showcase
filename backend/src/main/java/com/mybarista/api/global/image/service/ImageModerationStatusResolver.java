package com.mybarista.api.global.image.service;

import com.mybarista.api.global.image.domain.ModerationStatus;
import com.mybarista.api.global.image.util.CloudinaryPublicIdExtractor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 2-Step 이미지 업로드 환경에서 게시글 저장보다 먼저 도착한 Webhook 판정 결과를
 * Redis를 통해 조회/사전 기록하는 모더레이션 초기 상태 결정기.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ImageModerationStatusResolver {

    private static final String CACHE_KEY_PREFIX = "cloudinary:moderation:";
    private static final Duration CACHE_TTL = Duration.ofHours(24);

    private final StringRedisTemplate redisTemplate;

    @Value("${cloudinary.moderation-enabled:false}")
    private boolean moderationEnabled;

    public ModerationStatus resolveInitialStatus(String publicId) {
        if (!moderationEnabled) {
            return ModerationStatus.APPROVED;
        }
        List<String> candidates = CloudinaryPublicIdExtractor.buildLookupCandidates(publicId);
        if (candidates.isEmpty()) {
            return ModerationStatus.PENDING;
        }
        try {
            List<String> keys = candidates.stream()
                    .map(candidate -> CACHE_KEY_PREFIX + candidate)
                    .toList();
            // 후보 키별 단건 get() 반복 시 트랜잭션 내 Redis RTT가 누적되므로 1회 MGET으로 일괄 조회한다.
            List<String> cachedValues = redisTemplate.opsForValue().multiGet(keys);
            if (cachedValues != null) {
                for (String cached : cachedValues) {
                    if (cached != null) {
                        ModerationStatus status = ModerationStatus.valueOf(cached);
                        log.info("Resolved pre-arrived webhook moderation status from cache. publicId={}, status={}",
                                publicId, status);
                        return status;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed to read moderation cache from Redis (fallback to default): {}", e.getMessage());
        }

        return ModerationStatus.PENDING;
    }

    /**
     * Webhook 판정 결과를 Redis에 사전 캐싱합니다.
     *
     * @return Redis 저장이 성공하면 true, 장애 등으로 실패하면 false
     */
    public boolean cacheModerationStatus(String publicId, ModerationStatus status) {
        if (publicId == null || status == null) {
            return false;
        }
        try {
            for (String candidate : CloudinaryPublicIdExtractor.buildLookupCandidates(publicId)) {
                redisTemplate.opsForValue().set(CACHE_KEY_PREFIX + candidate, status.name(), CACHE_TTL);
            }
            return true;
        } catch (Exception e) {
            log.error("Failed to write moderation status to Redis: publicId={}, status={}, error={}",
                    publicId, status, e.getMessage());
            return false;
        }
    }
}
