import { describe, expect, it } from 'vitest'
import { intervalText, nextRunText, scheduleText, triggerText } from './triggerMeta'

describe('triggerMeta', () => {
  it('prints the trigger type in Chinese instead of the raw enum', () => {
    expect(triggerText('MANUAL')).toBe('手动')
    expect(triggerText('SCHEDULE')).toBe('调度')
    // 历史数据里可能没有 trigger_type；未知值原样显示，不要变成空白
    expect(triggerText(null)).toBe('手动')
    expect(triggerText('CRON')).toBe('CRON')
  })

  it('turns interval seconds into readable text', () => {
    expect(intervalText(300)).toBe('每 5 分钟')
    expect(intervalText(7200)).toBe('每 2 小时')
    expect(intervalText(86400)).toBe('每 1 天')
    expect(intervalText(90)).toBe('每 90 秒')
    expect(intervalText(null)).toBe('—')
  })

  it('describes cron schedules, falling back to the expression', () => {
    expect(scheduleText({ scheduleType: 'CRON', scheduleCron: '0 0 2 * * *', scheduleEnabled: true }))
      .toBe('每天 02:00')
    expect(scheduleText({ scheduleType: 'CRON', scheduleCron: '0 15 3 * * *', scheduleEnabled: true }))
      .toBe('定时 0 15 3 * * *')
    expect(scheduleText({ scheduleType: 'INTERVAL', scheduleIntervalSeconds: 600, scheduleEnabled: true }))
      .toBe('每 10 分钟')
    // 停用要明确写出来，否则列表里「每 5 分钟」会让人以为还在跑
    expect(scheduleText({ scheduleType: 'CRON', scheduleCron: '0 0 2 * * *', scheduleEnabled: false }))
      .toBe('已停用')
    expect(scheduleText({})).toBe('未配置')

    // 用户自建的预设也要能用同样的口径显示
    expect(scheduleText(
      { scheduleType: 'CRON', scheduleCron: '0 30 6 * * *', scheduleEnabled: true },
      [{ label: '每天 06:30', cron: '0 30 6 * * *' }]
    )).toBe('每天 06:30')
  })

  it('shows queued jobs separately from the next run time', () => {
    expect(nextRunText({
      scheduleEnabled: true, nextRunAt: '2026-11-12T02:00:00+08:00', schedulePendingAt: null
    })).toBe('2026-11-12 02:00:00')
    expect(nextRunText({
      scheduleEnabled: true, nextRunAt: '2026-11-12T02:05:00+08:00',
      schedulePendingAt: '2026-11-12T02:00:00+08:00'
    })).toBe('排队中 · 原定 2026-11-12 02:00:00')
    expect(nextRunText({ scheduleEnabled: false })).toBe('—')
  })
})
