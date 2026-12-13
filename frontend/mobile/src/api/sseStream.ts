import { ApiError, assertStreamingResponseCurrent, rawStreamingFetch } from './client.ts'

/** One dispatched Server-Sent Event. Missing id/retry means the frame carried no such field. */
export type SseFrame = {
  event: string
  data: string
  id?: string
  retry?: number
}

/**
 * Read Server-Sent Events from a path using the shared authenticated streaming transport.
 * Reconnection policy belongs to the caller; this generator only reads and dispatches frames.
 * onOpen fires once after a successful response and reader acquisition, before reading frames.
 * Only blank-line-terminated data events dispatch; EOF discards an incomplete event.
 * id/retry are per-frame wire fields, not inherited state or fabricated reconnect metadata.
 */
export async function* readSseStream(
  path: string,
  init?: RequestInit,
  options?: { onOpen?: () => void },
): AsyncGenerator<SseFrame> {
  const response = await rawStreamingFetch(path, init)
  if (!response.body) {
    if (!response.ok) throw new ApiError(`${response.status} ${response.statusText}`.trim(), '', response.status)
    throw new Error('响应无 body')
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  const signal = init?.signal
  let buffer = ''
  let atEof = false

  let eventName = ''
  let dataLines: string[] = []
  let hasData = false
  let frameId: string | undefined
  let retry: number | undefined

  const dispatch = (): SseFrame | undefined => {
    if (!hasData) {
      eventName = ''
      dataLines = []
      frameId = undefined
      retry = undefined
      return undefined
    }
    const frame: SseFrame = {
      event: eventName || 'message',
      data: dataLines.join('\n'),
      ...(frameId === undefined ? {} : { id: frameId }),
      ...(retry === undefined ? {} : { retry }),
    }
    eventName = ''
    dataLines = []
    hasData = false
    frameId = undefined
    retry = undefined
    return frame
  }

  const processLine = (line: string): SseFrame | undefined => {
    if (line === '') return dispatch()
    if (line.startsWith(':')) return undefined

    const colon = line.indexOf(':')
    const field = colon < 0 ? line : line.slice(0, colon)
    let value = colon < 0 ? '' : line.slice(colon + 1)
    if (value.startsWith(' ')) value = value.slice(1)

    switch (field) {
      case 'event':
        eventName = value
        break
      case 'data':
        hasData = true
        dataLines.push(value)
        break
      case 'id':
        if (!value.includes('\0')) frameId = value
        break
      case 'retry':
        if (/^\d+$/.test(value)) {
          const parsed = Number(value)
          if (Number.isSafeInteger(parsed)) retry = parsed
        }
        break
    }
    return undefined
  }

  const read = (): Promise<ReadableStreamReadResult<Uint8Array>> => {
    signal?.throwIfAborted()
    if (!signal) return reader.read()
    return new Promise((resolve, reject) => {
      const abort = () => reject(signal.reason ?? new DOMException('Aborted', 'AbortError'))
      signal.addEventListener('abort', abort, { once: true })
      reader.read().then(
        result => {
          signal.removeEventListener('abort', abort)
          resolve(result)
        },
        error => {
          signal.removeEventListener('abort', abort)
          reject(error)
        },
      )
    })
  }

  let complete = false
  try {
    if (!response.ok) {
      let text = ''
      for (;;) {
        assertStreamingResponseCurrent(response)
        const { done, value } = await read()
        signal?.throwIfAborted()
        assertStreamingResponseCurrent(response)
        if (done) {
          complete = true
          text += decoder.decode()
          break
        }
        text += decoder.decode(value, { stream: true })
      }
      let message = `${response.status} ${response.statusText}`.trim()
      try {
        const body = JSON.parse(text) as Record<string, unknown> | null
        const detail = [body?.detail, body?.message, body?.errMessage].find(
          (value): value is string => typeof value === 'string' && value.trim().length > 0,
        )
        if (detail) message = detail
      } catch {
        // Non-JSON error bodies retain the HTTP status fallback.
      }
      throw new ApiError(message, '', response.status)
    }
    signal?.throwIfAborted()
    assertStreamingResponseCurrent(response)
    options?.onOpen?.()
    for (;;) {
      signal?.throwIfAborted()
      assertStreamingResponseCurrent(response)
      const { done, value } = await read()
      signal?.throwIfAborted()
      assertStreamingResponseCurrent(response)
      if (done) {
        complete = true
        buffer += decoder.decode()
        atEof = true
      } else {
        buffer += decoder.decode(value, { stream: true })
      }

      let start = 0
      let index = 0
      while (index < buffer.length) {
        const char = buffer[index]
        signal?.throwIfAborted()
        if (char === '\n') {
          const frame = processLine(buffer.slice(start, index))
          start = ++index
          if (frame) {
            assertStreamingResponseCurrent(response)
            yield frame
          }
          continue
        }
        if (char === '\r') {
          if (index + 1 === buffer.length && !atEof) break
          const frame = processLine(buffer.slice(start, index))
          index++
          if (buffer[index] === '\n') index++
          start = index
          if (frame) {
            assertStreamingResponseCurrent(response)
            yield frame
          }
          continue
        }
        index++
      }
      buffer = buffer.slice(start)

      if (complete) {
        if (buffer.length > 0) processLine(buffer)
        break
      }
    }
  } finally {
    if (!complete) {
      try { await reader.cancel() } catch { /* the source may already be aborted or errored */ }
    }
    reader.releaseLock()
  }
}
