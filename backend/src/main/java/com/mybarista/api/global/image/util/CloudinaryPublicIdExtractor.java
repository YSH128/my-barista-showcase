package com.mybarista.api.global.image.util;

import org.springframework.util.StringUtils;

import java.net.URI;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cloudinary URL에서 변환 옵션 및 버전 세그먼트를 제거하고 순수 public_id를 추출하는 유틸리티.
 */
public final class CloudinaryPublicIdExtractor {

    private static final String UPLOAD_SEGMENT = "/upload/";
    private static final int MAX_PUBLIC_ID_LENGTH = 255;
    // /upload/ 이후 (선택적 변환 세그먼트들 뒤의) v{8자리 이상 타임스탬프}/ 세그먼트 이후 전체를 추출 (일반 폴더명 v1, v2 오인 방지)
    private static final Pattern VERSION_SEGMENT_PATTERN = Pattern.compile("(?:^|/)v\\d{8,}/(.+)$");
    // 버전 없이 변환 옵션만 있는 경우 판별 (예: c_fill,w_300 또는 w_400 등)
    private static final Pattern TRANSFORMATION_SEGMENT_PATTERN =
            Pattern.compile("^(?:[a-zA-Z]{1,3}_[^/]+|[^/]+,[^/]+)$");

    private static final List<String> IMAGE_EXTENSIONS = List.of(".jpg", ".jpeg", ".png", ".webp");

    private CloudinaryPublicIdExtractor() {
    }

    /**
     * 이미지 URL에서 스토리지 식별자(cloudinary_public_id)를 추출합니다.
     * 리사이징 변환 옵션(c_fill,w_300 등) 및 버전(v1710000000) 세그먼트를 정확히 제거하고
     * 폴더+파일명 식별자만 추출합니다.
     */
    public static String extractOrFallback(String imageUrl) {
        if (!StringUtils.hasText(imageUrl)) {
            return "unknown";
        }
        String trimmed = imageUrl.trim();
        try {
            URI uri = URI.create(trimmed);
            String path = uri.getPath();
            if (path != null) {
                int uploadIndex = path.indexOf(UPLOAD_SEGMENT);
                if (uploadIndex >= 0) {
                    String afterUpload = path.substring(uploadIndex + UPLOAD_SEGMENT.length());
                    // 1. v{digits}/ 패턴이 존재하면 그 뒤의 문자열 전체가 public_id
                    Matcher vMatcher = VERSION_SEGMENT_PATTERN.matcher(afterUpload);
                    if (vMatcher.find()) {
                        return truncate(vMatcher.group(1));
                    }
                    // 2. 버전 세그먼트가 없는 경우 앞쪽의 변환 옵션 세그먼트(c_fill,w_300 등) 제거
                    String stripped = stripLeadingTransformations(afterUpload);
                    if (StringUtils.hasText(stripped)) {
                        return truncate(stripped);
                    }
                }
                String strippedPath = path.startsWith("/") ? path.substring(1) : path;
                if (StringUtils.hasText(strippedPath)) {
                    return truncate(strippedPath);
                }
            }
        } catch (IllegalArgumentException ignored) {
            // URI 파싱 실패 시 원본 문자열 fallback 사용
        }
        return truncate(trimmed);
    }

    private static String stripLeadingTransformations(String afterUpload) {
        String[] segments = afterUpload.split("/");
        int startIndex = 0;
        // 마지막 세그먼트(파일명)는 남기고 앞선 세그먼트가 변환 옵션이면 건너뜀
        while (startIndex < segments.length - 1
                && TRANSFORMATION_SEGMENT_PATTERN.matcher(segments[startIndex]).matches()) {
            startIndex++;
        }
        return String.join("/", Arrays.copyOfRange(segments, startIndex, segments.length));
    }

    /**
     * Webhook으로 수신된 public_id로 DB 조회 시, 확장자 유무 및 이중 확장자(.png.png 등) 차이를
     * 모두 포괄하기 위한 후보 키 목록을 반환합니다.
     */
    public static List<String> buildLookupCandidates(String publicId) {
        if (!StringUtils.hasText(publicId)) {
            return List.of();
        }
        String normalized = publicId.trim();
        Set<String> candidates = new LinkedHashSet<>();
        candidates.add(normalized);

        int lastDotIndex = normalized.lastIndexOf('.');
        int lastSlashIndex = normalized.lastIndexOf('/');
        if (lastDotIndex > lastSlashIndex && lastDotIndex > 0) {
            candidates.add(normalized.substring(0, lastDotIndex));
        }

        // CloudinaryService가 public_id에 확장자를 포함해 업로드하면 delivery URL에 포맷 확장자가 한 번 더 붙을 수 있으므로(.png.png 등) 확장자 결합 후보도 항상 포함한다.
        for (String ext : IMAGE_EXTENSIONS) {
            candidates.add(normalized + ext);
        }
        return List.copyOf(candidates);
    }

    private static String truncate(String value) {
        return value.length() > MAX_PUBLIC_ID_LENGTH
                ? value.substring(0, MAX_PUBLIC_ID_LENGTH)
                : value;
    }
}
