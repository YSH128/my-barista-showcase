export interface ConcurrencyLimiter {
  run<T>(task: () => Promise<T>, signal?: AbortSignal): Promise<T>
  getActiveCount(): number
  getPendingCount(): number
}

interface QueueEntry {
  resolve: () => void
  reject: (reason?: unknown) => void
  signal?: AbortSignal
  cleanupListener?: () => void
}

export function createAbortError(message = '작업이 취소되었습니다.'): DOMException {
  return new DOMException(message, 'AbortError')
}

export function isAbortError(error: unknown): boolean {
  if (error instanceof DOMException) {
    return error.name === 'AbortError'
  }
  return error instanceof Error && error.name === 'AbortError'
}

/**
 * AbortSignal을 지원하는 경량 FIFO 동시성 제한기(세마포어)를 생성합니다.
 * 대기 중 취소 시 즉시 대기열에서 제거하며, 실행 중 예외 발생 시에도 try/finally로 슬롯을 반드시 반환합니다.
 */
export function createConcurrencyLimiter(limit: number): ConcurrencyLimiter {
  const normalizedLimit = Math.max(1, Math.floor(Number.isFinite(limit) ? limit : 1))
  let activeCount = 0
  const queue: QueueEntry[] = []

  const acquire = (signal?: AbortSignal): Promise<void> => {
    if (signal?.aborted) {
      return Promise.reject(createAbortError())
    }

    if (activeCount < normalizedLimit) {
      activeCount += 1
      return Promise.resolve()
    }

    return new Promise<void>((resolve, reject) => {
      const entry: QueueEntry = {
        resolve,
        reject,
        signal,
      }

      if (signal) {
        const onAbort = () => {
          const idx = queue.indexOf(entry)
          if (idx !== -1) {
            queue.splice(idx, 1)
          }
          entry.cleanupListener = undefined
          reject(createAbortError())
        }
        signal.addEventListener('abort', onAbort, { once: true })
        entry.cleanupListener = () => {
          signal.removeEventListener('abort', onAbort)
        }
      }

      queue.push(entry)
    })
  }

  const release = () => {
    activeCount = Math.max(0, activeCount - 1)

    while (activeCount < normalizedLimit && queue.length > 0) {
      const next = queue.shift()
      if (!next) break

      next.cleanupListener?.()
      next.cleanupListener = undefined

      if (next.signal?.aborted) {
        next.reject(createAbortError())
        continue
      }

      activeCount += 1
      next.resolve()
    }
  }

  return {
    async run<T>(task: () => Promise<T>, signal?: AbortSignal): Promise<T> {
      await acquire(signal)
      try {
        if (signal?.aborted) {
          throw createAbortError()
        }
        return await task()
      } finally {
        release()
      }
    },
    getActiveCount: () => activeCount,
    getPendingCount: () => queue.length,
  }
}
