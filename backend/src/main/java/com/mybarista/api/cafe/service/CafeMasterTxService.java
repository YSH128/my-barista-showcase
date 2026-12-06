package com.mybarista.api.cafe.service;

import com.mybarista.api.cafe.domain.Cafe;
import com.mybarista.api.cafe.domain.PlaceProvider;
import com.mybarista.api.cafe.dto.UpsertedCafe;
import com.mybarista.api.cafe.dto.VerifiedCafePlace;
import com.mybarista.api.cafe.repository.CafeRepository;
import com.mybarista.api.global.exception.BusinessException;
import com.mybarista.api.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * {@link CafeMasterUpsertService}의 동시성 경합 복구를 위해 REQUIRES_NEW 경계를 제공하는 트랜잭션 전담 서비스.
 */
@Service
@RequiredArgsConstructor
public class CafeMasterTxService {

    private final CafeRepository cafeRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<CafeLookupResult> findSnapshot(VerifiedCafePlace place) {
        return cafeRepository.findByProviderAndExternalPlaceId(place.provider(), place.externalPlaceId())
                .map(cafe -> new CafeLookupResult(
                        new UpsertedCafe(cafe.getId(), cafe.getName()),
                        cafe.hasMetadataChanged(
                                place.name(),
                                place.roadAddress(),
                                place.jibunAddress(),
                                place.latitude(),
                                place.longitude(),
                                place.categoryName(),
                                place.phone(),
                                place.placeUrl()
                        )
                ));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<UpsertedCafe> findUpsertedByExternalId(PlaceProvider provider, String externalPlaceId) {
        return cafeRepository.findByProviderAndExternalPlaceId(provider, externalPlaceId)
                .map(cafe -> new UpsertedCafe(cafe.getId(), cafe.getName()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UpsertedCafe insertNew(VerifiedCafePlace place) {
        Cafe saved = cafeRepository.saveAndFlush(Cafe.builder()
                .provider(place.provider())
                .externalPlaceId(place.externalPlaceId())
                .name(place.name())
                .roadAddress(place.roadAddress())
                .jibunAddress(place.jibunAddress())
                .latitude(place.latitude())
                .longitude(place.longitude())
                .categoryName(place.categoryName())
                .phone(place.phone())
                .placeUrl(place.placeUrl())
                .build());
        return new UpsertedCafe(saved.getId(), saved.getName());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UpsertedCafe refreshMetadata(Long cafeId, VerifiedCafePlace place) {
        Cafe cafe = cafeRepository.findById(cafeId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CAFE_NOT_FOUND));
        if (cafe.hasMetadataChanged(
                place.name(),
                place.roadAddress(),
                place.jibunAddress(),
                place.latitude(),
                place.longitude(),
                place.categoryName(),
                place.phone(),
                place.placeUrl()
        )) {
            cafe.refreshMetadata(
                    place.name(),
                    place.roadAddress(),
                    place.jibunAddress(),
                    place.latitude(),
                    place.longitude(),
                    place.categoryName(),
                    place.phone(),
                    place.placeUrl()
            );
        }
        return new UpsertedCafe(cafe.getId(), cafe.getName());
    }

    public record CafeLookupResult(UpsertedCafe cafe, boolean metadataChanged) {}
}
