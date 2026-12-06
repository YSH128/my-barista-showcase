import { ImageUploadError } from '@shared/api/s3Api'
import { createAbortError, isAbortError } from '@shared/utils/asyncConcurrency'
import {
  BEAN_PRE_RESIZE_MAX_SIZE_MB,
  BYTES_PER_MB,
  IMAGE_DOMAIN_MAX_SIZE_MB,
  getMaxSizeExceededMessage,
  validateImageFile,
  type ImageValidationDomain,
} from '@shared/utils/imageValidation'

export type ImageCompressionPresetName = 'feed' | 'avatar' | 'ocr'
export type SupportedOutputMime = 'image/webp' | 'image/jpeg'

export interface ImageCompressionPreset {
  maxDimension: number
  preferredMimeType: SupportedOutputMime
  preferredQuality: number
  fallbackMimeType: 'image/jpeg'
  fallbackQuality: number
  skipBelowBytes: number
  keepOriginalIfLarger: boolean
}

export const IMAGE_COMPRESSION_PRESETS: Record<
  ImageCompressionPresetName,
  ImageCompressionPreset
> = {
  feed: {
    maxDimension: 1920,
    preferredMimeType: 'image/webp',
    preferredQuality: 0.82,
    fallbackMimeType: 'image/jpeg',
    fallbackQuality: 0.85,
    skipBelowBytes: 300 * 1024,
    keepOriginalIfLarger: true,
  },
  avatar: {
    maxDimension: 512,
    preferredMimeType: 'image/webp',
    preferredQuality: 0.82,
    fallbackMimeType: 'image/jpeg',
    fallbackQuality: 0.85,
    skipBelowBytes: 100 * 1024,
    keepOriginalIfLarger: true,
  },
  ocr: {
    maxDimension: 1024,
    preferredMimeType: 'image/jpeg',
    preferredQuality: 0.8,
    fallbackMimeType: 'image/jpeg',
    fallbackQuality: 0.8,
    skipBelowBytes: 0,
    keepOriginalIfLarger: false,
  },
}

const DOMAIN_TO_COMPRESSION_PRESET: Record<
  ImageValidationDomain,
  ImageCompressionPresetName
> = {
  COFFEE_LOG: 'feed',
  CAFE_LOG: 'feed',
  RECIPE_ARTICLE: 'feed',
  PROFILE: 'avatar',
  BEAN_EXTRACTION: 'ocr',
}

export function getCompressionPresetForDomain(
  domain?: ImageValidationDomain
): ImageCompressionPresetName {
  if (!domain) return 'feed'
  return DOMAIN_TO_COMPRESSION_PRESET[domain]
}

let cachedWebpEncodeSupport: boolean | null = null

/** 테스트 격리를 위한 WebP 인코딩 지원 캐시 초기화 */
export function resetWebpSupportCacheForTest(): void {
  cachedWebpEncodeSupport = null
}

/**
 * 이미지 리사이징 시 가로/세로 최대 길이를 넘지 않도록 축소 비율을 계산합니다.
 * 원본 크기가 최대 길이 이하인 경우 업스케일링하지 않고 원본 크기를 반환하며,
 * 극단적 종횡비 축소 시에도 최소 1px 이상을 보장합니다.
 */
export function calculateResizeDimensions(
  width: number,
  height: number,
  maxDimension = 1024
): { width: number; height: number } {
  if (width <= 0 || height <= 0) {
    return { width: Math.max(0, width), height: Math.max(0, height) }
  }

  const maxOriginal = Math.max(width, height)
  if (maxOriginal <= maxDimension) {
    return { width, height }
  }

  const ratio = maxDimension / maxOriginal
  return {
    width: Math.max(1, Math.round(width * ratio)),
    height: Math.max(1, Math.round(height * ratio)),
  }
}

interface DecodedImageSource {
  source: CanvasImageSource
  width: number
  height: number
  release: () => void
}

async function loadDrawableImageSource(
  file: File,
  signal?: AbortSignal
): Promise<DecodedImageSource> {
  if (signal?.aborted) {
    throw createAbortError()
  }

  let imageBitmap: ImageBitmap | null = null

  if (typeof window !== 'undefined' && typeof window.createImageBitmap === 'function') {
    try {
      imageBitmap = await window.createImageBitmap(file, {
        imageOrientation: 'from-image',
      })
    } catch {
      // Safari 구버전 등에서 imageOrientation 옵션이 예외를 던질 수 있으므로 HTMLImageElement 폴백으로 진행
      imageBitmap = null
    }
  }

  if (signal?.aborted) {
    imageBitmap?.close()
    throw createAbortError()
  }

  if (imageBitmap) {
    return {
      source: imageBitmap,
      width: imageBitmap.width,
      height: imageBitmap.height,
      release: () => {
        imageBitmap.close()
      },
    }
  }

  const objectUrl = URL.createObjectURL(file)
  let revoked = false
  const revokeOnce = () => {
    if (revoked) return
    revoked = true
    try {
      URL.revokeObjectURL(objectUrl)
    } catch {
      // ignore in non-DOM test environments
    }
  }

  try {
    const imgElement = await new Promise<HTMLImageElement>((resolve, reject) => {
      const img = new Image()
      let settled = false

      const cleanupListeners = () => {
        img.onload = null
        img.onerror = null
        if (signal && onAbort) {
          signal.removeEventListener('abort', onAbort)
        }
      }

      const onAbort = () => {
        if (settled) return
        settled = true
        cleanupListeners()
        img.src = ''
        reject(createAbortError())
      }

      if (signal) {
        if (signal.aborted) {
          onAbort()
          return
        }
        signal.addEventListener('abort', onAbort, { once: true })
      }

      img.onload = () => {
        if (settled) return
        settled = true
        cleanupListeners()
        resolve(img)
      }
      img.onerror = () => {
        if (settled) return
        settled = true
        cleanupListeners()
        reject(new Error('이미지를 로드할 수 없습니다.'))
      }
      img.src = objectUrl
    })

    if (signal?.aborted) {
      revokeOnce()
      throw createAbortError()
    }

    return {
      source: imgElement,
      width: imgElement.naturalWidth || imgElement.width,
      height: imgElement.naturalHeight || imgElement.height,
      release: revokeOnce,
    }
  } catch (error) {
    revokeOnce()
    throw error
  }
}

async function encodeCanvasWithMime(
  canvas: HTMLCanvasElement,
  ctx: CanvasRenderingContext2D,
  source: CanvasImageSource,
  width: number,
  height: number,
  targetMime: SupportedOutputMime,
  quality: number
): Promise<Blob | null> {
  ctx.clearRect(0, 0, width, height)

  // JPEG는 투명 알파를 지원하지 않으므로 실제 출력이 JPEG인 경우에만 흰색 배경으로 채움
  // WebP 인코딩 시에는 배경을 채우지 않아 투명 PNG 알파 채널을 그대로 보존
  if (targetMime === 'image/jpeg') {
    ctx.fillStyle = '#FFFFFF'
    ctx.fillRect(0, 0, width, height)
  }

  ctx.drawImage(source, 0, 0, width, height)

  return await new Promise<Blob | null>((resolve) => {
    canvas.toBlob((blob) => resolve(blob), targetMime, quality)
  })
}

function normalizeOutputFileName(
  originalName: string,
  mimeType: SupportedOutputMime,
  defaultBaseName = 'image'
): string {
  const ext = mimeType === 'image/webp' ? '.webp' : '.jpg'
  const trimmed = originalName.trim()
  if (!trimmed) {
    return `${defaultBaseName}${ext}`
  }
  const baseName = trimmed.replace(/\.[^/.]+$/, '')
  return `${baseName}${ext}`
}

export interface CompressImageOptions {
  domain?: ImageValidationDomain
  preset?: ImageCompressionPresetName
  signal?: AbortSignal
}

/**
 * 업로드 전 클라이언트 이미지를 프리셋(feed / avatar / ocr)에 맞춰 리사이징·압축합니다.
 * - 투명 PNG 보존: WebP 우선 인코딩 시에는 알파 채널을 유지하고, JPEG 폴백 시에만 #FFFFFF 배경 채움
 * - 스킵 가드: (1) 이미 작은 해상도·용량 이하 원본 스킵, (2) 압축 후 크기가 원본 이상이면 원본 반환
 * - Fail-Safe: AbortError 이외의 디코딩/인코딩 오류 및 0바이트 결과 시 검증된 원본 File을 반환
 */
export async function compressImageForUpload(
  file: File,
  options: CompressImageOptions = {}
): Promise<File> {
  const { domain, preset: explicitPreset, signal } = options

  if (signal?.aborted) {
    throw createAbortError()
  }

  const presetKey = explicitPreset ?? getCompressionPresetForDomain(domain)
  const preset = IMAGE_COMPRESSION_PRESETS[presetKey]

  try {
    const decoded = await loadDrawableImageSource(file, signal)

    try {
      if (signal?.aborted) {
        throw createAbortError()
      }

      if (decoded.width <= 0 || decoded.height <= 0) {
        throw new Error('유효하지 않은 이미지 해상도입니다.')
      }

      // 스킵 가드 1: 장변 제한 이하이면서 스킵 용량 임계치 이하인 경우 원본 화질 보존
      if (
        preset.skipBelowBytes > 0 &&
        Math.max(decoded.width, decoded.height) <= preset.maxDimension &&
        file.size <= preset.skipBelowBytes
      ) {
        return file
      }

      const { width: targetWidth, height: targetHeight } = calculateResizeDimensions(
        decoded.width,
        decoded.height,
        preset.maxDimension
      )

      const canvas = document.createElement('canvas')
      canvas.width = targetWidth
      canvas.height = targetHeight

      try {
        const ctx = canvas.getContext('2d')
        if (!ctx) {
          throw new Error('Canvas 2D 컨텍스트를 생성할 수 없습니다.')
        }

        let outputBlob: Blob | null = null
        let outputMime: SupportedOutputMime = preset.fallbackMimeType

        if (
          preset.preferredMimeType === 'image/webp' &&
          cachedWebpEncodeSupport !== false
        ) {
          const webpBlob = await encodeCanvasWithMime(
            canvas,
            ctx,
            decoded.source,
            targetWidth,
            targetHeight,
            'image/webp',
            preset.preferredQuality
          )

          if (signal?.aborted) {
            throw createAbortError()
          }

          if (webpBlob && webpBlob.size > 0 && webpBlob.type === 'image/webp') {
            cachedWebpEncodeSupport = true
            outputBlob = webpBlob
            outputMime = 'image/webp'
          } else {
            cachedWebpEncodeSupport = false
            outputBlob = await encodeCanvasWithMime(
              canvas,
              ctx,
              decoded.source,
              targetWidth,
              targetHeight,
              preset.fallbackMimeType,
              preset.fallbackQuality
            )
            outputMime = preset.fallbackMimeType
          }
        } else {
          const fallbackQuality =
            preset.preferredMimeType === preset.fallbackMimeType
              ? preset.preferredQuality
              : preset.fallbackQuality
          outputBlob = await encodeCanvasWithMime(
            canvas,
            ctx,
            decoded.source,
            targetWidth,
            targetHeight,
            preset.fallbackMimeType,
            fallbackQuality
          )
          outputMime = preset.fallbackMimeType
        }

        if (signal?.aborted) {
          throw createAbortError()
        }

        if (!outputBlob || outputBlob.size === 0) {
          console.warn(
            '[imageResize] 압축 결과물이 비어 있어 검증된 원본 파일을 사용합니다.'
          )
          return file
        }

        // 스킵 가드 2: 압축본이 원본보다 크거나 같으면 원본 유지
        if (preset.keepOriginalIfLarger && outputBlob.size >= file.size) {
          return file
        }

        const outputName = normalizeOutputFileName(file.name, outputMime)
        return new File([outputBlob], outputName, {
          type: outputMime,
          lastModified: Date.now(),
        })
      } finally {
        canvas.width = 0
        canvas.height = 0
      }
    } finally {
      decoded.release()
    }
  } catch (error) {
    if (isAbortError(error) || signal?.aborted) {
      throw createAbortError()
    }
    console.warn(
      '[imageResize] 이미지 압축 전처리 실패로 검증된 원본 파일을 사용합니다:',
      error
    )
    return file
  }
}

export interface ImageResizeOptions {
  maxDimension?: number
  quality?: number
}

/**
 * 원두 포장지 / 스펙 카드 이미지를 브라우저 Canvas를 통해 리사이징 및 압축합니다.
 * - 최대 해상도: 1024px 이내 (기본값)
 * - 압축 형식: image/jpeg, 품질 0.8
 * - 투명 배경 PNG 대응: 캔버스 배경을 흰색(#FFFFFF)으로 미리 채움
 * - EXIF 방향 보정: createImageBitmap(..., { imageOrientation: 'from-image' }) 우선 활용
 */
export async function resizeImageForBeanExtraction(
  file: File,
  options: ImageResizeOptions = {}
): Promise<File> {
  const { maxDimension = 1024, quality = 0.8 } = options

  const validation = await validateImageFile(file, {
    domain: 'BEAN_EXTRACTION',
    maxSizeMb: BEAN_PRE_RESIZE_MAX_SIZE_MB,
  })
  if (!validation.valid) {
    throw new ImageUploadError(validation.message, {
      status: validation.code === 'FILE_SIZE_EXCEED' ? 413 : 400,
      code: validation.code === 'EMPTY_FILE' ? 'INVALID_INPUT_VALUE' : validation.code,
    })
  }

  const decoded = await loadDrawableImageSource(file)
  const canvas = document.createElement('canvas')

  try {
    const { width: targetWidth, height: targetHeight } = calculateResizeDimensions(
      decoded.width,
      decoded.height,
      maxDimension
    )

    canvas.width = targetWidth
    canvas.height = targetHeight

    const ctx = canvas.getContext('2d')
    if (!ctx) {
      throw new Error('Canvas 2D 컨텍스트를 생성할 수 없습니다.')
    }

    const blob = await encodeCanvasWithMime(
      canvas,
      ctx,
      decoded.source,
      targetWidth,
      targetHeight,
      'image/jpeg',
      quality
    )
    if (!blob) {
      throw new Error('이미지 압축 변환에 실패했습니다.')
    }

    const outputName = normalizeOutputFileName(file.name, 'image/jpeg', 'bean_image')
    const resizedFile = new File([blob], outputName, {
      type: 'image/jpeg',
      lastModified: Date.now(),
    })

    const maxBeanBytes = IMAGE_DOMAIN_MAX_SIZE_MB.BEAN_EXTRACTION * BYTES_PER_MB
    if (resizedFile.size > maxBeanBytes) {
      throw new ImageUploadError(
        getMaxSizeExceededMessage(IMAGE_DOMAIN_MAX_SIZE_MB.BEAN_EXTRACTION, 'BEAN_EXTRACTION'),
        { status: 413, code: 'FILE_SIZE_EXCEED' }
      )
    }

    return resizedFile
  } finally {
    canvas.width = 0
    canvas.height = 0
    decoded.release()
  }
}
