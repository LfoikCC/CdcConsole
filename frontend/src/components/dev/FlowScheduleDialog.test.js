import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { components } from '../ui'
import { api } from '../../api'
import { CdcMessage, CdcMessageBox } from '../ui/feedback'
import FlowScheduleDialog from './FlowScheduleDialog.vue'

vi.mock('../../api', () => ({ api: vi.fn() }))
vi.mock('../ui/feedback', () => ({
  CdcMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  CdcMessageBox: { confirm: vi.fn() }
}))

const flow = {
  id: 42,
  name: '订单清洗',
  scheduleType: 'CRON',
  scheduleCron: '0 0 2 * * *',
  scheduleIntervalSeconds: null,
  scheduleEnabled: true,
  nextRunAt: '2026-11-12T02:00:00+08:00',
  schedulePendingAt: null,
  scheduleError: null
}

const presetList = [
  { label: '每 5 分钟', cron: '0 */5 * * * *' },
  { label: '每天 02:00', cron: '0 0 2 * * *' }
]

const previewOk = {
  valid: true,
  timeZone: 'Asia/Shanghai',
  nextRunTimes: ['2026-11-12T02:00:00+08:00', '2026-11-13T02:00:00+08:00', '2026-11-14T02:00:00+08:00']
}

let wrapper

async function mountDialog(target = flow) {
  wrapper = mount(FlowScheduleDialog, {
    props: { modelValue: false, flow: target },
    // 弹窗 teleport 到 body，stub 掉才能直接断言
    global: { components, stubs: { teleport: true } }
  })
  await wrapper.setProps({ modelValue: true })
  await flushPromises()
}

/** 预览有 300ms 防抖，等它真的发出去。 */
async function settlePreview() {
  await new Promise(resolve => setTimeout(resolve, 350))
  await flushPromises()
}

beforeEach(() => {
  api.mockReset()
  CdcMessage.warning.mockReset()
  CdcMessageBox.confirm.mockReset()
  api.mockImplementation(async (path, options) => {
    if (path === '/flows/schedule/preview') return previewOk
    if (path === '/flows/schedule/presets') {
      if (options?.method === 'PUT') return JSON.parse(options.body).presets
      return presetList
    }
    return {}
  })
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
})

describe('FlowScheduleDialog', () => {
  it('opens with the saved configuration and previews the next runs', async () => {
    await mountDialog()

    expect(wrapper.find('.modal-title').text()).toContain('调度配置')
    expect(wrapper.find('input[aria-label="cron 表达式"]').element.value).toBe('0 0 2 * * *')

    await settlePreview()
    const preview = api.mock.calls.filter(([path]) => path === '/flows/schedule/preview').at(-1)
    expect(JSON.parse(preview[1].body)).toMatchObject({ type: 'CRON', cron: '0 0 2 * * *' })
    expect(wrapper.text()).toContain('2026-11-12 02:00:00')
  })

  it('converts the interval into seconds when saving', async () => {
    await mountDialog()

    await wrapper.findAll('.segmented button').find(node => node.text() === '固定间隔').trigger('click')
    await flushPromises()
    const number = wrapper.find('input[aria-label="间隔数值"]')
    await number.setValue('2')
    // 单位下拉换成小时
    await wrapper.findAll('.select-trigger')[0].trigger('click')
    await flushPromises()
    await wrapper.findAll('[role=option]').find(node => node.text() === '小时').trigger('click')
    await flushPromises()

    await wrapper.findAll('.modal-foot button').find(node => node.text() === '保存').trigger('click')
    await flushPromises()

    const call = api.mock.calls.find(([path]) => path === '/flows/42/schedule')
    expect(call).toBeTruthy()
    expect(call[1]).toMatchObject({ method: 'PUT' })
    expect(JSON.parse(call[1].body)).toEqual({
      enabled: true, type: 'INTERVAL', cron: null, intervalSeconds: 7200
    })
  })

  it('blocks saving while the preview reports an invalid expression', async () => {
    api.mockImplementation(async path => {
      if (path === '/flows/schedule/preview') {
        return { valid: false, timeZone: 'Asia/Shanghai', nextRunTimes: [], error: 'cron 表达式无效：小时超出范围' }
      }
      return {}
    })
    await mountDialog()

    await wrapper.find('input[aria-label="cron 表达式"]').setValue('0 0 99 * * *')
    await settlePreview()
    expect(wrapper.text()).toContain('cron 表达式无效')

    await wrapper.findAll('.modal-foot button').find(node => node.text() === '保存').trigger('click')
    await flushPromises()

    expect(CdcMessage.warning).toHaveBeenCalledWith(expect.stringContaining('cron 表达式无效'))
    expect(api.mock.calls.some(([path]) => path === '/flows/42/schedule')).toBe(false)
  })

  it('lists the shared presets and fills the cron when one is picked', async () => {
    await mountDialog()

    await wrapper.findAll('.select-trigger')[0].trigger('click')
    await flushPromises()
    const options = wrapper.findAll('[role=option]').map(node => node.text())
    expect(options).toEqual(['每 5 分钟', '每天 02:00'])

    await wrapper.findAll('[role=option]').find(node => node.text() === '每 5 分钟').trigger('click')
    await flushPromises()
    expect(wrapper.find('input[aria-label="cron 表达式"]').element.value).toBe('0 */5 * * * *')
  })

  it('adds a preset through the shared preset list', async () => {
    await mountDialog()

    await wrapper.findAll('button').find(node => node.text() === '管理').trigger('click')
    await flushPromises()
    await wrapper.find('input[aria-label="新预设名称"]').setValue('每天 06:30')
    await wrapper.find('input[aria-label="新预设 cron"]').setValue('0 30 6 * * *')
    await wrapper.findAll('button').find(node => node.text() === '添加').trigger('click')
    await flushPromises()

    const call = api.mock.calls.find(([path, options]) => path === '/flows/schedule/presets'
      && options?.method === 'PUT')
    expect(call).toBeTruthy()
    expect(JSON.parse(call[1].body).presets).toEqual([
      ...presetList,
      { label: '每天 06:30', cron: '0 30 6 * * *' }
    ])
  })

  it('deletes a preset from the shared preset list', async () => {
    await mountDialog()

    await wrapper.findAll('button').find(node => node.text() === '管理').trigger('click')
    await flushPromises()
    await wrapper.find('[aria-label="删除预设 每 5 分钟"]').trigger('click')
    await flushPromises()

    const call = api.mock.calls.find(([path, options]) => path === '/flows/schedule/presets'
      && options?.method === 'PUT')
    expect(call).toBeTruthy()
    expect(JSON.parse(call[1].body).presets).toEqual([{ label: '每天 02:00', cron: '0 0 2 * * *' }])
  })

  it('clears the schedule after confirmation', async () => {
    CdcMessageBox.confirm.mockResolvedValue()
    await mountDialog()

    const clear = wrapper.findAll('.modal-foot button').find(node => node.text() === '清空')
    expect(clear).toBeTruthy()
    await clear.trigger('click')
    await flushPromises()

    expect(api).toHaveBeenCalledWith('/flows/42/schedule', { method: 'DELETE' })
    expect(wrapper.emitted('saved')).toBeTruthy()
  })

  it('hides the clear action for flows that never had a schedule', async () => {
    await mountDialog({ ...flow, scheduleType: null, scheduleCron: null, scheduleEnabled: false })

    expect(wrapper.findAll('.modal-foot button').map(node => node.text())).not.toContain('清空')
  })
})
