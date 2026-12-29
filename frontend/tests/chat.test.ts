import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useChatStore } from '@/stores/chat'
import type { EventFrame } from '@/api/protocol'

let seq = 0
const ev = (event: EventFrame['event'], payload: Record<string, unknown>): EventFrame =>
  ({ type: 'event', event, seq: ++seq, payload: { sessionKey: 's1', runId: 'r1', ...payload } })

describe('chat store state machine', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('streams text, runs tools, waits for approval and finishes', () => {
    const c = useChatStore()
    c.reset('s1')
    c.addUser('rm build')
    c.apply(ev('agent', { stream: 'lifecycle', phase: 'start' }))
    expect(c.state).toBe('streaming')
    c.apply(ev('agent', { stream: 'assistant', delta: '好的，' }))
    c.apply(ev('agent', { stream: 'assistant', delta: '我来删除' }))
    expect(c.items[1]).toMatchObject({ kind: 'assistant', text: '好的，我来删除', streaming: true })
    c.apply(ev('agent', { stream: 'tool', phase: 'start', callId: 'c1', name: 'exec', args: '{"command":"rm -rf build"}' }))
    expect(c.state).toBe('tool_running')
    expect(c.items[1]).toMatchObject({ streaming: false })
    c.apply(ev('approval', { phase: 'request', approvalId: 'a1', command: 'rm -rf build', options: ['allow_once', 'deny'] }))
    expect(c.state).toBe('awaiting_approval')
    expect(c.approvals).toHaveLength(1)
    c.apply(ev('approval', { phase: 'resolved', approvalId: 'a1', answer: 'allow_once' }))
    expect(c.state).toBe('tool_running')
    expect(c.approvals).toHaveLength(0)
    c.apply(ev('agent', { stream: 'tool', phase: 'end', callId: 'c1', ok: true, preview: '', durationMs: 12 }))
    expect(c.items[2]).toMatchObject({ kind: 'tool', ok: true, durationMs: 12 })
    expect(c.state).toBe('streaming')
    c.apply(ev('agent', { stream: 'assistant', delta: '已删除' }))
    c.apply(ev('agent', { stream: 'lifecycle', phase: 'end', text: '已删除', usage: { input_tokens: 10, output_tokens: 3 } }))
    expect(c.state).toBe('done')
    expect(c.usage).toMatchObject({ input_tokens: 10, output_tokens: 3 })
    expect(c.items.map((i) => i.kind)).toEqual(['user', 'assistant', 'tool', 'assistant'])
  })

  it('ignores events for other sessions', () => {
    const c = useChatStore()
    c.reset('other')
    c.apply(ev('agent', { stream: 'assistant', delta: 'x' }))
    expect(c.items).toHaveLength(0)
  })

  it('renders end text when there were no deltas, and handles error / aborted', () => {
    const c = useChatStore()
    c.reset('s1')
    c.apply(ev('agent', { stream: 'lifecycle', phase: 'start' }))
    c.apply(ev('agent', { stream: 'lifecycle', phase: 'end', text: 'budget exhausted', usage: {} }))
    expect(c.items.at(-1)).toMatchObject({ kind: 'assistant', text: 'budget exhausted' })
    c.apply(ev('agent', { stream: 'lifecycle', phase: 'error', error: 'provider error' }))
    expect(c.state).toBe('error')
    expect(c.items.at(-1)).toMatchObject({ kind: 'notice', tone: 'error' })
    c.apply(ev('agent', { stream: 'lifecycle', phase: 'aborted', reason: 'aborted' }))
    expect(c.state).toBe('aborted')
  })

  it('loads history including a pending approval', () => {
    const c = useChatStore()
    c.loadHistory({
      sessionKey: 's1', title: 't', status: 'running', currentRun: 'r1', queued: 1, stateVersion: 3,
      items: [{ role: 'user', text: 'q' }, { role: 'tool', callId: 'c', name: 'exec', args: '{}', ok: null, preview: '' }],
      pending: [{ approvalId: 'a', sessionKey: 's1', runId: 'r1', callId: 'c', tool: 'exec', command: 'rm x',
        summary: '', reason: 'r', rule: 'rm', options: ['deny'] }],
      todos: [], usage: {}, contextTokens: 10, window: 100, permissionMode: 'auto', compacted: 0,
    })
    expect(c.state).toBe('awaiting_approval')
    expect(c.items[1]).toMatchObject({ kind: 'tool', name: 'exec' })
    expect(c.queued).toBe(1)
  })
})

describe('reasoning deltas', () => {
  beforeEach(() => setActivePinia(createPinia()))
  it('accumulates reasoning and closes it when the answer starts', () => {
    const c = useChatStore()
    c.reset('s1')
    c.apply(ev('agent', { stream: 'reasoning', delta: '想' }))
    c.apply(ev('agent', { stream: 'reasoning', delta: '一想' }))
    c.apply(ev('agent', { stream: 'assistant', delta: '答' }))
    expect(c.items[0]).toMatchObject({ kind: 'reasoning', text: '想一想', streaming: false })
    expect(c.items[1]).toMatchObject({ kind: 'assistant', text: '答' })
  })
})

describe('subagent events', () => {
  beforeEach(() => setActivePinia(createPinia()))
  it('collects child progress into one item per sub-task', () => {
    const c = useChatStore()
    c.reset('s1')
    const sub = (child: Record<string, unknown>) =>
      ev('agent', { stream: 'subagent', depth: 1, taskIndex: 0, task: '统计文件', childSession: 'sub-1', child })
    c.apply(sub({ stream: 'lifecycle', phase: 'start' }))
    c.apply(sub({ stream: 'tool', phase: 'start', name: 'exec' }))
    c.apply(sub({ stream: 'lifecycle', phase: 'end', text: '3 个文件' }))
    expect(c.items).toEqual([{ kind: 'subagent', index: 0, task: '统计文件', session: 'sub-1', status: 'ok', steps: ['exec'], result: '3 个文件' }])
  })
})
