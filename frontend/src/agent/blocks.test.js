import { describe, expect, it } from 'vitest'
import { parseBlocks } from './blocks'

describe('回复切块', () => {
  it('把围栏代码切出来，并保留语言', () => {
    const blocks = parseBlocks('看这段：\n\n```sql\nSELECT 1;\n```\n\n完毕')
    expect(blocks.map(item => item.type)).toEqual(['markdown', 'code', 'markdown'])
    expect(blocks[1]).toMatchObject({ lang: 'sql', code: 'SELECT 1;', closed: true })
    expect(blocks[0].html).toContain('看这段')
  })

  it('流式时未闭合的围栏标成 closed=false', () => {
    const blocks = parseBlocks('```js\nconst a = 1;')
    expect(blocks).toHaveLength(1)
    expect(blocks[0]).toMatchObject({ type: 'code', lang: 'js', code: 'const a = 1;', closed: false })
  })

  it('没有代码时只有一段 Markdown', () => {
    expect(parseBlocks('**加粗**').map(item => item.type)).toEqual(['markdown'])
    expect(parseBlocks('')[0]).toBeUndefined()
  })
})
