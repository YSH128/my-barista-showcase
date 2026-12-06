package com.mybarista.api.global.image.validator;

import com.mybarista.api.global.exception.BusinessException;
import com.mybarista.api.global.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;

/**
 * 업로드 이미지의 용량 및 실제 바이너리 Magic Byte(MIME 타입)를 동기 검증하는 컴포넌트.
 */
@Slf4j
@Component
public class ImageValidator {

    private static final Tika TIKA = new Tika();
    private static final Set<String> DEFAULT_ALLOWED_MIME_TYPES = Set.of(
            "image/jpeg",
            "image/png",
            "image/webp"
    );

    @Value("${image.upload.content-max-size:10485760}")
    private long defaultMaxSize = 10485760L;

    @Value("${image.upload.allowed-types:image/jpeg,image/png,image/webp}")
    private List<String> allowedTypes = List.copyOf(DEFAULT_ALLOWED_MIME_TYPES);

    public void validate(MultipartFile file) {
        validate(file, defaultMaxSize, allowedTypes);
    }

    public void validate(MultipartFile file, long maxFileSize) {
        validate(file, maxFileSize, allowedTypes);
    }

    public void validate(MultipartFile file, long maxFileSize, List<String> customAllowedTypes) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        if (file.getSize() > maxFileSize) {
            throw new BusinessException(ErrorCode.FILE_SIZE_EXCEED);
        }

        List<String> targetAllowedTypes = (customAllowedTypes != null && !customAllowedTypes.isEmpty())
                ? customAllowedTypes
                : List.copyOf(DEFAULT_ALLOWED_MIME_TYPES);

        String detectedMimeType;
        try (InputStream inputStream = file.getInputStream()) {
            detectedMimeType = TIKA.detect(inputStream);
        } catch (IOException e) {
            log.error("Failed to read image stream for MIME detection: {}", file.getOriginalFilename(), e);
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }

        // 확장자/Content-Type 헤더 위변조를 막기 위해 Tika가 판별한 실제 Magic Byte 기준 MIME만 신뢰한다.
        if (detectedMimeType == null || !targetAllowedTypes.contains(detectedMimeType)) {
            log.warn("Rejected unsupported image format. filename={}, declaredContentType={}, detectedMimeType={}",
                    file.getOriginalFilename(), file.getContentType(), detectedMimeType);
            throw new BusinessException(ErrorCode.UNSUPPORTED_IMAGE_FORMAT);
        }
    }
}
