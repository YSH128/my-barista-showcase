package com.mybarista.api.global.image.service;

import com.cloudinary.Cloudinary;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mybarista.api.cafevisit.repository.CafeVisitImageRepository;
import com.mybarista.api.coffeelog.repository.LogImageRepository;
import com.mybarista.api.global.exception.BusinessException;
import com.mybarista.api.global.exception.ErrorCode;
import com.mybarista.api.global.image.domain.ModerationStatus;
import com.mybarista.api.global.image.util.CloudinaryPublicIdExtractor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * Cloudinary AWS Rekognition 모더레이션 Webhook 서명을 검증하고
 * DB 상태 갱신 및 Redis 사전 캐시를 수행하는 서비스.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CloudinaryWebhookService {

    private static final long SIGNATURE_VALID_SECONDS = 7200L;
    private static final String NOTIFICATION_TYPE_MODERATION = "moderation";

    private final Cloudinary cloudinary;
    private final ObjectMapper objectMapper;
    private final LogImageRepository logImageRepository;
    private final CafeVisitImageRepository cafeVisitImageRepository;
    private final ImageModerationStatusResolver moderationStatusResolver;

    public void verifySignature(String rawBody, String timestamp, String signature) {
        if (!StringUtils.hasText(rawBody) || !StringUtils.hasText(timestamp) || !StringUtils.hasText(signature)) {
            throw new BusinessException(ErrorCode.INVALID_WEBHOOK_SIGNATURE);
        }
        try {
            boolean isValid = cloudinary.verifyNotificationSignature(
                    rawBody, timestamp.trim(), signature.trim(), SIGNATURE_VALID_SECONDS);
            if (!isValid) {
                throw new BusinessException(ErrorCode.INVALID_WEBHOOK_SIGNATURE);
            }
        } catch (IllegalArgumentException e) {
            log.warn("Invalid Cloudinary webhook signature or timestamp format: {}", e.getMessage());
            throw new BusinessException(ErrorCode.INVALID_WEBHOOK_SIGNATURE);
        }
    }

    @Transactional
    public void handleWebhook(String rawBody) {
        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_BODY);
        }

        String notificationType = textOrNull(root, "notification_type");
        if (!NOTIFICATION_TYPE_MODERATION.equalsIgnoreCase(notificationType)) {
            log.debug("Ignored non-moderation Cloudinary webhook: notification_type={}", notificationType);
            return;
        }

        String publicId = textOrNull(root, "public_id");
        String rawStatus = textOrNull(root, "moderation_status");
        ModerationStatus status = ModerationStatus.fromWebhookValue(rawStatus);

        if (!StringUtils.hasText(publicId) || status == null || status == ModerationStatus.PENDING) {
            log.debug("Ignored Cloudinary moderation webhook without terminal status: publicId={}, status={}",
                    publicId, rawStatus);
            return;
        }

        // 1. DB에 이미 저장된 이미지 엔티티 상태 일괄 갱신 (확장자 유무 후보군 포함)
        // 주의: @Modifying(clearAutomatically = true) 벌크 연산이므로 실행 직후 영속성 컨텍스트(1차 캐시)가 초기화된다.
        // 추후 이 지점 이후에 엔티티 후속 처리 로직을 추가할 경우 반드시 DB에서 재조회하여 사용해야 한다.
        List<String> candidatePublicIds = CloudinaryPublicIdExtractor.buildLookupCandidates(publicId);
        int updatedLogImages = logImageRepository.updateModerationStatusByPublicIdIn(candidatePublicIds, status);
        int updatedCafeImages = cafeVisitImageRepository.updateModerationStatusByPublicIdIn(candidatePublicIds, status);
        int totalUpdated = updatedLogImages + updatedCafeImages;

        // 2. 2-Step 업로드(이미지 선업로드 후 게시글 작성) Race Condition 방어를 위해 Redis에 판정 결과 선기록
        boolean cached = moderationStatusResolver.cacheModerationStatus(publicId, status);

        // 3. Fail-Safe: 아직 게시글 작성 전이라 DB에 매칭된 Row가 없는데(totalUpdated == 0) Redis 캐싱마저 실패한 경우,
        //    HTTP 200을 반환하면 판정 결과가 영구 유실되므로 500을 던져 Cloudinary 자체 재시도(Exponential Backoff)를 유도한다.
        if (totalUpdated == 0 && !cached) {
            log.error("Moderation webhook could not be persisted to DB or Redis. Triggering retry. publicId={}, status={}",
                    publicId, status);
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
        }

        log.info("Processed Cloudinary moderation webhook. publicId={}, status={}, updatedLogImages={}, updatedCafeImages={}, cached={}",
                publicId, status, updatedLogImages, updatedCafeImages, cached);
    }

    private String textOrNull(JsonNode node, String fieldName) {
        if (node == null || node.isNull()) {
            return null;
        }
        JsonNode child = node.get(fieldName);
        return (child != null && !child.isNull()) ? child.asText() : null;
    }
}
