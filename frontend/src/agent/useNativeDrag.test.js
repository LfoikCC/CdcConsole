import { describe, expect, it } from 'vitest'
import { useNativeDrag } from './useNativeDrag'

function makeEl(width = 48, height = 48, left = 100, top = 100) {
  const el = document.createElement('button')
  el.getBoundingClientRect = () => ({ left, top, width, height, right: left + width, bottom: top + height })
  return el
}

describe('原生拖动', () => {
  it('纯点击不移动、不写位置、不打拖动标记', () => {
    localStorage.clear()
    const drag = useNativeDrag('test-native-click')
    const el = makeEl()
    drag.elRef.value = el
    drag.onPointerDown({ button: 0, clientX: 120, clientY: 120, currentTarget: el })
    document.dispatchEvent(new MouseEvent('pointerup'))
    expect(el.style.left).toBe('')
    expect(el.hasAttribute('data-dragged')).toBe(false)
    expect(localStorage.getItem('test-native-click')).toBe(null)
  })

  it('拖动后直接改 DOM style 并落盘，同时打上拖动标记', () => {
    localStorage.clear()
    const drag = useNativeDrag('test-native-move')
    const el = makeEl()
    drag.elRef.value = el
    drag.onPointerDown({ button: 0, clientX: 120, clientY: 120, currentTarget: el })
    document.dispatchEvent(new MouseEvent('pointermove', { clientX: 320, clientY: 420 }))
    document.dispatchEvent(new MouseEvent('pointerup'))
    expect(el.style.left).toBe('300px')
    expect(el.style.top).toBe('400px')
    expect(el.style.left).toBe('300px')
    expect(JSON.parse(localStorage.getItem('test-native-move'))).toEqual({ x: 300, y: 400 })
  })

  it('apply 把存下来的位置贴回元素', () => {
    localStorage.setItem('test-native-apply', JSON.stringify({ x: 50, y: 60 }))
    const drag = useNativeDrag('test-native-apply')
    const el = makeEl()
    drag.elRef.value = el
    drag.apply()
    expect(el.style.left).toBe('50px')
    expect(el.style.top).toBe('60px')
    expect(el.style.right).toBe('auto')
  })
})
