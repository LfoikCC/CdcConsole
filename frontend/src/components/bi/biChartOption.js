/**
 * 卡片数据 → ECharts option。
 *
 * <p>纯函数：给定卡片配置与查询结果（columns + rows），返回可直接 setOption 的对象。
 * 主题相关的部分（配色、tooltip、坐标轴样式）全部来自 chartStyle/chartAxis，
 * 所以调用方必须在 draw() 里**现调**本函数，不能缓存结果——切主题时要重算。
 */
import { GRID_BOTTOM_WITH_LEGEND, GRID_SIDE_WITH_LEGEND, GRID_TOP_WITH_LEGEND, LEGEND_BOTTOM, LEGEND_TOP, chartAxis, chartStyle } from '../../chartStyle'
import { AXIS_TYPES, BAR_COLOR_THEMES, BAR_WIDTH_DEFAULT, BAR_WIDTH_MAX, BAR_WIDTH_MIN, BAR_RADIUS_MAX, BAR_RADIUS_MIN, FUNNEL_GAP_MAX, FUNNEL_GAP_MIN, FUNNEL_MINSIZE_MAX, FUNNEL_MINSIZE_MIN, FUNNEL_SORTS, LABEL_POSITIONS, LEGEND_POSITIONS, LINE_WIDTH_MAX, LINE_WIDTH_MIN, PIE_RADIUS_SCALES, SCATTER_SIZE_MAX, SCATTER_SIZE_MIN, SYMBOL_MODES, formatMetricValue, hasMetricFormat, metricFormat } from './biCards'

const num = value => {
  if (value === null || value === undefined || value === '') return null
  const parsed = Number(value)
  return Number.isFinite(parsed) ? parsed : null
}

/** '#rrggbb' → rgba(...)，渐变末端用；非合法色值回退一个中性蓝。 */
function withAlpha(hex, alpha) {
  const value = String(hex || '').replace('#', '')
  if (!/^[0-9a-f]{6}$/i.test(value)) return `rgba(78,110,242,${alpha})`
  const n = parseInt(value, 16)
  return `rgba(${(n >> 16) & 255},${(n >> 8) & 255},${n & 255},${alpha})`
}

/**
 * 柱形样式：颜色主题 / 圆角 / 宽度 / 渐变，全部只在柱状系（bar）上生效，
 * 折线/面积/组合图里的线不受影响。老卡片没有这些键时逐项走原来的兜底值，外观不变。
 *
 * <p>颜色默认 'auto' 表示跟随主题色（base.color[0]）；选了预设色就显式覆盖。
 */
function barStyle(config, baseColor) {
  const theme = config?.barColor
  const picked = BAR_COLOR_THEMES.some(item => item.value === theme && item.value !== 'auto') ? theme : null
  const color = picked || baseColor
  const radius = num(config?.barRadius)
  const width = num(config?.barWidth)
  return {
    color,
    // 渐变默认关：原来的柱子是纯色，老卡片保持原样；用户开了才画渐变
    gradient: config?.barGradient === true,
    radius: Number.isFinite(radius) ? Math.min(BAR_RADIUS_MAX, Math.max(BAR_RADIUS_MIN, radius)) : 0,
    width: Number.isFinite(width) ? Math.min(BAR_WIDTH_MAX, Math.max(BAR_WIDTH_MIN, width)) : BAR_WIDTH_DEFAULT
  }
}

/** 把柱形样式落到 series.itemStyle 上；渐变用线性渐变，纯色直接给色值。 */
function barItemStyle(style, horizontal) {
  const fill = style.gradient
    ? {
        type: 'linear', x: 0, y: 0, x2: horizontal ? 1 : 0, y2: horizontal ? 0 : 1,
        colorStops: [{ offset: 0, color: style.color }, { offset: 1, color: withAlpha(style.color, 0.55) }]
      }
    : style.color
  return {
    color: fill,
    // 圆角只在上端（横向图在右端）：底部贴着坐标轴，圆角会让柱子「浮起来」
    borderRadius: style.radius > 0
      ? (horizontal ? [0, style.radius, style.radius, 0] : [style.radius, style.radius, 0, 0])
      : 0
  }
}

/** 枚举白名单取值，非法/缺省回退默认值。新键一律用 ?? 读，false 是有效值。 */
function pickOption(options, value, fallback) {
  return options.some(item => item.value === value) ? value : fallback
}

/** 颜色主题：auto 回退到调色板色，预设色白名单校验。 */
function seriesColor(config, key, fallback) {
  const value = config?.[key]
  return BAR_COLOR_THEMES.some(item => item.value === value && item.value !== 'auto') ? value : fallback
}

/** 有限数并夹在范围内，非法回退默认值。 */
function clampNum(value, min, max, fallback) {
  const parsed = Number(value)
  return Number.isFinite(parsed) ? Math.min(max, Math.max(min, parsed)) : fallback
}

/**
 * 折线样式：线色/线宽/平滑/数据点。
 *
 * <p>symbolMode 默认 auto 时保留原来的「行数<=12 或开了标签才画点」逻辑；
 * 显式 show/hide 则覆盖。老卡片无新键 → lineStyle 不写、颜色沿用调色板。
 */
function lineStyleFor(config, autoShowSymbol) {
  const explicitColor = seriesColor(config, 'lineColor', null)
  const width = clampNum(config?.lineWidth, LINE_WIDTH_MIN, LINE_WIDTH_MAX, 2)
  const mode = pickOption(SYMBOL_MODES, config?.symbolMode, 'auto')
  return {
    // 只有显式选了预设色才写 lineStyle.color，auto 时交给调色板
    lineStyle: explicitColor ? { color: explicitColor, width } : (config?.lineWidth !== undefined ? { width } : undefined),
    itemStyle: explicitColor ? { color: explicitColor } : undefined,
    smooth: config?.lineSmooth === true,
    showSymbol: mode === 'auto' ? autoShowSymbol : mode === 'show'
  }
}

/**
 * 图例：位置（四边居中）+ 是否单行（scroll 单行滚动 / plain 折行）。
 *
 * <p>必须显式清掉另一边的锚点：base.legend 同时设了 bottom/left/right，
 * 光加 top 会让图例被两边一起拉扯。竖排（左/右）用 orient:'vertical'。
 */
function legendFor(base, config) {
  if (config?.showLegend !== true) return { show: false }
  const pos = pickOption(LEGEND_POSITIONS, config.legendPosition, 'bottom')
  const single = config.legendSingleLine !== false
  const vertical = pos === 'left' || pos === 'right'
  const legend = {
    ...base.legend,
    show: true,
    type: single ? 'scroll' : 'plain',
    orient: vertical ? 'vertical' : 'horizontal',
    // 先清掉 base 的四边锚点，再按位置单独设
    left: undefined, right: undefined, top: undefined, bottom: undefined
  }
  if (pos === 'bottom') { legend.bottom = LEGEND_BOTTOM; legend.left = 'center'; legend.right = 'auto' }
  else if (pos === 'top') { legend.top = LEGEND_TOP; legend.left = 'center'; legend.right = 'auto' }
  else if (pos === 'left') { legend.left = 8; legend.top = 'middle'; legend.bottom = 'auto' }
  else { legend.right = 8; legend.top = 'middle'; legend.bottom = 'auto' }
  // plain 靠宽度/高度限制触发折行；scroll 保持单行滚动
  if (!single) {
    if (vertical) legend.height = '70%'
    else legend.width = '92%'
  }
  return legend
}

/** 图例位置对 grid 对应边的让位量（未显示图例时为 0）。 */
function legendGridInset(config) {
  if (config?.showLegend !== true) return { top: 0, right: 0, bottom: 0, left: 0 }
  const pos = pickOption(LEGEND_POSITIONS, config.legendPosition, 'bottom')
  return {
    top: pos === 'top' ? GRID_TOP_WITH_LEGEND : 0,
    right: pos === 'right' ? GRID_SIDE_WITH_LEGEND : 0,
    bottom: pos === 'bottom' ? GRID_BOTTOM_WITH_LEGEND : 0,
    left: pos === 'left' ? GRID_SIDE_WITH_LEGEND : 0
  }
}

/**
 * 数据标签位置：把用户选的四档映射到 ECharts 的 label.position。
 * outside 在直角图按方向落到 top/right；漏斗未配置时保持原来的 inside。
 */
function labelPositionFor(config, horizontal, defaultPosition) {
  const pos = pickOption(LABEL_POSITIONS, config?.labelPosition, 'outside')
  const MAPPED = {
    outside: horizontal ? 'right' : 'top',
    inside: 'inside',
    insideCenter: 'insideCenter',
    insideLeft: horizontal ? 'insideLeft' : 'insideBottom'
  }
  // funnel 老卡片没设 labelPosition 时维持 inside
  if (config?.labelPosition === undefined && defaultPosition) return defaultPosition
  return MAPPED[pos]
}

/** 允许重叠 → labelLayout.hideOverlap（反之隐藏遮挡标签）。pie 未设时默认隐藏。 */
function labelLayoutFor(config, defaultAllow) {
  const allow = config?.labelOverlap === undefined ? defaultAllow : config.labelOverlap === true
  return { hideOverlap: !allow }
}

/**
 * 各类卡片 → ECharts option：
 * 直角坐标系（柱 / 条 / 折线 / 面积 / 堆积 / 组合）、散点、饼 / 漏斗。
 * 表格、指标卡、文本由各自组件渲染，这里返回 null。
 */
export function chartOptionFor(card, data) {
  const type = card?.type
  const columns = data?.columns || []
  const rows = data?.rows || []
  if (!rows.length) return null
  if (type === 'pie' || type === 'funnel') return shareOption(card, columns, rows, type)
  if (type === 'scatter') return scatterOption(card, columns, rows)
  if (!AXIS_TYPES.includes(type)) return null
  return axisOption(card, columns, rows, type)
}

/** 设过数据格式就按格式渲染，否则原样交给 ECharts。 */
function valueText(value, metric) {
  return hasMetricFormat(metric) ? formatMetricValue(value, metric) : value
}

/**
 * 轴刻度专用格式化。
 *
 * <p>`unit: 'auto'` 是逐值挑单位的，同一根轴上会出现
 * 「0.00 / 5,000.00万 / 1.00亿 / 1.50亿」这种混排，看着像数据错了。
 * 轴这里按整根轴的最大值先定一个单位，所有刻度统一用它。
 */
function axisValueFormatter(metric, maxValue) {
  if (!hasMetricFormat(metric)) return value => value
  const format = metricFormat(metric)
  if (format.unit !== 'auto') return value => valueText(value, metric)
  const unit = maxValue >= 1e8 ? 'yi' : (maxValue >= 1e4 ? 'wan' : 'none')
  const pinned = { ...metric, format: { ...format, unit } }
  return value => valueText(value, pinned)
}

/** 这一条序列该画成柱还是线：组合图第一项柱、其余线。 */
function seriesKind(type, index) {
  if (type === 'line' || type === 'area') return 'line'
  if (type === 'combo') return index === 0 ? 'bar' : 'line'
  return 'bar'
}

function axisOption(card, columns, rows, type) {
  const labels = seriesNames(columns)
  const config = card?.config || {}
  // 条形图把分类轴竖起来：x 是数值、y 是分类，其余类型相反
  const horizontal = type === 'hbar'
  const metrics = config.metrics || []
  const axes = metrics.map(metric => (metric.axis === 'right' ? 1 : 0))
  const twoAxes = !horizontal && axes.includes(1)
  const primary = metrics[0] || null
  const rightMetric = metrics.find(metric => metric.axis === 'right') || null
  const base = chartStyle()
  const showLegend = config.showLegend === true
  const showLabel = config.showLabel === true
  // 所有度量列的最大绝对值：轴刻度定单位时要用
  const axisMax = metrics.reduce((max, _, index) => rows.reduce(
    (inner, row) => Math.max(inner, Math.abs(Number(row[index + 1]) || 0)), max), 0)
  const categoryAxis = {
    ...chartAxis(),
    type: 'category',
    data: rows.map(row => text(row[0])),
    splitLine: { show: false }
  }
  const axisBase = chartAxis()
  const valueAxis = {
    ...axisBase,
    type: 'value',
    minInterval: 1,
    name: twoAxes ? primary?.alias || '' : '',
    // 轴名贴着绘图区顶端（默认 15 的间距会把名字顶到卡片外面去）
    nameGap: 8,
    // 轴刻度也按字段格式显示（千分位、前后缀），否则轴上和提示里的数字对不上
    axisLabel: { ...axisBase.axisLabel, formatter: axisValueFormatter(primary, axisMax) }
  }
  // 第二根轴恒定存在，只靠 show 控制：合并更新时 yAxis 在「对象 ↔ 数组」之间切换，
  // ECharts 会留下上一轮的轴，右边缘就多出一截空白。
  const secondaryAxis = {
    ...axisBase,
    type: 'value',
    show: twoAxes,
    splitLine: { show: false },
    axisLabel: { ...axisBase.axisLabel, formatter: axisValueFormatter(rightMetric, axisMax) }
  }
  return {
    ...base,
    // 默认不画图例：图例会挤掉绘图区，而且颜色和分类在轴/提示里已经能看到。
    // 只有用户显式打开才显示——以前「多序列默认显示」，所以才会时有时无。
    legend: legendFor(base, config),
    /**
     * 四边一样宽（16px），只在真有内容要占地方时才单边加宽：
     * - 图例：底边让到图例上方，否则图例会压住分类轴刻度；
     * - 数据标签浮在最高的柱/点上方：上边加到 26；
     * - 双轴的轴名贴在轴顶端：上边加到 36（nameGap 8 + 8px 内边距 + 文字高度）；
     * - 条形图的数据标签挂在柱子右侧：右边留 76，否则最长的柱子会把数顶出绘图区。
     * 这些以前是写死的 top:40 / bottom:64，图例没开时就是纯留白。
     */
    grid: (() => {
      // 图例让位与原有留白（双轴/标签/条形图）取 max，互不覆盖
      const inset = legendGridInset(config)
      return {
        ...base.grid,
        // 双轴：轴名画在轴顶端，默认 nameGap 15 + 8px 内边距，要给足 36 才不至于被裁
        top: Math.max(twoAxes ? 36 : ((showLabel && !horizontal) ? 26 : base.grid.top), inset.top),
        // 条形图的数值轴在底部，最右那个刻度文字会以刻度为中心向外溢出半格
        right: Math.max(horizontal ? (showLabel ? 76 : 24) : base.grid.right, inset.right),
        bottom: Math.max(base.grid.bottom, inset.bottom),
        left: Math.max(base.grid.left, inset.left)
      }
    })(),
    // 条形图：提示框保留分类和系列值，去掉上面那行 x 轴数值——
    // 同一个数在下面已经显示过一次，头部再顶一行既重复又抢视线
    tooltip: horizontal
      ? {
          ...base.tooltip,
          axisPointer: { ...base.tooltip.axisPointer, label: { show: false } },
          formatter: params => {
            const list = Array.isArray(params) ? params : [params]
            if (!list.length) return ''
            const title = text(rows[list[0].dataIndex]?.[0])
            // 横向图的两个轴都会回传参数，按系列去重，否则同一条数值会列两遍
            const seen = new Set()
            const lines = []
            for (const item of list) {
              if (seen.has(item.seriesIndex)) continue
              seen.add(item.seriesIndex)
              lines.push(`${item.marker}${item.seriesName}　${valueText(item.value, metrics[item.seriesIndex])}`)
            }
            return [title, ...lines].join('<br/>')
          }
        }
      // 别写 undefined：对象展开后再把 tooltip 置空，等于整张图没有提示框，
      // 柱状/折线/面积图的数值浮窗就全没了
      : base.tooltip,
    // 条形图的指针在数值轴上，标签要挂到轴自己身上才压得住（tooltip.axisPointer 只管默认值）
    xAxis: horizontal
      ? { ...valueAxis, axisPointer: { label: { show: false } } }
      : categoryAxis,
    yAxis: [horizontal ? categoryAxis : valueAxis, secondaryAxis],
    series: labels.map((label, index) => {
      const kind = seriesKind(type, index)
      const metric = metrics[index] || null
      // 柱形样式只在 bar 系列上生效；颜色默认跟随主题调色板（第 index 个色）
      const style = kind === 'bar' ? barStyle(config, base.color[index % base.color.length]) : null
      // 折线样式只在 line 系列上生效（area/combo 的线也走这里）
      const line = kind === 'line'
        ? lineStyleFor(config, kind === 'line' && (rows.length <= 12 || showLabel))
        : null
      return {
        name: label,
        type: kind,
        barMaxWidth: style ? style.width : 28,
        // 柱和线各用自己的 itemStyle，互不覆盖
        itemStyle: style ? barItemStyle(style, horizontal) : (line?.itemStyle),
        // 堆积：所有度量叠在同一根柱子上
        stack: type === 'stack' ? 'total' : undefined,
        areaStyle: type === 'area' ? { opacity: clampNum(config?.areaOpacity, 0, 1, 0.22) } : undefined,
        lineStyle: line?.lineStyle,
        // 折线的数据标签挂在数据点上，showSymbol 关掉后 ECharts 连标签一起不画。
        // 所以只要开了数据标签就必须画点，不能为了「点太密」把它关掉。
        showSymbol: kind === 'line' ? line.showSymbol : false,
        smooth: line ? line.smooth : false,
        yAxisIndex: twoAxes ? (axes[index] ?? 0) : 0,
        label: {
          show: showLabel,
          // 条形图是横着长的，标签挂「上面」会压在柱子上，默认放右侧；用户可改
          position: labelPositionFor(config, horizontal),
          fontSize: 11,
          // 默认继承系列色，折线的浅蓝压在浅底上几乎看不见，统一用前景色
          color: base.textStyle?.color,
          // 一定要回字符串：formatter 返回非字符串时部分渲染路径会直接跳过
          formatter: params => {
            const value = valueText(params.value, metric)
            return value === null || value === undefined ? '' : String(value)
          }
        },
        labelLayout: labelLayoutFor(config, true),
        // 提示框里的数值也走同一个格式
        tooltip: hasMetricFormat(metric) ? { valueFormatter: value => valueText(value, metric) } : undefined,
        data: rows.map(row => num(row[index + 1]))
      }
    })
  }
}

/** 饼图 / 漏斗图：都是「一个维度 + 一个度量」看占比。 */
function shareOption(card, columns, rows, type) {
  const base = chartStyle()
  const config = card?.config || {}
  const metric = config.metrics?.[0] || null
  const name = seriesNames(columns)[0] || '数值'
  const data = rows.map(row => ({ name: text(row[0]), value: num(row[1]) ?? 0 }))
  const legend = legendFor(base, config)
  // 图例位置：饼/漏斗没有 grid，靠 center / 四边内缩让位，避免压住图形和标签
  const showLegend = config.showLegend === true
  const pos = pickOption(LEGEND_POSITIONS, config.legendPosition, 'bottom')
  const effectivePos = showLegend ? pos : null
  // 提示框里的数值按字段格式显示（饼图的标签仍然是占比，不受影响）
  const valueTip = hasMetricFormat(metric)
    ? params => `${params.name}<br/>${valueText(params.value, metric)}（${params.percent}%）`
    : '{b}: {c}（{d}%）'
  if (type === 'funnel') {
    // 老卡片没设 labelPosition 时维持 inside；显式配置后走统一映射
    const labelPos = labelPositionFor(config, false, 'inside')
    return {
      ...base,
      tooltip: { ...base.tooltip, trigger: 'item', axisPointer: undefined, formatter: valueTip },
      legend,
      series: [{
        name,
        type: 'funnel',
        // 底部让位沿用原来的 52（图例打开时），其余边按位置收缩
        left: effectivePos === 'left' ? '26%' : (effectivePos === 'right' ? '8%' : '8%'),
        right: effectivePos === 'right' ? '26%' : '8%',
        top: effectivePos === 'top' ? 40 : 16,
        bottom: effectivePos === 'bottom' ? 52 : 16,
        minSize: clampNum(config?.funnelMinSize, FUNNEL_MINSIZE_MIN, FUNNEL_MINSIZE_MAX, 18) + '%',
        sort: pickOption(FUNNEL_SORTS, config?.funnelSort, 'descending'),
        gap: clampNum(config?.funnelGap, FUNNEL_GAP_MIN, FUNNEL_GAP_MAX, 2),
        label: { show: true, position: labelPos, fontSize: 11, formatter: '{b} {d}%' },
        labelLayout: labelLayoutFor(config, true),
        itemStyle: { borderWidth: config?.funnelBorder === true ? 1 : 0 },
        data
      }]
    }
  }
  // 饼图：中心点随图例位置偏移；左侧图例把饼推到 62%，右侧推到 38%
  const cx = effectivePos === 'left' ? '62%' : (effectivePos === 'right' ? '38%' : '50%')
  const cy = effectivePos === 'top' ? '54%' : (effectivePos === 'bottom' ? '46%' : '50%')
  // 现状半径（含图例让位），样式档位在此基础上整体缩放；donut 只改内半径
  const baseRadius = (effectivePos === 'left' || effectivePos === 'right') ? [36, 60] : [42, 68]
  const scale = pickOption(PIE_RADIUS_SCALES, config?.pieRadiusScale, 'auto')
  const factor = scale === 'compact' ? 0.82 : (scale === 'large' ? 1.12 : 1)
  const inner = config?.pieDonut === false ? 0 : Math.round(baseRadius[0] * factor)
  const radius = [inner + '%', Math.round(baseRadius[1] * factor) + '%']
  const allowOverlap = config.labelOverlap === undefined ? false : config.labelOverlap === true
  return {
    ...base,
    // chartStyle 默认 trigger:'axis'，饼图必须按扇区触发，否则 tooltip 显示的是错的
    tooltip: { ...base.tooltip, trigger: 'item', axisPointer: undefined, formatter: valueTip },
    legend,
    series: [{
      name,
      type: 'pie',
      radius,
      center: [cx, cy],
      avoidLabelOverlap: !allowOverlap,
      label: {
        show: true,
        // 老卡片没设 labelPosition 时保持 ECharts 默认位置，不外显式 position
        ...(config.labelPosition === undefined ? {} : { position: labelPositionFor(config, false) }),
        formatter: '{b} {d}%', fontSize: 11
      },
      labelLayout: labelLayoutFor(config, false),
      emphasis: { label: { show: config?.pieEmphasis !== false } },
      data
    }]
  }
}

/** 散点图：维度当标签，两个度量分别是 x / y。 */
function scatterOption(card, columns, rows) {
  const base = chartStyle()
  const config = card?.config || {}
  const metrics = config.metrics || []
  const xName = metrics[0]?.alias || columns[1] || ''
  const yName = metrics[1]?.alias || columns[2] || ''
  return {
    ...base,
    tooltip: {
      ...base.tooltip,
      trigger: 'item',
      axisPointer: undefined,
      formatter: params => `${params.data.name}<br/>${xName}：${valueText(params.value[0], metrics[0])}`
        + `<br/>${yName}：${valueText(params.value[1], metrics[1])}`
    },
    legend: { show: false },
    // 两个轴都要标题，底部留够位置
    grid: { ...base.grid, bottom: 56, left: 24 },
    xAxis: { ...chartAxis(), type: 'value', name: xName, nameLocation: 'middle', nameGap: 30 },
    yAxis: { ...chartAxis(), type: 'value', name: yName, nameLocation: 'middle', nameGap: 46 },
    series: [{
      type: 'scatter',
      symbolSize: clampNum(config?.scatterSymbolSize, SCATTER_SIZE_MIN, SCATTER_SIZE_MAX, 9),
      itemStyle: (() => {
        const c = seriesColor(config, 'scatterColor', null)
        return c ? { color: c } : undefined
      })(),
      // 点本身没有轴标签，打开「数据标签」时把维度名标在点旁边（默认右侧，可改）
      label: { show: config.showLabel === true, position: labelPositionFor(config, false, 'right'), fontSize: clampNum(config?.scatterLabelSize, 8, 20, 10), formatter: '{b}' },
      labelLayout: labelLayoutFor(config, true),
      data: rows.map(row => ({ name: text(row[0]), value: [num(row[1]), num(row[2])] }))
    }]
  }
}

/** 度量名直接取后端返回的 labels（第一列是维度，后面是度量）。 */
function seriesNames(columns) {
  const labels = (columns || []).slice(1).filter(label => label != null && label !== '')
  return labels.length ? labels : ['数值']
}

function text(value) {
  return value === null || value === undefined ? '—' : String(value)
}

/** 指标卡的显示值：取第一行第一列（无维度时只有一行）。 */
export function kpiValue(data) {
  const row = data?.rows?.[0]
  if (!row || !row.length) return null
  return row[0]
}

export function formatNumber(value) {
  if (value === null || value === undefined || value === '') return '—'
  const number = Number(value)
  if (!Number.isFinite(number)) return String(value)
  if (Number.isInteger(number)) return number.toLocaleString('zh-CN')
  return number.toLocaleString('zh-CN', { maximumFractionDigits: 2 })
}
