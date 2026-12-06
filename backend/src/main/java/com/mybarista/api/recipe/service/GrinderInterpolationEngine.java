package com.mybarista.api.recipe.service;

import com.mybarista.api.equipment.domain.Grinder;
import com.mybarista.api.recipe.domain.GrindControlType;
import com.mybarista.api.recipe.dto.response.GrindDisplayDto;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Honest Coffee Guide 공인 표준 데이터셋 기반
 * 13종 그라인더 다구간 선형 보간(Piecewise Linear Interpolation) 엔진입니다.
 */
@Slf4j
@Component
public class GrinderInterpolationEngine {

    public record GrindAnchor(int micron, BigDecimal setting) {}

    private static final Map<String, List<GrindAnchor>> ANCHOR_TABLE = new HashMap<>();

    static {
        // 1. Mahlkönig EK43 (0~16 mark)
        ANCHOR_TABLE.put("EK43", List.of(
                new GrindAnchor(180, new BigDecimal("0.0")),
                new GrindAnchor(280, new BigDecimal("2.1")),
                new GrindAnchor(380, new BigDecimal("4.2")),
                new GrindAnchor(550, new BigDecimal("9.3")),
                new GrindAnchor(700, new BigDecimal("13.0")),
                new GrindAnchor(800, new BigDecimal("16.0")),
                new GrindAnchor(1400, new BigDecimal("16.0"))
        ));

        // 2. Timemore Chestnut C2 (0~30 click)
        ANCHOR_TABLE.put("C2", List.of(
                new GrindAnchor(180, new BigDecimal("6.0")),
                new GrindAnchor(280, new BigDecimal("9.0")),
                new GrindAnchor(380, new BigDecimal("12.0")),
                new GrindAnchor(550, new BigDecimal("17.5")),
                new GrindAnchor(700, new BigDecimal("22.0")),
                new GrindAnchor(850, new BigDecimal("25.0")),
                new GrindAnchor(950, new BigDecimal("28.5")),
                new GrindAnchor(1300, new BigDecimal("30.0"))
        ));

        // 3. Comandante C40 MK4 (0~40 click)
        ANCHOR_TABLE.put("C40", List.of(
                new GrindAnchor(180, new BigDecimal("7.0")),
                new GrindAnchor(280, new BigDecimal("11.0")),
                new GrindAnchor(380, new BigDecimal("15.0")),
                new GrindAnchor(550, new BigDecimal("21.0")),
                new GrindAnchor(700, new BigDecimal("26.0")),
                new GrindAnchor(850, new BigDecimal("29.5")),
                new GrindAnchor(990, new BigDecimal("33.0")),
                new GrindAnchor(1100, new BigDecimal("40.0"))
        ));

        // 4. 1Zpresso ZP6 Special (0.0~9.0 mark / 0~90 click)
        ANCHOR_TABLE.put("ZP6", List.of(
                new GrindAnchor(230, new BigDecimal("0.0")),
                new GrindAnchor(280, new BigDecimal("1.2")),
                new GrindAnchor(380, new BigDecimal("2.3")),
                new GrindAnchor(550, new BigDecimal("3.8")),
                new GrindAnchor(700, new BigDecimal("5.2")),
                new GrindAnchor(850, new BigDecimal("6.1")),
                new GrindAnchor(990, new BigDecimal("7.0")),
                new GrindAnchor(1050, new BigDecimal("9.0"))
        ));

        // 5. KINGrinder K6 (0~2.5 rot / 1rot=60 click)
        ANCHOR_TABLE.put("K6", List.of(
                new GrindAnchor(180, new BigDecimal("0.28")),
                new GrindAnchor(280, new BigDecimal("0.43")),
                new GrindAnchor(380, new BigDecimal("0.58")),
                new GrindAnchor(550, new BigDecimal("1.15")),
                new GrindAnchor(700, new BigDecimal("1.28")),
                new GrindAnchor(850, new BigDecimal("1.45")),
                new GrindAnchor(990, new BigDecimal("1.75")),
                new GrindAnchor(1380, new BigDecimal("2.38"))
        ));

        // 6. Timemore Chestnut C3 (0~24 click)
        ANCHOR_TABLE.put("C3", List.of(
                new GrindAnchor(180, new BigDecimal("5.0")),
                new GrindAnchor(280, new BigDecimal("7.5")),
                new GrindAnchor(380, new BigDecimal("10.0")),
                new GrindAnchor(550, new BigDecimal("14.5")),
                new GrindAnchor(700, new BigDecimal("18.0")),
                new GrindAnchor(850, new BigDecimal("20.5")),
                new GrindAnchor(950, new BigDecimal("23.5")),
                new GrindAnchor(1300, new BigDecimal("24.0"))
        ));

        // 7. Baratza Encore 일반 (0~40 mark)
        ANCHOR_TABLE.put("ENCORE", List.of(
                new GrindAnchor(180, new BigDecimal("2.0")),
                new GrindAnchor(280, new BigDecimal("5.0")),
                new GrindAnchor(380, new BigDecimal("8.0")),
                new GrindAnchor(550, new BigDecimal("14.5")),
                new GrindAnchor(700, new BigDecimal("20.0")),
                new GrindAnchor(850, new BigDecimal("25.0")),
                new GrindAnchor(990, new BigDecimal("30.0")),
                new GrindAnchor(1200, new BigDecimal("38.0"))
        ));

        // 8. Hario Smart-G (1~14 click)
        ANCHOR_TABLE.put("SMART_G", List.of(
                new GrindAnchor(230, new BigDecimal("1.2")),
                new GrindAnchor(280, new BigDecimal("2.0")),
                new GrindAnchor(380, new BigDecimal("3.0")),
                new GrindAnchor(550, new BigDecimal("4.7")),
                new GrindAnchor(700, new BigDecimal("6.0")),
                new GrindAnchor(850, new BigDecimal("7.5")),
                new GrindAnchor(990, new BigDecimal("9.2")),
                new GrindAnchor(1200, new BigDecimal("12.6")),
                new GrindAnchor(1400, new BigDecimal("14.0"))
        ));

        // 9. Fellow Ode Gen 2 (1~11 mark, 31스텝)
        ANCHOR_TABLE.put("ODE_GEN2", List.of(
                new GrindAnchor(280, new BigDecimal("2.1")),
                new GrindAnchor(380, new BigDecimal("2.8")),
                new GrindAnchor(550, new BigDecimal("4.5")),
                new GrindAnchor(700, new BigDecimal("5.8")),
                new GrindAnchor(850, new BigDecimal("7.0")),
                new GrindAnchor(990, new BigDecimal("7.8")),
                new GrindAnchor(1160, new BigDecimal("10.1"))
        ));

        // 10. Fellow Ode Gen 1 (1~11 mark, <550μm 미지원)
        ANCHOR_TABLE.put("ODE_GEN1", List.of(
                new GrindAnchor(550, new BigDecimal("2.1")),
                new GrindAnchor(700, new BigDecimal("3.2")),
                new GrindAnchor(850, new BigDecimal("4.5")),
                new GrindAnchor(990, new BigDecimal("5.9")),
                new GrindAnchor(1300, new BigDecimal("8.7")),
                new GrindAnchor(1400, new BigDecimal("11.0"))
        ));

        // 11. 1Zpresso K-Ultra (0~1.5 rot / 1rot=100 click)
        ANCHOR_TABLE.put("K_ULTRA", List.of(
                new GrindAnchor(180, new BigDecimal("0.22")),
                new GrindAnchor(280, new BigDecimal("0.35")),
                new GrindAnchor(380, new BigDecimal("0.47")),
                new GrindAnchor(550, new BigDecimal("0.66")),
                new GrindAnchor(700, new BigDecimal("0.83")),
                new GrindAnchor(850, new BigDecimal("0.88")),
                new GrindAnchor(990, new BigDecimal("1.04")),
                new GrindAnchor(1300, new BigDecimal("1.30"))
        ));

        // 12. Timemore Slim (0~30 click)
        ANCHOR_TABLE.put("SLIM", List.of(
                new GrindAnchor(180, new BigDecimal("6.0")),
                new GrindAnchor(280, new BigDecimal("9.0")),
                new GrindAnchor(380, new BigDecimal("12.0")),
                new GrindAnchor(550, new BigDecimal("17.5")),
                new GrindAnchor(700, new BigDecimal("22.0")),
                new GrindAnchor(850, new BigDecimal("25.0")),
                new GrindAnchor(950, new BigDecimal("30.0"))
        ));

        // 13. Baratza Encore ESP (0~40 mark)
        ANCHOR_TABLE.put("ENCORE_ESP", List.of(
                new GrindAnchor(180, new BigDecimal("0.0")),
                new GrindAnchor(280, new BigDecimal("8.0")),
                new GrindAnchor(380, new BigDecimal("16.0")),
                new GrindAnchor(550, new BigDecimal("21.0")),
                new GrindAnchor(700, new BigDecimal("25.0")),
                new GrindAnchor(850, new BigDecimal("26.5")),
                new GrindAnchor(990, new BigDecimal("31.0")),
                new GrindAnchor(1300, new BigDecimal("37.0")),
                new GrindAnchor(1380, new BigDecimal("40.0"))
        ));
    }

    /**
     * 그라인더 명칭에서 대표 모델 키를 식별합니다.
     */
    public String resolveModelKey(Grinder grinder) {
        if (grinder == null) {
            return null;
        }
        String brand = grinder.getBrand() != null ? grinder.getBrand().trim().toLowerCase() : "";
        String name = grinder.getName() != null ? grinder.getName().trim().toLowerCase() : "";
        String fullInfo = (brand + " " + name).trim();
        if (fullInfo.isEmpty()) {
            return null;
        }

        if (fullInfo.contains("c40") || fullInfo.contains("comandante")) return "C40";
        if (fullInfo.contains("ek43") || fullInfo.contains("mahlkönig") || fullInfo.contains("mahlkonig")) return "EK43";
        if (fullInfo.contains("ode") && (fullInfo.contains("gen 2") || fullInfo.contains("gen2") || fullInfo.contains(" 2") || fullInfo.endsWith("2"))) return "ODE_GEN2";
        if (fullInfo.contains("ode")) return "ODE_GEN1";
        if (fullInfo.contains("esp")) return "ENCORE_ESP";
        if (fullInfo.contains("encore")) return "ENCORE";
        if (fullInfo.contains("k-ultra") || fullInfo.contains("k ultra")) return "K_ULTRA";
        if (fullInfo.contains("zp6")) return "ZP6";
        if (fullInfo.contains("k6") || fullInfo.contains("kingrinder")) return "K6";
        if (fullInfo.contains("c3")) return "C3";
        if (fullInfo.contains("slim")) return "SLIM";
        if (fullInfo.contains("c2")) return "C2";
        if (fullInfo.contains("smart-g") || fullInfo.contains("smart g") || fullInfo.contains("smartg")) return "SMART_G";

        return null;
    }

    /**
     * 순방향 보간: 목표 마이크론(um)을 해당 그라인더의 세팅값으로 환산합니다.
     */
    public BigDecimal interpolateSetting(Grinder grinder, int targetMicron) {
        if (grinder == null) {
            return BigDecimal.ZERO;
        }

        String modelKey = resolveModelKey(grinder);
        List<GrindAnchor> anchors = modelKey != null ? ANCHOR_TABLE.get(modelKey) : null;

        if (anchors == null || anchors.isEmpty()) {
            return grinder.calculateSettingFromMicron(targetMicron);
        }

        BigDecimal rawSetting;
        if (targetMicron <= anchors.getFirst().micron()) {
            rawSetting = anchors.getFirst().setting();
        } else if (targetMicron >= anchors.getLast().micron()) {
            rawSetting = anchors.getLast().setting();
        } else {
            rawSetting = interpolateBetweenAnchors(anchors, targetMicron);
        }

        // 스텝 인터벌 단위 반올림 및 범위 클램핑
        return roundAndClamp(grinder, rawSetting);
    }

    /**
     * 역방향 보간: 특정 그라인더의 세팅값으로부터 기준 마이크론(um)을 역산합니다.
     */
    public int interpolateMicron(Grinder grinder, BigDecimal setting) {
        if (grinder == null || setting == null) {
            return 550; // 기본 V60 마이크론
        }

        String modelKey = resolveModelKey(grinder);
        List<GrindAnchor> anchors = modelKey != null ? ANCHOR_TABLE.get(modelKey) : null;

        if (anchors == null || anchors.isEmpty()) {
            return grinder.calculateMicronFromSetting(setting);
        }

        if (setting.compareTo(anchors.getFirst().setting()) <= 0) {
            return anchors.getFirst().micron();
        }
        if (setting.compareTo(anchors.getLast().setting()) >= 0) {
            return anchors.getLast().micron();
        }

        for (int i = 0; i < anchors.size() - 1; i++) {
            GrindAnchor curr = anchors.get(i);
            GrindAnchor next = anchors.get(i + 1);

            if (setting.compareTo(curr.setting()) >= 0 && setting.compareTo(next.setting()) <= 0) {
                BigDecimal settingDiff = next.setting().subtract(curr.setting());
                if (settingDiff.compareTo(BigDecimal.ZERO) == 0) {
                    return curr.micron();
                }

                BigDecimal ratio = setting.subtract(curr.setting())
                        .divide(settingDiff, 6, RoundingMode.HALF_UP);

                BigDecimal micronDiff = BigDecimal.valueOf(next.micron() - curr.micron());
                return curr.micron() + ratio.multiply(micronDiff).setScale(0, RoundingMode.HALF_UP).intValue();
            }
        }

        return 550;
    }

    /**
     * 그라인더의 메커니즘 제어 유형(ControlType)을 판정합니다.
     */
    public GrindControlType resolveControlType(Grinder grinder) {
        if (grinder == null || !StringUtils.hasText(grinder.getName())) {
            return GrindControlType.CLICK;
        }
        String modelKey = resolveModelKey(grinder);
        if ("ODE_GEN1".equals(modelKey) || "ODE_GEN2".equals(modelKey)) {
            return GrindControlType.DIAL_SUBSTEP;
        }
        if ("K6".equals(modelKey)) {
            return GrindControlType.MULTI_TURN_60;
        }
        if ("K_ULTRA".equals(modelKey) || "ZP6".equals(modelKey)) {
            return GrindControlType.MULTI_TURN_100;
        }
        if ("ENCORE".equals(modelKey) || "ENCORE_ESP".equals(modelKey) || "EK43".equals(modelKey)) {
            return GrindControlType.DIAL_SINGLE;
        }
        return GrindControlType.CLICK;
    }

    /**
     * 그라인더 메커니즘 및 사용자 관용 표현 정책에 따라
     * 주 표기(primary), 보조 표기(secondary), 완성형(fullText), 영문(en) 다단계 표기 DTO를 생성합니다.
     */
    public GrindDisplayDto formatGrindDisplay(Grinder grinder, BigDecimal setting) {
        if (grinder == null || setting == null) {
            return new GrindDisplayDto("", null, "", "");
        }

        String modelKey = resolveModelKey(grinder);
        GrindControlType controlType = resolveControlType(grinder);

        switch (controlType) {
            case CLICK -> {
                int clicks = setting.setScale(0, RoundingMode.HALF_UP).intValue();
                String text = clicks + " 클릭";
                String en = clicks + (clicks == 1 ? " click" : " clicks");
                return new GrindDisplayDto(text, null, text, en);
            }
            case DIAL_SINGLE -> {
                if ("EK43".equals(modelKey)) {
                    double dial = setting.setScale(1, RoundingMode.HALF_UP).doubleValue();
                    String dialStr = String.format(Locale.ROOT, "%.1f", dial);
                    String primary = "다이얼 " + dialStr;
                    return new GrindDisplayDto(primary, null, primary, "Dial " + dialStr);
                }
                int mark = setting.setScale(0, RoundingMode.HALF_UP).intValue();
                String primary = mark + "번";
                String fullText = mark + "번 눈금";
                String en = "Setting " + mark;
                return new GrindDisplayDto(primary, null, fullText, en);
            }
            case DIAL_SUBSTEP -> {
                int major;
                int substep;
                int decimalPart = setting.multiply(BigDecimal.TEN).remainder(BigDecimal.TEN).abs().intValue();

                if (decimalPart <= 2) {
                    major = setting.intValue();
                    substep = decimalPart;
                } else {
                    int index = setting.subtract(BigDecimal.ONE)
                            .multiply(BigDecimal.valueOf(3))
                            .setScale(0, RoundingMode.HALF_UP)
                            .intValue();
                    index = Math.max(0, Math.min(30, index));
                    major = 1 + index / 3;
                    substep = index % 3;
                }

                if (substep == 0) {
                    String primary = major + "번";
                    String fullText = major + "번 눈금";
                    String en = "Setting " + major;
                    return new GrindDisplayDto(primary, null, fullText, en);
                }
                String formatted = String.format(Locale.ROOT, "%d번 (점 %d개)", major, substep);
                String en = String.format(Locale.ROOT, "%d + %d dot", major, substep);
                return new GrindDisplayDto(formatted, null, formatted, en);
            }
            case MULTI_TURN_100 -> {
                int clicks;
                double dial;
                if ("K_ULTRA".equals(modelKey)) {
                    clicks = setting.multiply(BigDecimal.valueOf(100)).setScale(0, RoundingMode.HALF_UP).intValue();
                    dial = clicks / 10.0;
                } else { // ZP6
                    clicks = setting.multiply(BigDecimal.TEN).setScale(0, RoundingMode.HALF_UP).intValue();
                    dial = setting.setScale(1, RoundingMode.HALF_UP).doubleValue();
                }
                String dialStr = String.format(Locale.ROOT, "%.1f", dial);
                String primary = "다이얼 " + dialStr;
                String secondary = clicks + "클릭";
                String fullText = String.format(Locale.ROOT, "다이얼 %s (%d클릭)", dialStr, clicks);
                String en = String.format(Locale.ROOT, "Dial %s (%d clicks)", dialStr, clicks);
                return new GrindDisplayDto(primary, secondary, fullText, en);
            }
            case MULTI_TURN_60 -> {
                int clicks = setting.multiply(BigDecimal.valueOf(60)).setScale(0, RoundingMode.HALF_UP).intValue();
                int rot = clicks / 60;
                int subClicks = clicks % 60;
                String secondary = "총 " + clicks + "클릭";
                if (rot > 0) {
                    String primary = String.format(Locale.ROOT, "%d바퀴 %d", rot, subClicks);
                    String fullText = String.format(Locale.ROOT, "%d바퀴 %d (총 %d클릭)", rot, subClicks, clicks);
                    String en = String.format(Locale.ROOT, "%d lap + %d (%d clicks)", rot, subClicks, clicks);
                    return new GrindDisplayDto(primary, secondary, fullText, en);
                }
                String primary = String.valueOf(subClicks);
                String fullText = String.format(Locale.ROOT, "%d (총 %d클릭)", subClicks, clicks);
                String en = String.format(Locale.ROOT, "%d (%d clicks)", subClicks, clicks);
                return new GrindDisplayDto(primary, secondary, fullText, en);
            }
        }

        int clicks = setting.setScale(0, RoundingMode.HALF_UP).intValue();
        return new GrindDisplayDto(clicks + " 클릭", null, clicks + " 클릭", clicks + " clicks");
    }

    /**
     * 하위 호환성을 위해 완성형 문자열(fullText)을 반환합니다.
     */
    public String formatDisplaySetting(Grinder grinder, BigDecimal setting) {
        return formatGrindDisplay(grinder, setting).fullText();
    }

    private BigDecimal interpolateBetweenAnchors(List<GrindAnchor> anchors, int targetMicron) {
        if (anchors == null || anchors.isEmpty()) {
            return BigDecimal.ZERO;
        }
        if (anchors.size() == 1) {
            return anchors.getFirst().setting();
        }

        for (int i = 0; i < anchors.size() - 1; i++) {
            GrindAnchor curr = anchors.get(i);
            GrindAnchor next = anchors.get(i + 1);

            if (targetMicron >= curr.micron() && targetMicron <= next.micron()) {
                BigDecimal micronDiff = BigDecimal.valueOf(next.micron() - curr.micron());
                if (micronDiff.compareTo(BigDecimal.ZERO) == 0) {
                    return curr.setting();
                }

                BigDecimal ratio = BigDecimal.valueOf(targetMicron - curr.micron())
                        .divide(micronDiff, 6, RoundingMode.HALF_UP);

                BigDecimal settingDiff = next.setting().subtract(curr.setting());
                return curr.setting().add(ratio.multiply(settingDiff));
            }
        }
        return anchors.getLast().setting();
    }

    private BigDecimal roundAndClamp(Grinder grinder, BigDecimal rawSetting) {
        String modelKey = resolveModelKey(grinder);
        BigDecimal setting;

        if ("ODE_GEN1".equals(modelKey) || "ODE_GEN2".equals(modelKey)) {
            // Fellow Ode 31스텝 (1.0~11.0, 3-substep) 양자화 (5.0, 5.1, 5.2, 6.0 등)
            BigDecimal offset = rawSetting.subtract(BigDecimal.ONE);
            int stepIndex = offset.multiply(BigDecimal.valueOf(3)).setScale(0, RoundingMode.HALF_UP).intValue();
            stepIndex = Math.max(0, Math.min(30, stepIndex));

            int major = 1 + stepIndex / 3;
            int substep = stepIndex % 3;
            setting = BigDecimal.valueOf(major).add(BigDecimal.valueOf(substep).multiply(new BigDecimal("0.1")));
        } else if ("K6".equals(modelKey)) {
            // 1회전 60클릭 단위 반올림 후 회전수 환산
            BigDecimal clicks = rawSetting.multiply(BigDecimal.valueOf(60)).setScale(0, RoundingMode.HALF_UP);
            setting = clicks.divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
        } else if ("K_ULTRA".equals(modelKey)) {
            // 1회전 100클릭 단위 반올림 후 회전수 환산
            BigDecimal clicks = rawSetting.multiply(BigDecimal.valueOf(100)).setScale(0, RoundingMode.HALF_UP);
            setting = clicks.divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        } else if ("ZP6".equals(modelKey)) {
            // 1눈금 10클릭 단위 반올림
            BigDecimal clicks = rawSetting.multiply(BigDecimal.TEN).setScale(0, RoundingMode.HALF_UP);
            setting = clicks.divide(BigDecimal.TEN, 1, RoundingMode.HALF_UP);
        } else if ("click".equalsIgnoreCase(grinder.getStepUnit()) || "ENCORE".equals(modelKey) || "ENCORE_ESP".equals(modelKey)) {
            // click 계열 및 멈춤쇠 다이얼(Encore, ESP)은 무조건 정수 반올림
            setting = rawSetting.setScale(0, RoundingMode.HALF_UP);
        } else {
            BigDecimal interval = grinder.getStepInterval() != null && grinder.getStepInterval().compareTo(BigDecimal.ZERO) > 0
                    ? grinder.getStepInterval()
                    : BigDecimal.ONE;

            BigDecimal steps = rawSetting.divide(interval, 0, RoundingMode.HALF_UP);
            setting = steps.multiply(interval);
            int scale = Math.max(interval.scale(), 0);
            setting = setting.setScale(scale, RoundingMode.HALF_UP);
        }

        if (grinder.getMinSetting() != null && setting.compareTo(grinder.getMinSetting()) < 0) {
            log.debug("그라인더 [{}] 분쇄 세팅이 최소 한계치({}) 미만으로 계산되어 클램핑합니다: {}",
                    grinder.getName(), grinder.getMinSetting(), setting);
            setting = grinder.getMinSetting();
        }
        if (grinder.getMaxSetting() != null && setting.compareTo(grinder.getMaxSetting()) > 0) {
            log.debug("그라인더 [{}] 분쇄 세팅이 최대 한계치({}) 초과로 계산되어 클램핑합니다: {}",
                    grinder.getName(), grinder.getMaxSetting(), setting);
            setting = grinder.getMaxSetting();
        }

        return setting;
    }
}
