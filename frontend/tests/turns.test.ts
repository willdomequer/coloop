import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { groupTurns, processLabel } from '@/stores/turns'
import type { ChatItem } from '@/stores/chat'
import TurnView from '@/components/TurnView.vue'

const items: ChatItem[] = [
  { kind: 'user', text: '删掉 a.txt' },
  { kind: 'reasoning', text: '先看看目录' },
  { kind: 'assistant', text: '我先列一下目录' },
  { kind: 'tool', callId: 'c1', name: 'exec', args: '{"command":"ls"}', ok: true, preview: 'a.txt' },
  { kind: 'tool', callId: 'c2', name: 'exec', args: '{"command":"rm a.txt"}', ok: false, preview: 'denied' },
  { kind: 'assistant', text: '已处理完毕' },
  { kind: 'user', text: '谢谢' },
  { kind: 'assistant', text: '不客气' },
  { kind: 'user', text: '写长文' },
  { kind: 'assistant', text: '写到一半' },
  { kind: 'notice', tone: 'info', text: '已中断当前回复' },
]

describe('groupTurns', () => {
  it('separates the final answer from the process of each round', () => {
    const [t1, t2, t3] = groupTurns(items)
    expect(t1!.answer?.text).toBe('已处理完毕')
    expect(t1!.process.map((i) => i.kind)).toEqual(['reasoning', 'assistant', 'tool', 'tool'])
    expect(processLabel(t1!)).toBe('思考过程 · 2 次工具调用（1 次失败）')
    expect(t2!.process).toEqual([])
    expect(t2!.answer?.text).toBe('不客气')
    expect(t3!.answer?.text).toBe('写到一半')
    expect(t3!.alerts.map((a) => a.kind)).toEqual(['notice'])  // interruptions stay visible
  })

  it('has no answer while a tool call is the last thing', () => {
    const [t] = groupTurns([{ kind: 'user', text: 'q' }, { kind: 'assistant', text: 'let me check' },
      { kind: 'tool', callId: 'c', name: 'exec', args: '{}', ok: null, preview: '' }])
    expect(t!.answer).toBeNull()
    expect(t!.process).toHaveLength(2)
  })
})

describe('TurnView', () => {
  const turn = groupTurns(items)[0]!

  it('folds process after the round ends and expands on click', async () => {
    const w = mount(TurnView, { props: { turn, live: false } })
    expect(w.text()).toContain('已处理完毕')
    expect(w.text()).not.toContain('我先列一下目录')
    expect(w.find('.tool').exists()).toBe(false)
    const btn = w.find('button.fold')
    expect(btn.text()).toContain('查看 思考过程 · 2 次工具调用')
    await btn.trigger('click')
    expect(w.findAll('.tool')).toHaveLength(2)
    expect(w.text()).toContain('先看看目录')
    expect(w.find('button.fold').text()).toContain('收起')
    await w.find('button.fold').trigger('click')
    expect(w.find('.tool').exists()).toBe(false)
  })

  it('shows everything while the round is running', () => {
    const w = mount(TurnView, { props: { turn, live: true } })
    expect(w.find('button.fold').exists()).toBe(false)
    expect(w.findAll('.tool')).toHaveLength(2)
  })

  it('shows no fold button for a plain answer', () => {
    const w = mount(TurnView, { props: { turn: groupTurns(items)[1]!, live: false } })
    expect(w.find('button.fold').exists()).toBe(false)
  })
})
