package com.mybarista.api.global.image.service;

import com.cloudinary.Cloudinary;
import com.cloudinary.Transformation;
import com.cloudinary.utils.ObjectUtils;
import com.mybarista.api.global.exception.BusinessException;
import com.mybarista.api.global.exception.ErrorCode;
import com.mybarista.api.global.image.domain.ImageDomain;
import com.mybarista.api.global.image.validator.ImageValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
@Profile("mvp")
public class CloudinaryService implements ImageStorage {

    private final Cloudinary cloudinary;
    private final ImageValidator imageValidator;

    @Value("${image.upload.profile-max-size:5242880}")
    private long profileMaxSize;

    @Value("${image.upload.content-max-size:10485760}")
    private long contentMaxSize;

    @Value("${image.upload.allowed-types:image/jpeg,image/png,image/webp}")
    private List<String> allowedTypes;

    @Value("${cloudinary.moderation-enabled:false}")
    private boolean moderationEnabled;

    @Value("${cloudinary.webhook-url:}")
    private String webhookUrl;

    @Value("${cloudinary.http.connect-timeout-ms:5000}")
    private int connectTimeoutMs = 5000;

    @Value("${cloudinary.http.connection-request-timeout-ms:5000}")
    private int connectionRequestTimeoutMs = 5000;

    @Value("${cloudinary.http.socket-timeout-ms:30000}")
    private int socketTimeoutMs = 30000;

    @Override
    public UploadResult upload(MultipartFile file, ImageDomain domain) {
        long fileSize = (file != null) ? file.getSize() : -1L;
        String originalFilename = (file != null) ? file.getOriginalFilename() : null;
        long tValidateStart = System.nanoTime();
        long tValidateEnd = -1L;
        long tTempCopyStart = -1L;
        long tTempCopyEnd = -1L;
        long tSdkStart = -1L;
        long tSdkEnd = -1L;
        boolean success = false;
        String errorCode = "NONE";

        File tempFile = null;
        try {
            long targetMaxSize = (domain == ImageDomain.PROFILE) ? profileMaxSize : contentMaxSize;
            imageValidator.validate(file, targetMaxSize, allowedTypes);
            tValidateEnd = System.nanoTime();

            String extension = getExtension(originalFilename);
            String uniqueFileName = domain.getFolderName() + "/" + UUID.randomUUID() + extension;

            // 대용량 파일 다중 업로드 시 JVM 힙 메모리 급증(OOM)을 방지하기 위해 Java NIO 임시 파일을 활용
            // deleteOnExit()는 24시간 가동되는 웹 서버에서 DeleteOnExitHook 정적 컬렉션에 경로가 영구 누적되어 메모리 누수(OOM)를 유발하므로 사용하지 않음
            tTempCopyStart = System.nanoTime();
            Path tempFilePath = Files.createTempFile("upload-", extension);
            tempFile = tempFilePath.toFile();

            try (InputStream inputStream = file.getInputStream()) {
                Files.copy(inputStream, tempFilePath, StandardCopyOption.REPLACE_EXISTING);
            }
            tTempCopyEnd = System.nanoTime();

            Map<String, Object> options = ObjectUtils.asMap(
                    "public_id", uniqueFileName,
                    "resource_type", "auto"
            );
            applyHttpTimeouts(options);

            if (domain == ImageDomain.PROFILE) {
                options.put("transformation", new Transformation<>()
                        .width(400).height(400).crop("thumb").gravity("face")
                        .fetchFormat("webp").quality("auto"));

                // WARNING: Incoming Transformation을 사용하여 원본 이미지를 버리고 리사이즈된 결과만 저장합니다.
                // 스토리지 크레딧 최적화를 위한 결정이며, 추후 고해상도(800px 이상) 프로필이 필요해질 경우
                // 기존 업로드된 이미지는 해상도를 높일 수 없으므로 전체 재업로드 마이그레이션이 필요할 수 있습니다.
            }

            if (moderationEnabled) {
                options.put("moderation", "aws_rek");
                if (StringUtils.hasText(webhookUrl)) {
                    options.put("notification_url", webhookUrl);
                }
            }

            tSdkStart = System.nanoTime();
            @SuppressWarnings("unchecked")
            Map<String, Object> uploadResult = cloudinary.uploader().upload(tempFile, options);
            tSdkEnd = System.nanoTime();

            Object secureUrl = uploadResult.get("secure_url");
            if (secureUrl == null) {
                log.error("Cloudinary upload succeeded but 'secure_url' is missing. result={}", uploadResult);
                throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
            }

            Object returnedPublicId = uploadResult.get("public_id");
            String resolvedPublicId = (returnedPublicId != null && StringUtils.hasText(returnedPublicId.toString()))
                    ? returnedPublicId.toString()
                    : uniqueFileName;

            success = true;
            return new UploadResult(resolvedPublicId, secureUrl.toString());
        } catch (IOException e) {
            errorCode = ErrorCode.INTERNAL_SERVER_ERROR.name();
            log.error("Cloudinary image upload failed for file: {}", originalFilename, e);
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
        } catch (BusinessException e) {
            errorCode = e.getErrorCode().name();
            throw e;
        } catch (RuntimeException e) {
            // Magic Byte만 위변조하고 본문이 손상된 파일 등이 Cloudinary 디코딩 단계에서 400(Invalid image file)으로 거부될 때 500 전파를 막는다.
            if (isUnsupportedFormatError(e)) {
                errorCode = ErrorCode.UNSUPPORTED_IMAGE_FORMAT.name();
                log.warn("Cloudinary rejected corrupted or unsupported image file: filename={}, message={}",
                        originalFilename, e.getMessage());
                throw new BusinessException(ErrorCode.UNSUPPORTED_IMAGE_FORMAT);
            }
            errorCode = ErrorCode.INTERNAL_SERVER_ERROR.name();
            log.error("Unexpected Cloudinary runtime error for file: {}", originalFilename, e);
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
        } finally {
            if (tempFile != null && tempFile.exists() && !tempFile.delete()) {
                log.warn("Failed to delete temporary file: {}", tempFile.getAbsolutePath());
            }
            long now = System.nanoTime();
            log.info("[UPLOAD_TIMING_SVC] domain={}, size={}B, success={}, errorCode={}, tikaValidateMs={}ms, tempCopyMs={}ms, cloudinarySdkMs={}ms",
                    domain,
                    fileSize,
                    success,
                    errorCode,
                    elapsedMs(tValidateStart, tValidateEnd, now),
                    elapsedMs(tTempCopyStart, tTempCopyEnd, now),
                    elapsedMs(tSdkStart, tSdkEnd, now));
        }
    }

    private void applyHttpTimeouts(Map<String, Object> options) {
        // cloudinary-http44 ApiUtils.setTimeouts()는 Integer(ms)로 캐스팅하므로 반드시 Integer 밀리초 값을 전달한다.
        options.put("connect_timeout", connectTimeoutMs);
        options.put("connection_request_timeout", connectionRequestTimeoutMs);
        options.put("timeout", socketTimeoutMs);
    }

    private long elapsedMs(long startNs, long endNs, long fallbackEndNs) {
        if (startNs < 0L) {
            return -1L;
        }
        long resolvedEnd = (endNs >= 0L) ? endNs : fallbackEndNs;
        return (resolvedEnd - startNs) / 1_000_000L;
    }

    private boolean isUnsupportedFormatError(RuntimeException e) {
        String message = e.getMessage();
        if (!StringUtils.hasText(message)) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("invalid image") || lower.contains("unsupported");
    }

    private String getExtension(String fileName) {
        String ext = StringUtils.getFilenameExtension(fileName);
        return ext != null ? "." + ext : "";
    }

    @Override
    public void delete(String storageKey) {
        if (!StringUtils.hasText(storageKey)) {
            return;
        }
        try {
            Map<String, Object> options = new HashMap<>();
            applyHttpTimeouts(options);
            cloudinary.uploader().destroy(storageKey, options);
            log.info("Cloudinary image deleted: {}", storageKey);
        } catch (Exception e) {
            log.error("Failed to delete image from Cloudinary: {}", storageKey, e);
        }
    }
}
