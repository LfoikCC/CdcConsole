/**
 * 数据流调度相关的文案与时间格式化。
 *
 * <p>列表、详情、运行记录都要显示「触发方式」和「调度描述」，抽出来避免各写一套
 * （以前触发方式在运行详情里直接显示英文 MANUAL）。
 */

export const triggerLabels = { MANUAL: '手动', SCHEDULE: '调度' }

/** 触发方式的中文名称；未知值原样返回，不至于显示空白。 */
export function triggerText(value) {
  if (!value) return triggerLabels.MANUAL
  return triggerLabels[value] || value
}

export const scheduleTypeLabels = { CRON: '定时', INTERVAL: '固定间隔' }

/** ISO 时间压成 YYYY-MM-DD HH:mm:ss：原始串带微秒与时区，在窄栏里会折行。 */
export function formatTime(value) {
  if (!value) return '—'
  return String(value).replace('T', ' ').slice(0, 19)
}

/**
 * 内置的 cron 预设，只在拿不到服务端预设时兜底用于文案。
 *
 * <p>字段名和服务端一致（label/cron），这样 `scheduleText` 不区分来源。
 */
export const cronPresets = [
  { label: '每 5 分钟', cron: '0 */5 * * * *' },
  { label: '每小时', cron: '0 0 * * * *' },
  { label: '每天 02:00', cron: '0 0 2 * * *' },
  { label: '每周一 09:00', cron: '0 0 9 * * MON' },
  { label: '每月 1 日 06:00', cron: '0 0 6 1 * *' }
]

/** 固定间隔的单位：下拉里选，提交前换算成秒。 */
export const intervalUnits = [
  { value: 'minute', label: '分钟', seconds: 60 },
  { value: 'hour', label: '小时', seconds: 3600 },
  { value: 'day', label: '天', seconds: 86400 }
]

/** 秒 → 「每 N 分钟 / 每 N 小时 / 每 N 天」。 */
export function intervalText(seconds) {
  const value = Number(seconds)
  if (!value || value <= 0) return '—'
  if (value % 86400 === 0) return `每 ${value / 86400} 天`
  if (value % 3600 === 0) return `每 ${value / 3600} 小时`
  if (value % 60 === 0) return `每 ${value / 60} 分钟`
  return `每 ${value} 秒`
}

/**
 * 一条数据流的调度描述：未配置 / 已停用 / 每 5 分钟 / 每天 02:00。
 *
 * <p>预设可以由用户增删，所以调用方可以把服务端的预设列表传进来；
 * 不传就退回内置的那几条（只用于文案，不影响调度本身）。
 */
export function scheduleText(flow, presets = cronPresets) {
  if (!flow || !flow.scheduleType) return '未配置'
  if (!flow.scheduleEnabled) return '已停用'
  if (flow.scheduleType === 'INTERVAL') return intervalText(flow.scheduleIntervalSeconds)
  // 列表为空（接口失败或还没加载）时退回内置文案，别把原始 cron 直接摆在列里
  const list = presets && presets.length ? presets : cronPresets
  const preset = list.find(item => item.cron === flow.scheduleCron)
  return preset ? preset.label : `定时 ${flow.scheduleCron || ''}`.trim()
}

/** 列表里的「下次运行」：排队中要额外说明，否则用户会以为调度没生效。 */
export function nextRunText(flow) {
  if (!flow || !flow.scheduleEnabled) return '—'
  if (flow.schedulePendingAt) return `排队中 · 原定 ${formatTime(flow.schedulePendingAt)}`
  return flow.nextRunAt ? formatTime(flow.nextRunAt) : '—'
}
