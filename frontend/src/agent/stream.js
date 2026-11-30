/**
 * 读取智能体的 SSE 流。
 *
 * <p>和 sseClient.js 的分帧规则一致，但这里不自动重连：重开同一个 URL 就会重放已生成的片段，
 * 失败后由 UI 决定「重试」而不是偷偷重连。
 */
export async function streamMessage(id, { onMeta, onDelta, onReason, onTool, onDone, onError, signal } = {}) {
  const response = await fetch(`/api/agent/messages/${id}/stream`, {
    credentials: 'include',
    cache: 'no-store',
    headers: { Accept: 'text/event-stream' },
    signal
  })
  if (!response.ok) {
    let message = `流连接失败（${response.status}）`
    try {
      const body = await response.json()
      if (body?.error) message = body.error
    } catch { /* 非 JSON 错误体就保持默认文案 */ }
    throw new Error(message)
  }
  if (!response.body) throw new Error('当前浏览器不支持流式读取')

  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n')
      let index
      while ((index = buffer.indexOf('\n\n')) >= 0) {
        const frame = buffer.slice(0, index)
        buffer = buffer.slice(index + 2)
        dispatch(frame, { onMeta, onDelta, onReason, onTool, onDone, onError })
      }
    }
    if (buffer.trim()) dispatch(buffer, { onMeta, onDelta, onReason, onTool, onDone, onError })
  } finally {
    // 浮窗关闭 / 切页时 abort 后要显式释放 reader，否则连接一直占着
    try { reader.cancel() } catch { /* 已关闭就忽略 */ }
    try { reader.releaseLock() } catch { /* 同上 */ }
  }
}

function dispatch(frame, handlers) {
  let event = 'message'
  const data = []
  for (const line of frame.split('\n')) {
    if (!line || line.startsWith(':')) continue
    if (line.startsWith('event:')) event = line.slice(6).trim()
    else if (line.startsWith('data:')) data.push(line.slice(5).trimStart())
  }
  if (!data.length) return
  let payload
  try { payload = JSON.parse(data.join('\n')) }
  catch { return }
  if (event === 'delta') handlers.onDelta?.(payload.text || '')
  else if (event === 'reason') handlers.onReason?.(payload.text || '')
  else if (event === 'tool') handlers.onTool?.(payload)
  else if (event === 'meta') handlers.onMeta?.(payload)
  else if (event === 'done') handlers.onDone?.(payload)
  else if (event === 'error') handlers.onError?.(payload.message || '生成失败')
}
