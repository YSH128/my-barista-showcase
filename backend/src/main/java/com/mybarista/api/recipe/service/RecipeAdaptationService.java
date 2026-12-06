package com.mybarista.api.recipe.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mybarista.api.bean.domain.Bean;
import com.mybarista.api.equipment.domain.Dripper;
import com.mybarista.api.equipment.domain.Grinder;
import com.mybarista.api.equipment.repository.DripperRepository;
import com.mybarista.api.equipment.repository.GrinderRepository;
import com.mybarista.api.global.exception.BusinessException;
import com.mybarista.api.global.exception.ErrorCode;
import com.mybarista.api.recipe.domain.*;
import com.mybarista.api.recipe.dto.request.AdaptRecipeRequest;
import com.mybarista.api.recipe.dto.response.AdaptedRecipeResponse;
import com.mybarista.api.recipe.repository.RecipeArticleRepository;
import com.mybarista.api.recipe.repository.SavedRecipeRepository;
import com.mybarista.api.recipe.service.ai.AiAdaptationResult;
import com.mybarista.api.recipe.service.ai.AiRecipeClient;
import com.mybarista.api.recipe.service.ai.BeanContext;
import com.mybarista.api.recipe.service.ai.engine.WaterRecommendationEngine;
import com.mybarista.api.user.domain.User;
import com.mybarista.api.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.List;

/**
 * 홈카페 맞춤 레시피 변환 및 개인 서재 저장을 전담하는 오케스트레이션 서비스입니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecipeAdaptationService {

    private final RecipeArticleRepository recipeArticleRepository;
    private final UserRepository userRepository;
    private final GrinderRepository grinderRepository;
    private final DripperRepository dripperRepository;
    private final SavedRecipeRepository savedRecipeRepository;
    private final SavedRecipeService savedRecipeService;
    private final RecipeEquipmentResolver recipeEquipmentResolver;
    private final CupNoteProfileAnalyzer cupNoteProfileAnalyzer;
    private final AiRecipeClient aiRecipeClient;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    private static final String CACHE_KEY_PREFIX = "cache:adapted_recipe:v6:";
    private static final Duration CACHE_TTL = Duration.ofDays(7);

    /**
     * 특정 레시피 아티클을 요청자 또는 기본 장비/생수 스펙에 맞게 과학적으로 변환합니다.
     * HOT과 ICED(플래시 브루) 맞춤 레시피를 동시에 생성하여 단 1회의 호출로 제공합니다.
     * Redis 캐시 Hit 시 LLM을 호출하지 않고 즉시 응답합니다.
     */
    @Transactional(readOnly = true)
    public AdaptedRecipeResponse adaptRecipe(Long userId, Long articleId, AdaptRecipeRequest request) {
        RecipeArticle article = recipeArticleRepository.findByIdWithCupNotes(articleId)
                .or(() -> recipeArticleRepository.findById(articleId))
                .orElseThrow(() -> new BusinessException(ErrorCode.RECIPE_ARTICLE_NOT_FOUND));

        User user = userId != null ? userRepository.findById(userId).orElse(null) : null;

        // 1. 컵노트 향미 분석 및 지배적 프로파일 도출
        CupNoteProfileAnalyzer.AnalysisResult flavorAnalysis;
        if (article.getCupNotes() != null && !article.getCupNotes().isEmpty()) {
            flavorAnalysis = cupNoteProfileAnalyzer.analyze(article.getCupNotes());
        } else {
            flavorAnalysis = cupNoteProfileAnalyzer.analyzeNames(article.getDisplayCupNotes());
        }
        DominantFlavorProfile dominantProfile = flavorAnalysis.profile();

        // 2. 원두 물성 컨텍스트 수집 및 타겟 장비/생수 결정
        Bean effectiveBean = article.getEffectiveBean();
        BeanContext beanContext = new BeanContext(
                article.getDisplayBeanName(),
                article.getDisplayBrand(),
                article.getDisplayRoastScaleLevel(),
                effectiveBean != null ? effectiveBean.getProcessingMethod() : null,
                effectiveBean != null ? effectiveBean.getVariety() : null,
                effectiveBean != null ? effectiveBean.getOrigin() : null,
                article.getDisplayCupNotes(),
                dominantProfile,
                flavorAnalysis.summary(),
                effectiveBean != null ? effectiveBean.getAltitude() : null,
                effectiveBean != null && effectiveBean.isDecaf(),
                effectiveBean != null ? effectiveBean.getCoeScore() : null
        );

        Grinder targetGrinder = resolveTargetGrinder(request, user);
        Dripper targetDripper = resolveTargetDripper(request, user);
        WaterBrand waterBrand = resolveWaterBrand(request, user, beanContext, dominantProfile);

        String cacheKey = buildCacheKey(articleId, targetGrinder.getId(), targetDripper.getId(), waterBrand);

        // 3. Redis 캐시 확인
        AdaptedRecipeResponse cached = getCachedResponse(cacheKey);
        if (cached != null) {
            log.info("맞춤 레시피 캐시 Hit: {}", cacheKey);
            return cached;
        }

        // 4. 분쇄도 정밀 변환 (원두 물성 오프셋 반영 - HOT & ICED 각각 산출)
        Recipe sourceRecipe = article.getRecipe();
        Grinder sourceGrinder = sourceRecipe != null ? sourceRecipe.getGrinder() : null;
        var sourceSetting = sourceRecipe != null ? sourceRecipe.getGrindSize() : null;
        String brewMethod = sourceRecipe != null && StringUtils.hasText(sourceRecipe.getMethod())
                ? sourceRecipe.getMethod()
                : targetDripper.getName();

        var grindResultHot = recipeEquipmentResolver.convertGrindSetting(sourceGrinder, sourceSetting, targetGrinder, brewMethod, false, beanContext);
        var grindResultIced = recipeEquipmentResolver.convertGrindSetting(sourceGrinder, sourceSetting, targetGrinder, brewMethod, true, beanContext);

        // 5. 공식 카탈로그 전 장비 분쇄도 변환 목록 일괄 생성 (드롭다운 바인딩용 - HOT & ICED 각각)
        List<Grinder> catalogGrinders = grinderRepository.findByOwnerIsNull();

        List<AdaptedRecipeResponse.GrindConversionDto> conversionsHot =
                createGrindConversions(catalogGrinders, sourceGrinder, sourceSetting, brewMethod, false, beanContext);

        List<AdaptedRecipeResponse.GrindConversionDto> conversionsIced =
                createGrindConversions(catalogGrinders, sourceGrinder, sourceSetting, brewMethod, true, beanContext);

        // 6. AI 추출 가이드 생성 (HOT & ICED 동시 생성)
        String dripperFullName = targetDripper.getFullName();
        AiAdaptationResult aiResultHot = aiRecipeClient.adapt(beanContext, grindResultHot, dripperFullName, waterBrand, false);
        AiAdaptationResult aiResultIced = aiRecipeClient.adapt(beanContext, grindResultIced, dripperFullName, waterBrand, true);

        // 7. 푸어링 단계 변환
        List<AdaptedRecipeResponse.PourStageResponse> stageResponsesHot = aiResultHot.pourStages().stream()
                .map(stage -> new AdaptedRecipeResponse.PourStageResponse(
                        stage.stageNo(),
                        stage.waterMl(),
                        stage.timeSec(),
                        stage.isBloom(),
                        stage.guide()
                ))
                .toList();

        List<AdaptedRecipeResponse.PourStageResponse> stageResponsesIced = aiResultIced.pourStages().stream()
                .map(stage -> new AdaptedRecipeResponse.PourStageResponse(
                        stage.stageNo(),
                        stage.waterMl(),
                        stage.timeSec(),
                        stage.isBloom(),
                        stage.guide()
                ))
                .toList();

        AdaptedRecipeResponse.RecipeVariantDto hotVariant = new AdaptedRecipeResponse.RecipeVariantDto(
                false,
                aiResultHot.recommendedWaterTempC(),
                aiResultHot.coffeeAmountG(),
                aiResultHot.hotWaterAmountMl(),
                aiResultHot.iceAmountG(),
                aiResultHot.totalWaterMl(),
                aiResultHot.ratio(),
                grindResultHot.targetMicron(),
                grindResultHot.targetMicronRange(),
                grindResultHot.recommendedSetting(),
                grindResultHot.stepUnit(),
                aiResultHot.scienceRationale(),
                stageResponsesHot,
                conversionsHot
        );

        AdaptedRecipeResponse.RecipeVariantDto icedVariant = new AdaptedRecipeResponse.RecipeVariantDto(
                true,
                aiResultIced.recommendedWaterTempC(),
                aiResultIced.coffeeAmountG(),
                aiResultIced.hotWaterAmountMl(),
                aiResultIced.iceAmountG(),
                aiResultIced.totalWaterMl(),
                aiResultIced.ratio(),
                grindResultIced.targetMicron(),
                grindResultIced.targetMicronRange(),
                grindResultIced.recommendedSetting(),
                grindResultIced.stepUnit(),
                aiResultIced.scienceRationale(),
                stageResponsesIced,
                conversionsIced
        );

        AdaptedRecipeResponse response = new AdaptedRecipeResponse(
                article.getId(),
                article.getDisplayBeanName(),
                targetGrinder.getId(),
                targetGrinder.getName(),
                grindResultHot.recommendedSetting(),
                grindResultHot.stepUnit(),
                grindResultHot.targetMicronRange(),
                grindResultHot.targetMicron(),
                targetDripper.getId(),
                targetDripper.getName(),
                waterBrand,
                waterBrand.getDisplayName(),
                dominantProfile,
                dominantProfile.getDisplayName(),
                aiResultHot.recommendedWaterTempC(),
                aiResultHot.coffeeAmountG(),
                aiResultHot.totalWaterMl(),
                aiResultHot.ratio(),
                aiResultHot.scienceRationale(),
                stageResponsesHot,
                conversionsHot,
                hotVariant,
                icedVariant
        );

        // 8. Redis 캐싱
        cacheResponse(cacheKey, response);

        return response;
    }

    /**
     * 변환된 맞춤형 레시피를 내 개인 서재(saved_recipes)에 저장합니다.
     * 외부 AI API 및 캐시 연산은 Non-Transactional하게 진행하고,
     * DB 영속화는 SavedRecipeService 전용 트랜잭션으로 위임하여 커넥션 점유를 최소화합니다.
     * 듀얼 저장 시 하위 호환성을 위해 대표(HOT 우선) 레시피의 ID를 반환합니다.
     *
     * @implNote 동시성 충돌 발생 시 DataIntegrityViolationException을 catch하여 재조회하는 멱등성 보장 로직이 포함되어 있습니다.
     *           스프링 트랜잭션의 롤백 전파(Rollback-Only 마킹)로 인한 UnexpectedRollbackException을 방지하기 위해,
     *           본 메서드는 반드시 상위 트랜잭션(@Transactional) 외부(Controller 등)에서 호출되어야 합니다.
     *
     * @param userId 사용자 ID
     * @param articleId 맞춤 변환할 원본 레시피 아티클 ID
     * @param request 장비/생수 맞춤 변환 요청 DTO
     * @return 저장된 대표 레시피 ID (HOT 레시피 우선, 단일 레시피인 경우 해당 ID)
     */
    public Long saveAdaptedRecipe(Long userId, Long articleId, AdaptRecipeRequest request) {
        // 이미 저장된 동일 아티클 맞춤 레시피가 있다면 중복 연산 및 DB Unique 위반을 방어하고 기존 저장 ID를 멱등하게 반환
        var existingRecipes = savedRecipeRepository.findAllByUserIdAndSourceTypeAndSourceId(userId, SourceType.ARTICLE, articleId);
        if (!existingRecipes.isEmpty()) {
            return SavedRecipe.selectRepresentativeId(existingRecipes);
        }

        AdaptedRecipeResponse adapted = adaptRecipe(userId, articleId, request);
        try {
            return savedRecipeService.saveAdaptedRecipe(userId, articleId, adapted);
        } catch (DataIntegrityViolationException e) {
            // 동시 요청으로 다른 스레드가 먼저 저장했을 때, 트랜잭션 경계 바깥에서 안전하게 기존 저장건의 ID 반환
            log.info("맞춤 레시피 저장 중 동시성 충돌 발생. 기존 저장 데이터를 재조회합니다. userId={}, articleId={}", userId, articleId);
            var concurrent = savedRecipeRepository.findAllByUserIdAndSourceTypeAndSourceId(userId, SourceType.ARTICLE, articleId);
            if (!concurrent.isEmpty()) {
                return SavedRecipe.selectRepresentativeId(concurrent);
            }
            throw e;
        }
    }

    private List<AdaptedRecipeResponse.GrindConversionDto> createGrindConversions(
            List<Grinder> grinders, Grinder sourceGrinder, java.math.BigDecimal sourceSetting,
            String brewMethod, boolean isIced, BeanContext beanContext) {
        if (grinders == null || grinders.isEmpty()) {
            return List.of();
        }
        return grinders.stream()
                .map(g -> {
                    var conv = recipeEquipmentResolver.convertGrindSetting(sourceGrinder, sourceSetting, g, brewMethod, isIced, beanContext);
                    return new AdaptedRecipeResponse.GrindConversionDto(
                            g.getId(),
                            g.getBrand() != null ? g.getBrand() : "",
                            g.getName() != null ? g.getName() : "",
                            conv.controlType(),
                            conv.recommendedSetting(),
                            conv.displaySetting(),
                            conv.display(),
                            conv.stepUnit(),
                            conv.targetMicronRange()
                    );
                })
                .toList();
    }

    private Grinder resolveTargetGrinder(AdaptRecipeRequest request, User user) {
        if (request != null && request.grinderId() != null) {
            return grinderRepository.findById(request.grinderId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.GRINDER_NOT_FOUND));
        }
        if (user != null && user.getDefaultGrinder() != null) {
            return user.getDefaultGrinder();
        }
        return grinderRepository.findByOwnerIsNullAndName("C40 MK4")
                .orElseGet(() -> grinderRepository.findByOwnerIsNull(PageRequest.of(0, 1))
                        .getContent()
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR)));
    }

    private Dripper resolveTargetDripper(AdaptRecipeRequest request, User user) {
        if (request != null && request.dripperId() != null) {
            return dripperRepository.findById(request.dripperId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.DRIPPER_NOT_FOUND));
        }
        if (user != null && user.getDefaultDripper() != null) {
            return user.getDefaultDripper();
        }
        return dripperRepository.findByOwnerIsNullAndName("V60")
                .orElseGet(() -> dripperRepository.findByOwnerIsNull(PageRequest.of(0, 1))
                        .getContent()
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR)));
    }

    private WaterBrand resolveWaterBrand(AdaptRecipeRequest request, User user, BeanContext beanContext, DominantFlavorProfile profile) {
        if (request != null && request.waterBrand() != null) {
            return request.waterBrand();
        }
        if (user != null && user.getPreferredWaterBrand() != null) {
            return user.getPreferredWaterBrand();
        }
        return WaterRecommendationEngine.recommend(beanContext, profile);
    }

    private String buildCacheKey(Long articleId, Long grinderId, Long dripperId, WaterBrand waterBrand) {
        return CACHE_KEY_PREFIX + articleId + ":" + grinderId + ":" + dripperId + ":" + waterBrand.name();
    }

    private AdaptedRecipeResponse getCachedResponse(String cacheKey) {
        try {
            String json = redisTemplate.opsForValue().get(cacheKey);
            if (StringUtils.hasText(json)) {
                return objectMapper.readValue(json, AdaptedRecipeResponse.class);
            }
        } catch (Exception e) {
            log.warn("Redis 캐시 역직렬화 실패로 캐시를 무효화합니다 (키: {}): {}", cacheKey, e.getMessage());
            try {
                redisTemplate.delete(cacheKey);
            } catch (Exception ex) {
                log.warn("Redis 손상 캐시 무효화 실패: {}", ex.getMessage());
            }
        }
        return null;
    }

    private void cacheResponse(String cacheKey, AdaptedRecipeResponse response) {
        try {
            String json = objectMapper.writeValueAsString(response);
            redisTemplate.opsForValue().set(cacheKey, json, CACHE_TTL);
        } catch (Exception e) {
            log.warn("Redis 캐시 저장 실패: {}", e.getMessage());
        }
    }
}
