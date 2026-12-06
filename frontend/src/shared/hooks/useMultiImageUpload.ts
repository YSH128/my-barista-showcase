import axios from 'axios'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { uploadImage, parseImageApiError } from '@shared/api/s3Api'
import { useToastStore } from '@shared/store/useToastStore'
import {
  createConcurrencyLimiter,
  isAbortError,
  type ConcurrencyLimiter,
} from '@shared/utils/asyncConcurrency'
import { compressImageForUpload } from '@shared/utils/imageResize'
import {
  MAX_IMAGE_COUNT,
  validateImageFile,
  validateImageUrlsForSubmit,
} from '@shared/utils/imageValidation'

export const MULTI_IMAGE_COMPRESS_CONCURRENCY = 2
export const MULTI_IMAGE_UPLOAD_CONCURRENCY = 2

export type MultiImageUploadDomain = 'COFFEE_LOG' | 'CAFE_LOG'
export type PhotoSlotStatus = 'uploading' | 'uploaded' | 'error'

export interface PhotoSlot {
  id: string
  fileName: string
  previewUrl: string
  uploadedUrl: string | null
  status: PhotoSlotStatus
  errorMessage?: string
  isObjectUrl: boolean
}

export interface UseMultiImageUploadOptions {
  domain: MultiImageUploadDomain
  initialUrls?: readonly string[]
  maxCount?: number
  maxSizeMb?: number
}

export interface MultiImageUploadController {
  slots: PhotoSlot[]
  uploadedUrls: string[]
  isUploading: boolean
  hasErrors: boolean
  addFiles: (fileInput: FileList | File[]) => Promise<void>
  replaceSlotFile: (slotId: string, file: File) => Promise<void>
  removeSlot: (slotId: string) => void
}

export interface UseMultiImageUploadReturn extends MultiImageUploadController {
  canProceed: boolean
  clearAll: () => void
}

function createSlotId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `photo_${Date.now()}_${Math.random().toString(36).slice(2, 9)}`
}

function normalizeInitialUrls(
  initialUrls?: readonly string[],
  maxCount = MAX_IMAGE_COUNT
): string[] {
  if (!initialUrls || initialUrls.length === 0) return []
  return initialUrls
    .map((url) => url.trim())
    .filter((url) => url.length > 0)
    .slice(0, maxCount)
}

function buildInitialSlots(urls: readonly string[]): PhotoSlot[] {
  return urls.map((url, index) => ({
    id: `initial_${index}`,
    fileName: `uploaded_${index + 1}`,
    previewUrl: url,
    uploadedUrl: url,
    status: 'uploaded' as const,
    isObjectUrl: false,
  }))
}

export interface SlotUploadPipelineDeps {
  validate?: typeof validateImageFile
  compress?: typeof compressImageForUpload
  upload?: typeof uploadImage
}

export type SlotUploadPipelineResult =
  | { status: 'uploaded'; uploadedUrl: string }
  | { status: 'validation_error'; message: string }
  | { status: 'aborted' }

/**
 * 단일 슬롯의 검증 → 동시성 제한 압축(최대 2) → 동시성 제한 업로드(최대 2) 파이프라인을 실행합니다.
 */
export async function executeSlotUploadPipeline(params: {
  file: File
  domain: MultiImageUploadDomain
  maxSizeMb: number
  signal: AbortSignal
  isStale: () => boolean
  compressLimiter: ConcurrencyLimiter
  uploadLimiter: ConcurrencyLimiter
  deps?: SlotUploadPipelineDeps
}): Promise<SlotUploadPipelineResult> {
  const {
    file,
    domain,
    maxSizeMb,
    signal,
    isStale,
    compressLimiter,
    uploadLimiter,
    deps,
  } = params

  const validateFn = deps?.validate ?? validateImageFile
  const compressFn = deps?.compress ?? compressImageForUpload
  const uploadFn = deps?.upload ?? uploadImage

  const validation = await validateFn(file, { domain, maxSizeMb })
  if (isStale() || signal.aborted) {
    return { status: 'aborted' }
  }

  if (!validation.valid) {
    return { status: 'validation_error', message: validation.message }
  }

  const preparedFile = await compressLimiter.run(
    () => compressFn(file, { domain, signal }),
    signal
  )
  if (isStale() || signal.aborted) {
    return { status: 'aborted' }
  }

  const uploadedUrl = await uploadLimiter.run(
    () => uploadFn(preparedFile, domain, { signal }),
    signal
  )
  if (isStale() || signal.aborted) {
    return { status: 'aborted' }
  }

  return { status: 'uploaded', uploadedUrl }
}

export function useMultiImageUpload({
  domain,
  initialUrls,
  maxCount = MAX_IMAGE_COUNT,
  maxSizeMb = 10,
}: UseMultiImageUploadOptions): UseMultiImageUploadReturn {
  const showToast = useToastStore((state) => state.showToast)
  const compressLimiterRef = useRef<ConcurrencyLimiter | null>(null)
  const uploadLimiterRef = useRef<ConcurrencyLimiter | null>(null)
  const normalizedInitialUrlsJson = JSON.stringify(normalizeInitialUrls(initialUrls, maxCount))

  const [slots, setSlots] = useState<PhotoSlot[]>(() =>
    buildInitialSlots(JSON.parse(normalizedInitialUrlsJson) as string[])
  )
  const [hasInteracted, setHasInteracted] = useState(false)

  const deferredInitialSlots = useMemo<PhotoSlot[] | null>(() => {
    if (hasInteracted || slots.length > 0 || normalizedInitialUrlsJson === '[]') {
      return null
    }
    return buildInitialSlots(JSON.parse(normalizedInitialUrlsJson) as string[])
  }, [hasInteracted, normalizedInitialUrlsJson, slots.length])

  const activeSlots = deferredInitialSlots ?? slots

  const slotsRef = useRef<PhotoSlot[]>(activeSlots)
  const abortControllersRef = useRef<Map<string, AbortController>>(new Map())
  const requestTokensRef = useRef<Map<string, number>>(new Map())
  const activeObjectUrlsRef = useRef<Set<string>>(new Set())

  useEffect(() => {
    // 사용자 조작 전 비동기 initialUrls 도착 시 addFiles/removeSlot 등이 최신 초기 슬롯을 참조하도록 Ref 동기화
    if (!hasInteracted && slots.length === 0) {
      slotsRef.current = deferredInitialSlots ?? []
    }
  }, [deferredInitialSlots, hasInteracted, slots.length])

  const updateSlots = useCallback((updater: (prev: PhotoSlot[]) => PhotoSlot[]) => {
    // React 19 배치 렌더링 중 연속 호출 시에도 최신 슬롯(ObjectURL 포함)을 동기 추적하도록 Ref를 먼저 갱신
    const next = updater(slotsRef.current)
    slotsRef.current = next
    setHasInteracted(true)
    setSlots(next)
  }, [])

  const createSlotObjectUrl = useCallback((file: File): string => {
    const previewUrl = URL.createObjectURL(file)
    activeObjectUrlsRef.current.add(previewUrl)
    return previewUrl
  }, [])

  const revokeObjectUrlIfNeeded = useCallback((url: string, isObjectUrl: boolean) => {
    if (!isObjectUrl || !url) return
    activeObjectUrlsRef.current.delete(url)
    try {
      URL.revokeObjectURL(url)
    } catch {
      // ignore in non-DOM test environments
    }
  }, [])

  const revokeSlotObjectUrl = useCallback(
    (slot: Pick<PhotoSlot, 'previewUrl' | 'isObjectUrl'> | undefined) => {
      if (!slot) return
      revokeObjectUrlIfNeeded(slot.previewUrl, slot.isObjectUrl)
    },
    [revokeObjectUrlIfNeeded]
  )

  useEffect(() => {
    const controllers = abortControllersRef.current
    const urls = activeObjectUrlsRef.current
    return () => {
      controllers.forEach((controller) => controller.abort())
      controllers.clear()
      urls.forEach((url) => {
        try {
          URL.revokeObjectURL(url)
        } catch {
          // ignore
        }
      })
      urls.clear()
    }
  }, [])

  const processUploadForSlot = useCallback(
    async (slotId: string, file: File) => {
      const prevController = abortControllersRef.current.get(slotId)
      if (prevController) {
        prevController.abort()
      }

      const controller = new AbortController()
      abortControllersRef.current.set(slotId, controller)
      const nextToken = (requestTokensRef.current.get(slotId) ?? 0) + 1
      requestTokensRef.current.set(slotId, nextToken)

      const isStale = () =>
        requestTokensRef.current.get(slotId) !== nextToken ||
        !slotsRef.current.some((s) => s.id === slotId)

      try {
        const compressLimiter =
          compressLimiterRef.current ??
          (compressLimiterRef.current = createConcurrencyLimiter(
            MULTI_IMAGE_COMPRESS_CONCURRENCY
          ))
        const uploadLimiter =
          uploadLimiterRef.current ??
          (uploadLimiterRef.current = createConcurrencyLimiter(
            MULTI_IMAGE_UPLOAD_CONCURRENCY
          ))

        const result = await executeSlotUploadPipeline({
          file,
          domain,
          maxSizeMb,
          signal: controller.signal,
          isStale,
          compressLimiter,
          uploadLimiter,
        })

        if (result.status === 'aborted' || isStale()) return

        if (result.status === 'validation_error') {
          updateSlots((prev) =>
            prev.map((slot) =>
              slot.id === slotId
                ? {
                    ...slot,
                    status: 'error',
                    uploadedUrl: null,
                    errorMessage: result.message,
                  }
                : slot
            )
          )
          return
        }

        updateSlots((prev) =>
          prev.map((slot) =>
            slot.id === slotId
              ? {
                  ...slot,
                  uploadedUrl: result.uploadedUrl,
                  status: 'uploaded',
                  errorMessage: undefined,
                }
              : slot
          )
        )
      } catch (error) {
        if (axios.isCancel(error) || isAbortError(error) || isStale()) return
        const parsed = parseImageApiError(error, domain, 'upload')
        updateSlots((prev) =>
          prev.map((slot) =>
            slot.id === slotId
              ? {
                  ...slot,
                  uploadedUrl: null,
                  status: 'error',
                  errorMessage: parsed.message,
                }
              : slot
          )
        )
      } finally {
        if (abortControllersRef.current.get(slotId) === controller) {
          abortControllersRef.current.delete(slotId)
        }
      }
    },
    [domain, maxSizeMb, updateSlots]
  )

  const addFiles = useCallback(
    async (fileInput: FileList | File[]) => {
      const incoming = Array.from(fileInput)
      if (incoming.length === 0) return

      const remaining = maxCount - slotsRef.current.length
      if (remaining <= 0) {
        showToast({ message: `사진은 최대 ${maxCount}장까지 첨부할 수 있습니다.` })
        return
      }

      const acceptedFiles = incoming.slice(0, remaining)
      if (incoming.length > remaining) {
        showToast({
          message: `사진은 최대 ${maxCount}장까지 첨부할 수 있습니다. (${acceptedFiles.length}장만 추가됨)`,
        })
      }

      const newSlots: PhotoSlot[] = acceptedFiles.map((file) => ({
        id: createSlotId(),
        fileName: file.name || 'image.jpg',
        previewUrl: createSlotObjectUrl(file),
        uploadedUrl: null,
        status: 'uploading',
        isObjectUrl: true,
      }))

      updateSlots((prev) => [...prev, ...newSlots])

      await Promise.allSettled(
        newSlots.map((slot, index) => processUploadForSlot(slot.id, acceptedFiles[index]))
      )
    },
    [createSlotObjectUrl, maxCount, processUploadForSlot, showToast, updateSlots]
  )

  const replaceSlotFile = useCallback(
    async (slotId: string, file: File) => {
      const target = slotsRef.current.find((s) => s.id === slotId)
      if (!target) return

      const newPreviewUrl = createSlotObjectUrl(file)

      updateSlots((prev) =>
        prev.map((slot) =>
          slot.id === slotId
            ? {
                ...slot,
                fileName: file.name || slot.fileName,
                previewUrl: newPreviewUrl,
                uploadedUrl: null,
                status: 'uploading',
                errorMessage: undefined,
                isObjectUrl: true,
              }
            : slot
        )
      )
      revokeSlotObjectUrl(target)

      await processUploadForSlot(slotId, file)
    },
    [createSlotObjectUrl, processUploadForSlot, revokeSlotObjectUrl, updateSlots]
  )

  const removeSlot = useCallback(
    (slotId: string) => {
      const controller = abortControllersRef.current.get(slotId)
      if (controller) {
        controller.abort()
        abortControllersRef.current.delete(slotId)
      }
      requestTokensRef.current.delete(slotId)

      const target = slotsRef.current.find((s) => s.id === slotId)
      updateSlots((prev) => prev.filter((slot) => slot.id !== slotId))
      revokeSlotObjectUrl(target)
    },
    [revokeSlotObjectUrl, updateSlots]
  )

  const clearAll = useCallback(() => {
    abortControllersRef.current.forEach((controller) => controller.abort())
    abortControllersRef.current.clear()
    requestTokensRef.current.clear()
    const prevSlots = slotsRef.current
    updateSlots(() => [])
    prevSlots.forEach(revokeSlotObjectUrl)
  }, [revokeSlotObjectUrl, updateSlots])

  const uploadedUrls = activeSlots
    .filter((slot): slot is PhotoSlot & { uploadedUrl: string } => slot.status === 'uploaded' && Boolean(slot.uploadedUrl))
    .map((slot) => slot.uploadedUrl)

  const isUploading = activeSlots.some((slot) => slot.status === 'uploading')
  const hasErrors = activeSlots.some((slot) => slot.status === 'error')
  const urlValidation = validateImageUrlsForSubmit(uploadedUrls, { minCount: 1, maxCount })
  const canProceed = !isUploading && !hasErrors && urlValidation.valid

  return {
    slots: activeSlots,
    uploadedUrls,
    isUploading,
    hasErrors,
    canProceed,
    addFiles,
    replaceSlotFile,
    removeSlot,
    clearAll,
  }
}
