package com.mybarista.api.cafevisit.service;

import com.mybarista.api.cafe.dto.UpsertedCafe;
import com.mybarista.api.cafe.dto.VerifiedCafePlace;
import com.mybarista.api.cafe.service.CafeMasterUpsertService;
import com.mybarista.api.cafe.service.PlaceTokenService;
import com.mybarista.api.cafevisit.dto.request.CafeVisitCreateRequest;
import com.mybarista.api.cafevisit.dto.request.CafeVisitUpdateRequest;
import com.mybarista.api.global.exception.BusinessException;
import com.mybarista.api.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 카페 방문 기록 생성/수정 시 무상태 placeToken 검증 및 카페 마스터 Upsert(REQUIRES_NEW)를
 * 메인 트랜잭션 외부에서 조율하는 퍼사드입니다.
 */
@Service
@RequiredArgsConstructor
public class CafeVisitFacade {

    private final PlaceTokenService placeTokenService;
    private final CafeMasterUpsertService cafeMasterUpsertService;
    private final CafeVisitService cafeVisitService;

    public Long createVisit(Long userId, CafeVisitCreateRequest request) {
        validateCreateInvariants(request);

        UpsertedCafe upsertedCafe = null;
        if (StringUtils.hasText(request.placeToken())) {
            VerifiedCafePlace verified = placeTokenService.verify(request.placeToken(), userId);
            upsertedCafe = cafeMasterUpsertService.findOrCreate(verified);
        }

        return cafeVisitService.createVisit(userId, request, upsertedCafe);
    }

    public Long updateVisit(Long userId, Long visitId, CafeVisitUpdateRequest request) {
        validateUpdateInvariants(request);
        // 고아 cafes 행이 REQUIRES_NEW로 커밋되는 악용을 막기 위해 소유권을 선행 검증합니다.
        cafeVisitService.assertVisitOwner(userId, visitId);

        UpsertedCafe upsertedCafe = null;
        if (StringUtils.hasText(request.placeToken())) {
            VerifiedCafePlace verified = placeTokenService.verify(request.placeToken(), userId);
            upsertedCafe = cafeMasterUpsertService.findOrCreate(verified);
        }

        return cafeVisitService.updateVisit(userId, visitId, request, upsertedCafe);
    }

    private void validateCreateInvariants(CafeVisitCreateRequest request) {
        if (!StringUtils.hasText(request.placeToken()) && !StringUtils.hasText(request.cafeName())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        CafeVisitInputValidator.validateImages(request.imageUrls(), false);
        CafeVisitInputValidator.validateRating(request.rating());
        CafeVisitInputValidator.validateVisitedAt(request.visitedAt());
    }

    private void validateUpdateInvariants(CafeVisitUpdateRequest request) {
        boolean hasPlaceToken = StringUtils.hasText(request.placeToken());
        boolean clearLocation = Boolean.TRUE.equals(request.clearLocation());

        if (hasPlaceToken && clearLocation) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        if (clearLocation && request.cafeName() != null && request.cafeName().isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        if (request.imageUrls() != null) {
            CafeVisitInputValidator.validateImages(request.imageUrls(), true);
        }
        CafeVisitInputValidator.validateRating(request.rating());
        CafeVisitInputValidator.validateVisitedAt(request.visitedAt());
    }
}
