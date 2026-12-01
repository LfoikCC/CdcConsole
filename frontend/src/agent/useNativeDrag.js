import { ref } from 'vue'

/**
 * 原生拖动：位置直接写 DOM style，不走 Vue 的 :style 绑定。
 *
 * <p>为什么不用响应式：Vue 在 position 变化时会替换元素，导致紧随 pointerup 的 click
 * 落在旧元素上而丢失，按钮就点不开了。直接改 el.style 不触发重渲染，click 一定正常。
 * 位置存 localStorage，拖动结束后才写，避免拖动过程频繁落盘。
 */
export function useNativeDrag(key) {
  const elRef = ref(null)
  let state = null

  /** 把元素放到指定坐标，并夹在可视区内。 */
  function placeAt(left, top) {
    const el = elRef.value
    if (!el) return
    const width = el.offsetWidth || 320
    const height = el.offsetHeight || 240
    const x = Math.min(window.innerWidth - width - 8, Math.max(8, left))
    const y = Math.min(window.innerHeight - height - 8, Math.max(8, top))
    el.style.left = `${x}px`
    el.style.top = `${y}px`
    el.style.right = 'auto'
    el.style.bottom = 'auto'
  }

  /** 挂载或路由切换后把存下来的位置贴回元素。 */
  function apply() {
    const el = elRef.value
    if (!el) return
    try {
      const raw = localStorage.getItem(key)
      if (!raw) return
      const pos = JSON.parse(raw)
      if (Number.isFinite(pos.x) && Number.isFinite(pos.y)) {
        el.style.left = `${pos.x}px`
        el.style.top = `${pos.y}px`
        el.style.right = 'auto'
        el.style.bottom = 'auto'
      }
    } catch { /* 本地存储不可用就用 CSS 默认位置 */ }
  }

  function onPointerDown(event) {
    if (event.button != null && event.button !== 0) return
    // 拖动的目标永远是这个 composable 绑定的元素（面板/FAB 本身），
    // 不是 event.currentTarget——把手可能只是面板里的标题栏，拖它没用。
    const el = elRef.value
    if (!el) return
    const rect = el.getBoundingClientRect()
    state = {
      el, startX: event.clientX, startY: event.clientY,
      left: rect.left, top: rect.top, width: rect.width, height: rect.height, moved: false
    }
    document.addEventListener('pointermove', onPointerMove)
    document.addEventListener('pointerup', onPointerUp)
  }

  function onPointerMove(event) {
    const s = state
    if (!s) return
    const dx = event.clientX - s.startX
    const dy = event.clientY - s.startY
    // 5px 内算点击，不算拖动
    if (!s.moved && Math.abs(dx) + Math.abs(dy) < 5) return
    s.moved = true
    event.preventDefault()
    const x = Math.min(window.innerWidth - s.width - 8, Math.max(8, s.left + dx))
    const y = Math.min(window.innerHeight - s.height - 8, Math.max(8, s.top + dy))
    s.el.style.left = `${x}px`
    s.el.style.top = `${y}px`
    s.el.style.right = 'auto'
    s.el.style.bottom = 'auto'
  }

  function onPointerUp() {
    const s = state
    document.removeEventListener('pointermove', onPointerMove)
    document.removeEventListener('pointerup', onPointerUp)
    if (s && s.moved) {
      try {
        localStorage.setItem(key, JSON.stringify({
          x: parseFloat(s.el.style.left), y: parseFloat(s.el.style.top)
        }))
      } catch { /* 存不了不影响本次拖动 */ }
      // 拖动结束后浏览器还会派发一次 click，在捕获阶段拦掉，避免误触打开浮窗。
      // 用捕获 + once：只拦这一下，不影响后续正常点击。
      const blocker = event => { event.stopPropagation(); event.preventDefault() }
      document.addEventListener('click', blocker, { capture: true, once: true })
      setTimeout(() => { try { document.removeEventListener('click', blocker, true) } catch { /* 已移除 */ } }, 300)
    }
    state = null
  }

  return { elRef, apply, placeAt, onPointerDown }
}
