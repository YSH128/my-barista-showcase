package com.mybarista.api.cafe.service;

import com.mybarista.api.cafe.dto.UpsertedCafe;
import com.mybarista.api.cafe.dto.VerifiedCafePlace;
import com.mybarista.api.cafe.service.CafeMasterTxService.CafeLookupResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * 미등록 동일 카페의 동시 첫 기록 시 발생하는 UNIQUE 제약 경합을
 * 독립 REQUIRES_NEW 트랜잭션으로 흡수해 외부 트랜잭션 rollback-only 오염 없이 멱등 복구합니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CafeMasterUpsertService {

    private final CafeMasterTxService cafeMasterTxService;

    public UpsertedCafe findOrCreate(VerifiedCafePlace place) {
        Optional<CafeLookupResult> existing = cafeMasterTxService.findSnapshot(place);
        if (existing.isPresent()) {
            CafeLookupResult snapshot = existing.get();
            if (!snapshot.metadataChanged()) {
                return snapshot.cafe();
            }
            return cafeMasterTxService.refreshMetadata(snapshot.cafe().id(), place);
        }

        try {
            return cafeMasterTxService.insertNew(place);
        } catch (DataIntegrityViolationException race) {
            log.info("Cafe 마스터 동시 생성 경합 감지, 재조회로 복구합니다: provider={}, externalPlaceId={}",
                    place.provider(), place.externalPlaceId());
            return cafeMasterTxService.findUpsertedByExternalId(place.provider(), place.externalPlaceId())
                    .orElseThrow(() -> race);
        }
    }
}
