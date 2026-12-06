package com.mybarista.api.bean.service;

import com.mybarista.api.bean.dto.response.BeanImageExtractionResponse;
import com.mybarista.api.bean.service.BeanExtractionGuardService.ValidatedImage;
import com.mybarista.api.bean.service.ai.BeanVisionClient;
import com.mybarista.api.bean.service.ai.RawExtractedBeanSpec;
import com.mybarista.api.global.exception.BusinessException;
import com.mybarista.api.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 원두 사진 자동 입력을 총괄하는 오케스트레이션 퍼사드입니다.
 * 외부 Vision LLM 호출(HTTP I/O) 중 DB 커넥션 풀을 점유하지 않도록
 * 클래스 및 메서드 레벨에 @Transactional을 선언하지 않습니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BeanExtractionFacade {

    private final BeanExtractionGuardService guardService;
    private final BeanVisionClient beanVisionClient;
    private final BeanMasterMatcherService matcherService;

    public BeanImageExtractionResponse extractFromImage(Long userId, MultipartFile file) {
        // 1. 파일 검증 및 바이트/해시 산출
        ValidatedImage validated = guardService.validateAndReadImage(file);

        // 2. 캐시 조회 (Hit 시 Vision LLM 호출 및 쿼터/RateLimit 무차감, 도메인 후보 매칭만 실시간 수행)
        RawExtractedBeanSpec cachedRaw = guardService.getCachedResult(validated.sha256());
        if (cachedRaw != null) {
            return matcherService.matchToDomain(cachedRaw, userId);
        }

        // 3. 유저별 분당/일일 Rate Limit 검증 및 카운트 증가
        guardService.checkAndIncrementRateLimit(userId);

        // 4. 표준 CupNote 목록 조회 (짧은 ReadOnly 트랜잭션)
        List<String> masterCupNotes = matcherService.getAllMasterCupNoteNames();

        // 5. 외부 멀티모달 LLM 호출 (DB 커넥션 미점유)
        RawExtractedBeanSpec raw = beanVisionClient.extract(validated.bytes(), validated.mimeType(), masterCupNotes);

        // 6. 도메인 유효성 판정
        if (!raw.isCoffeeRelated()) {
            log.warn("커피 원두와 무관한 이미지로 판정되었습니다: userId={}", userId);
            throw new BusinessException(ErrorCode.NOT_A_COFFEE_BEAN_IMAGE);
        }

        if (isUnreadableImage(raw)) {
            log.warn("이미지에서 유효한 원두 텍스트를 식별하지 못했습니다: userId={}", userId);
            throw new BusinessException(ErrorCode.UNREADABLE_BEAN_IMAGE);
        }

        // 7. 순수 Vision 추출 결과 캐싱 (TTL 24시간, v2 키)
        guardService.saveCache(validated.sha256(), raw);

        // 8. 도메인 마스터 데이터(CupNote, RoastScale, 유저 가시 범위 Bean 후보) 실시간 매칭
        return matcherService.matchToDomain(raw, userId);
    }

    private boolean isUnreadableImage(RawExtractedBeanSpec raw) {
        boolean hasName = StringUtils.hasText(raw.name()) || StringUtils.hasText(raw.rawBeanName());
        boolean hasBrand = StringUtils.hasText(raw.brand()) || StringUtils.hasText(raw.brandEn());
        boolean hasOrigin = StringUtils.hasText(raw.origin());
        boolean hasCupNotes = (raw.standardCupNotes() != null && !raw.standardCupNotes().isEmpty()) ||
                (raw.unmatchedRawNotes() != null && !raw.unmatchedRawNotes().isEmpty());

        return !hasName && !hasBrand && !hasOrigin && !hasCupNotes;
    }
}
