import { describe, expect, it, vi, afterEach } from 'vitest'
import { streamMessage } from './stream'

/** 把若干 SSE 帧拼成 ReadableStream，模拟后端流式响应。 */
function sseResponse(frames) {
  const text = frames.map(f => `event: ${f.event}\ndata: ${JSON.stringify(f.data)}\n\n`).join('')
  const encoder = new TextEncoder()
  return {
    ok: true,
    body: {
      getReader() {
        let sent = false
        return {
          read() {
            if (sent) return Promise.resolve({ done: true, value: undefined })
            sent = true
            return Promise.resolve({ done: false, value: encoder.encode(text) })
          },
          cancel() {},
          releaseLock() {}
        }
      }
    }
  }
}

describe('SSE 流事件分发', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('error 事件触发 onError 而不是 onDone', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sseResponse([
      { event: 'error', data: { message: 'CodeBuddy CLI 超过 180 秒没有返回' } }
    ])))
    const onError = vi.fn()
    const onDone = vi.fn()
    await streamMessage(42, { onError, onDone })
    expect(onError).toHaveBeenCalledWith('CodeBuddy CLI 超过 180 秒没有返回')
    expect(onDone).not.toHaveBeenCalled()
  })

  it('正常完成只触发 onDone', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sseResponse([
      { event: 'delta', data: { text: '回答' } },
      { event: 'done', data: { messageId: 42 } }
    ])))
    const onError = vi.fn()
    const onDone = vi.fn()
    const onDelta = vi.fn()
    await streamMessage(42, { onError, onDone, onDelta })
    expect(onDelta).toHaveBeenCalledWith('回答')
    expect(onDone).toHaveBeenCalledWith({ messageId: 42 })
    expect(onError).not.toHaveBeenCalled()
  })

  it('漏接 onError 时 error 事件被安全忽略，不误判为完成', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sseResponse([
      { event: 'error', data: { message: '失败' } }
    ])))
    const onDone = vi.fn()
    // 这正是 AgentChatView 修复前的情形：没传 onError
    await streamMessage(42, { onDone })
    expect(onDone).not.toHaveBeenCalled()
  })
})
