import { describe, expect, it } from 'vitest'
import { chartOptionFor, formatNumber, kpiValue } from './biChartOption'

const barCard = { type: 'bar', config: { metrics: [{ column: 'amount', agg: 'SUM' }, { column: 'id', agg: 'COUNT' }] } }
const pieCard = { type: 'pie' }
const data = { columns: ['region', '销售额', '订单数'], rows: [['华东', 1200.5, 12], ['华北', 800, 7]] }

describe('biChartOption', () => {
  it('builds a category axis and one series per metric', () => {
    const option = chartOptionFor(barCard, data)
    expect(option.xAxis.type).toBe('category')
    expect(option.xAxis.data).toEqual(['华东', '华北'])
    expect(option.series).toHaveLength(2)
    expect(option.series[0]).toMatchObject({ name: '销售额', type: 'bar' })
    expect(option.series[0].data).toEqual([1200.5, 800])
    // 图例默认关闭，哪怕有多条序列
    expect(option.legend.show).toBe(false)
  })

  it('keeps the original bar look when no style options are set', () => {
    const option = chartOptionFor(barCard, data)
    expect(option.series[0].barMaxWidth).toBe(28)
    expect(option.series[0].itemStyle.borderRadius).toBe(0)
    // 未选颜色主题时走主题调色板，不写死色值
    expect(typeof option.series[0].itemStyle.color).toBe('string')
  })

  it('applies bar color theme, radius, width and gradient from config', () => {
    const card = { type: 'bar', config: { ...barCard.config, barColor: '#00b42a', barRadius: 8, barWidth: 40, barGradient: true } }
    const option = chartOptionFor(card, data)
    const style = option.series[0].itemStyle
    expect(option.series[0].barMaxWidth).toBe(40)
    expect(style.borderRadius).toEqual([8, 8, 0, 0])
    expect(style.color).toMatchObject({ type: 'linear' })
    expect(style.color.colorStops[0].color).toBe('#00b42a')
    expect(style.color.colorStops[1].color).toContain('rgba(')
  })

  it('clamps bar style values into a safe range', () => {
    const card = { type: 'bar', config: { ...barCard.config, barRadius: 999, barWidth: -5 } }
    const option = chartOptionFor(card, data)
    expect(option.series[0].itemStyle.borderRadius).toEqual([20, 20, 0, 0])
    expect(option.series[0].barMaxWidth).toBe(8)
  })

  it('keeps bar styling off line series in a combo chart', () => {
    const card = { type: 'combo', config: { ...barCard.config, barColor: '#ff7d00', barRadius: 6 } }
    const option = chartOptionFor(card, data)
    expect(option.series[0].itemStyle.borderRadius).toEqual([6, 6, 0, 0])
    // 第二条是折线，不该带上柱子的圆角
    expect(option.series[1].itemStyle).toBeUndefined()
  })

  it('reverses the radius direction for horizontal bars', () => {
    const card = { type: 'hbar', config: { barRadius: 6 } }
    const option = chartOptionFor(card, data)
    expect(option.series[0].itemStyle.borderRadius).toEqual([0, 6, 6, 0])
  })

  it('hides the legend for a single-series chart', () => {
    const option = chartOptionFor({ type: 'line' }, { columns: ['region', '销售额'], rows: [['华东', 1200.5]] })
    expect(option.legend.show).toBe(false)
    expect(option.series[0].type).toBe('line')
    expect(option.series[0].showSymbol).toBe(true)
  })

  it('uses item tooltips and the first metric for pies', () => {
    const option = chartOptionFor(pieCard, data)
    expect(option.tooltip.trigger).toBe('item')
    expect(option.series[0].type).toBe('pie')
    expect(option.series[0].name).toBe('销售额')
    expect(option.series[0].data).toEqual([
      { name: '华东', value: 1200.5 },
      { name: '华北', value: 800 }
    ])
  })

  it('returns null for empty data and for non-chart cards', () => {
    expect(chartOptionFor(barCard, { columns: ['region'], rows: [] })).toBeNull()
    expect(chartOptionFor({ type: 'kpi' }, data)).toBeNull()
    expect(chartOptionFor({ type: 'text' }, data)).toBeNull()
  })

  it('shows the legend only when the user turns it on', () => {
    // 默认一律不画图例（单序列、多序列都一样），以前「多序列默认显示」才会时有时无
    const single = { type: 'line', config: { metrics: [{ column: 'amount', agg: 'SUM' }] } }
    const singleData = { columns: ['region', '销售额'], rows: [['华东', 1200.5]] }
    expect(chartOptionFor(single, singleData).legend.show).toBe(false)
    expect(chartOptionFor(barCard, data).legend.show).toBe(false)
    // 饼图也默认关
    expect(chartOptionFor(pieCard, data).legend.show).toBe(false)

    const withLegend = chartOptionFor({ ...single, config: { ...single.config, showLegend: true } }, singleData)
    expect(withLegend.legend.show).toBe(true)
    expect(chartOptionFor({ ...pieCard, config: { showLegend: true } }, data).legend.show).toBe(true)
  })

  it('honours legend, data-label and secondary-axis settings', () => {
    const card = {
      type: 'line',
      config: {
        showLegend: false,
        showLabel: true,
        metrics: [{ column: 'amount', agg: 'SUM', axis: 'right' }, { column: 'id', agg: 'COUNT', axis: 'left' }]
      }
    }
    const option = chartOptionFor(card, data)
    expect(option.legend.show).toBe(false)
    expect(option.series[0].label.show).toBe(true)
    // yAxis 恒为两根（第二根按需 show），series 用 yAxisIndex 指过去
    expect(option.yAxis).toHaveLength(2)
    expect(option.yAxis[1].show).toBe(true)
    expect(option.series.map(item => item.yAxisIndex)).toEqual([1, 0])
  })

  it('keeps the second y-axis hidden when no metric is on the right', () => {
    const option = chartOptionFor(barCard, data)
    // 数组形状恒定，只把第二根藏起来：合并更新时不会留下上一轮的轴
    expect(option.yAxis).toHaveLength(2)
    expect(option.yAxis[1].show).toBe(false)
    expect(option.series.every(item => item.yAxisIndex === 0)).toBe(true)
    expect(option.series[0].label.show).toBe(false)
  })

  it('keeps the plot padding even on all four sides', () => {
    const bar = chartOptionFor(barCard, data)
    // 卡片本来就不高，top:40 / bottom:64 会把图压扁；四边统一 16
    expect(bar.grid).toMatchObject({ left: 16, right: 16, top: 16, bottom: 16 })

    // 线图、面积图、堆积图用的是同一套边距
    for (const type of ['line', 'area', 'stack', 'combo']) {
      const option = chartOptionFor({ type, config: barCard.config }, data)
      expect(option.grid).toMatchObject({ left: 16, right: 16, top: 16, bottom: 16 })
    }
  })

  it('moves only the bottom edge when the legend is on', () => {
    const withLegend = chartOptionFor(
      { type: 'bar', config: { ...barCard.config, showLegend: true } }, data)
    expect(withLegend.legend.show).toBe(true)
    // 图例挂在底部，底边要让到它上面；其余三边不变
    expect(withLegend.grid.bottom).toBe(32)
    expect(withLegend.grid).toMatchObject({ left: 16, right: 16, top: 16 })

    // 条形图同理
    const hbar = chartOptionFor({ type: 'hbar', config: { showLegend: true } }, data)
    expect(hbar.grid.bottom).toBe(32)
  })

  it('only widens the right edge for 条形图 with data labels', () => {
    // 标签挂在柱子右侧，需要额外空间；不开标签时只留刻度文字的半格外溢
    expect(chartOptionFor({ type: 'hbar', config: { showLabel: true } }, data).grid.right).toBe(76)
    expect(chartOptionFor({ type: 'hbar' }, data).grid.right).toBe(24)
    // 竖向图表不受影响
    expect(chartOptionFor(barCard, data).grid.right).toBe(16)
  })

  it('gives the top edge room for axis names and data labels only', () => {
    const twoAxes = chartOptionFor({
      type: 'line',
      config: { metrics: [{ column: 'amount', agg: 'SUM', axis: 'left' }, { column: 'id', agg: 'COUNT', axis: 'right' }] }
    }, data)
    // 双轴的轴名贴在轴顶端（nameGap 15 + 8px 内边距），上边要给到 36，否则会被裁掉
    expect(twoAxes.grid.top).toBe(36)
    expect(chartOptionFor({ type: 'bar', config: { showLabel: true } }, data).grid.top).toBe(26)
    expect(chartOptionFor({ type: 'bar' }, data).grid.top).toBe(16)
  })

  it('turns bar charts sideways for 条形图', () => {
    const option = chartOptionFor({ type: 'hbar' }, data)
    // 分类挪到 y 轴，数值轴在 x 上
    expect(option.xAxis.type).toBe('value')
    expect(option.yAxis[0].type).toBe('category')
    expect(option.yAxis[0].data).toEqual(['华东', '华北'])
    expect(option.yAxis[1].show).toBe(false)
    expect(option.series.every(item => item.type === 'bar')).toBe(true)
  })

  it('keeps the tooltip for 条形图 but drops the axis-pointer value', () => {
    const option = chartOptionFor({ type: 'hbar' }, data)
    // 提示框还在：分类 + 系列值才是要看的
    expect(option.tooltip.show).not.toBe(false)
    // 只是不要指针旁边那个 x 轴数值标签
    expect(option.tooltip.axisPointer.label.show).toBe(false)
    // x 轴刻度也照常显示
    expect(option.xAxis.axisLabel.show).not.toBe(false)
    // 提示框内容 = 分类 + 系列值，不再顶一行 x 轴数值
    const tip = option.tooltip.formatter([{ dataIndex: 0, seriesName: '销售额', value: 1200.5, marker: '' }])
    expect(tip).toBe('华东<br/>销售额　1200.5')
  })

  it('draws 面积图 as lines with an area fill', () => {
    const option = chartOptionFor({ type: 'area' }, { columns: ['region', '销售额'], rows: [['华东', 100]] })
    expect(option.series[0].type).toBe('line')
    expect(option.series[0].areaStyle).toBeTruthy()
  })

  it('mixes bars and lines for 柱线组合图', () => {
    const option = chartOptionFor({ type: 'combo' }, data)
    expect(option.series.map(item => item.type)).toEqual(['bar', 'line'])
  })

  it('stacks every metric for 堆积柱状图', () => {
    const option = chartOptionFor({ type: 'stack' }, data)
    expect(option.series.map(item => item.stack)).toEqual(['total', 'total'])
  })

  it('renders 漏斗图 from the same category / value pairs', () => {
    const option = chartOptionFor({ type: 'funnel' }, data)
    expect(option.tooltip.trigger).toBe('item')
    expect(option.series[0].type).toBe('funnel')
    expect(option.series[0].data[0]).toEqual({ name: '华东', value: 1200.5 })
  })

  it('plots two metrics on x / y for 散点图', () => {
    const option = chartOptionFor(
      { type: 'scatter', config: { metrics: [{ alias: '单价' }, { alias: '销量' }] } },
      data
    )
    expect(option.xAxis.type).toBe('value')
    expect(option.xAxis.name).toBe('单价')
    expect(option.yAxis.name).toBe('销量')
    expect(option.series[0]).toMatchObject({ type: 'scatter' })
    expect(option.series[0].data[0]).toEqual({ name: '华东', value: [1200.5, 12] })
  })

  it('pins one unit for the whole axis when the format says auto', () => {
    const card = {
      type: 'bar',
      config: { metrics: [{ column: 'amount', agg: 'SUM', format: { type: 'number', precision: 2, unit: 'auto' } }] }
    }
    const option = chartOptionFor(card, { columns: ['region', '金额'], rows: [['华东', 296000000]] })
    const format = option.yAxis[0].axisLabel.formatter
    // 整根轴按最大值（2.96 亿）定单位，小刻度也用「亿」，
    // 不会再出现「0.00 / 5,000.00万 / 1.00亿」这种混排
    expect(format(0)).toBe('0.00亿')
    expect(format(50000000)).toBe('0.50亿')
    expect(format(100000000)).toBe('1.00亿')
  })

  it('formats values in tooltips and axis labels', () => {
    const card = {
      type: 'bar',
      config: { metrics: [{ column: 'amount', agg: 'SUM', format: { type: 'number', precision: 1, suffix: ' 元' } }] }
    }
    const option = chartOptionFor(card, { columns: ['region', '金额'], rows: [['华东', 1234.5]] })

    expect(option.yAxis[0].axisLabel.formatter(1234.5)).toBe('1,234.5 元')
    expect(option.series[0].tooltip.valueFormatter(1234.5)).toBe('1,234.5 元')
  })

  it('positions the legend on four sides and insets the grid accordingly', () => {
    const base = { ...barCard.config, showLegend: true }
    const bottom = chartOptionFor({ type: 'bar', config: base }, data)
    expect(bottom.legend.bottom).toBe(4)
    expect(bottom.grid.bottom).toBe(32)

    const top = chartOptionFor({ type: 'bar', config: { ...base, legendPosition: 'top' } }, data)
    expect(top.legend.top).toBe(4)
    expect(top.legend.bottom).toBeUndefined()
    expect(top.grid.top).toBe(32)
    expect(top.grid.bottom).toBe(16)

    const left = chartOptionFor({ type: 'bar', config: { ...base, legendPosition: 'left' } }, data)
    expect(left.legend.left).toBe(8)
    expect(left.legend.orient).toBe('vertical')
    expect(left.grid.left).toBe(84)

    const right = chartOptionFor({ type: 'bar', config: { ...base, legendPosition: 'right' } }, data)
    expect(right.legend.right).toBe(8)
    expect(right.grid.right).toBe(84)
  })

  it('keeps the legend on one line by default and wraps when disabled', () => {
    const base = { ...barCard.config, showLegend: true }
    expect(chartOptionFor({ type: 'bar', config: base }, data).legend.type).toBe('scroll')
    const plain = chartOptionFor({ type: 'bar', config: { ...base, legendSingleLine: false } }, data)
    expect(plain.legend.type).toBe('plain')
    expect(plain.legend.width).toBe('92%')
    const plainLeft = chartOptionFor({ type: 'bar', config: { ...base, legendSingleLine: false, legendPosition: 'left' } }, data)
    expect(plainLeft.legend.height).toBe('70%')
  })

  it('maps label positions and honors overlap preference', () => {
    const axis = (extra) => chartOptionFor({ type: 'bar', config: { ...barCard.config, showLabel: true, ...extra } }, data).series[0]
    expect(axis({}).label.position).toBe('top')
    expect(axis({ labelPosition: 'inside' }).label.position).toBe('inside')
    expect(axis({ labelPosition: 'insideCenter' }).label.position).toBe('insideCenter')
    expect(axis({ labelPosition: 'insideLeft' }).label.position).toBe('insideBottom')
    expect(axis({}).labelLayout.hideOverlap).toBe(false)
    expect(axis({ labelOverlap: false }).labelLayout.hideOverlap).toBe(true)
    // 条形图默认挂右侧
    const hbar = chartOptionFor({ type: 'hbar', config: { showLabel: true } }, data).series[0]
    expect(hbar.label.position).toBe('right')
    expect(hbar.label.position).not.toBe('top')
  })

  it('applies label settings to pie, funnel and scatter without changing their defaults', () => {
    const pie = (extra) => chartOptionFor({ type: 'pie', config: extra }, data).series[0]
    expect(pie({}).label.position).toBeUndefined() // 饼图默认位置交给 ECharts
    expect(pie({}).avoidLabelOverlap).toBe(true)
    expect(pie({ labelOverlap: true }).avoidLabelOverlap).toBe(false)
    expect(pie({ labelPosition: 'inside' }).label.position).toBe('inside')

    const funnel = (extra) => chartOptionFor({ type: 'funnel', config: extra }, data).series[0]
    expect(funnel({}).label.position).toBe('inside') // 漏斗缺省仍 inside
    expect(funnel({ labelPosition: 'outside' }).label.position).toBe('top')

    const scatter = (extra) => chartOptionFor({ type: 'scatter', config: { showLabel: true, ...extra } }, data).series[0]
    expect(scatter({}).label.position).toBe('right') // 缺省仍靠右，老卡片外观不变
    expect(scatter({ labelOverlap: false }).labelLayout.hideOverlap).toBe(true)
    // 散点没有图例
    expect(chartOptionFor({ type: 'scatter', config: {} }, data).legend.show).toBe(false)
  })

  it('applies line style to line, area and combo line series', () => {
    const cfg = { ...barCard.config, lineColor: '#00b42a', lineWidth: 4, lineSmooth: true, symbolMode: 'show' }
    const line = chartOptionFor({ type: 'line', config: cfg }, data).series[0]
    expect(line.lineStyle).toMatchObject({ color: '#00b42a', width: 4 })
    expect(line.itemStyle.color).toBe('#00b42a')
    expect(line.smooth).toBe(true)
    expect(line.showSymbol).toBe(true)

    const area = chartOptionFor({ type: 'area', config: { ...cfg, areaOpacity: 0.5 } }, data).series[0]
    expect(area.areaStyle.opacity).toBe(0.5)
    expect(area.lineStyle.width).toBe(4)

    // combo 第二条线也吃线样式，第一条柱仍走柱形样式
    const combo = chartOptionFor({ type: 'combo', config: cfg }, data)
    expect(combo.series[0].type).toBe('bar')
    expect(combo.series[0].itemStyle.borderRadius).toBe(0)
    expect(combo.series[1].lineStyle.color).toBe('#00b42a')

    // 缺省保持原样
    const plain = chartOptionFor({ type: 'line', config: barCard.config }, data).series[0]
    expect(plain.lineStyle).toBeUndefined()
    expect(plain.smooth).toBe(false)
    expect(plain.areaStyle).toBeUndefined()
  })

  it('lets symbol mode override the auto visibility', () => {
    const many = { columns: ['x', 'v'], rows: Array.from({ length: 20 }, (_, i) => ['r' + i, i]) }
    expect(chartOptionFor({ type: 'line', config: {} }, many).series[0].showSymbol).toBe(false)
    expect(chartOptionFor({ type: 'line', config: { symbolMode: 'show' } }, many).series[0].showSymbol).toBe(true)
    expect(chartOptionFor({ type: 'line', config: { symbolMode: 'hide' } }, data).series[0].showSymbol).toBe(false)
  })

  it('applies pie and funnel styles without changing their defaults', () => {
    const pie = (config) => chartOptionFor({ type: 'pie', config }, data).series[0]
    expect(pie({}).radius).toEqual(['42%', '68%'])
    expect(pie({}).emphasis.label.show).toBe(true)
    expect(pie({ pieRadiusScale: 'compact' }).radius).toEqual(['34%', '56%'])
    expect(pie({ pieDonut: false }).radius).toEqual(['0%', '68%'])
    expect(pie({ pieEmphasis: false }).emphasis.label.show).toBe(false)

    const funnel = (config) => chartOptionFor({ type: 'funnel', config }, data).series[0]
    expect(funnel({}).sort).toBe('descending')
    expect(funnel({}).gap).toBe(2)
    expect(funnel({}).minSize).toBe('18%')
    expect(funnel({}).itemStyle.borderWidth).toBe(0)
    expect(funnel({ funnelSort: 'ascending', funnelGap: 5, funnelMinSize: 30, funnelBorder: true })).toMatchObject({
      sort: 'ascending', gap: 5, minSize: '30%'
    })
    expect(funnel({ funnelSort: 'ascending', funnelBorder: true }).itemStyle.borderWidth).toBe(1)
  })

  it('applies scatter style with defaults unchanged', () => {
    const scatter = (config) => chartOptionFor({ type: 'scatter', config }, data).series[0]
    expect(scatter({}).symbolSize).toBe(9)
    expect(scatter({}).itemStyle).toBeUndefined()
    expect(scatter({}).label.fontSize).toBe(10)
    const styled = scatter({ scatterColor: '#f53f3f', scatterSymbolSize: 15, scatterLabelSize: 13 })
    expect(styled.symbolSize).toBe(15)
    expect(styled.itemStyle.color).toBe('#f53f3f')
    expect(styled.label.fontSize).toBe(13)
  })

  it('reads kpi values and formats numbers', () => {
    expect(kpiValue({ rows: [[1234]] })).toBe(1234)
    expect(kpiValue({ rows: [] })).toBeNull()
    expect(formatNumber(1234)).toBe('1,234')
    expect(formatNumber(12.345)).toBe('12.35')
    expect(formatNumber(null)).toBe('—')
  })
})
