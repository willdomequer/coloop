import { defineStore } from 'pinia'
import type {
  AgentEvent, ApprovalPayload, ClarifyPayload, CompactionPayload, EventFrame, HistoryItem, HistoryPayload,
} from '@/api/protocol'

export type RunState = 'idle' | 'streaming' | 'tool_running' | 'awaiting_approval' | 'done' | 'error' | 'aborted'

export type ChatItem =
  | { kind: 'user'; text: string }
  | { kind: 'assistant'; text: string; streaming?: boolean; runId?: string }
  | { kind: 'reasoning'; text: string; streaming?: boolean }
  | { kind: 'subagent'; index: number; task: string; session: string; status: 'running' | 'ok' | 'failed'; steps: string[]; result: string }
  | { kind: 'tool'; callId: string; name: string; args: string; ok: boolean | null; preview: string; durationMs?: number }
  | { kind: 'notice'; text: string; tone: 'info' | 'error' }

function fromHistory(items: HistoryItem[]): ChatItem[] {
  return items.map((i): ChatItem => {
    if (i.role === 'tool') return { kind: 'tool', callId: i.callId, name: i.name, args: i.args, ok: i.ok, preview: i.preview }
    return { kind: i.role, text: i.text }
  })
}

/**
 * Pure event reducer for the active session. Kept free of I/O so it is unit-testable:
 * feed it gateway events, assert on items/state.
 */
export const useChatStore = defineStore('chat', {
  state: () => ({
    sessionKey: '' as string,
    title: '' as string,
    items: [] as ChatItem[],
    state: 'idle' as RunState,
    runId: null as string | null,
    approvals: [] as ApprovalPayload[],
    clarify: null as ClarifyPayload | null,
    queued: 0,
    usage: {} as Record<string, number>,
    contextTokens: 0,
    window: 0,
    permissionMode: '',
    lastError: '' as string,
  }),
  getters: {
    busy: (s) => s.state === 'streaming' || s.state === 'tool_running' || s.state === 'awaiting_approval',
  },
  actions: {
    reset(sessionKey = '') {
      this.$reset()
      this.sessionKey = sessionKey
    },
    loadHistory(h: HistoryPayload) {
      this.sessionKey = h.sessionKey
      this.title = h.title
      this.items = fromHistory(h.items)
      this.runId = h.currentRun
      this.state = h.currentRun ? 'streaming' : 'idle'
      this.queued = h.queued
      this.usage = h.usage
      this.contextTokens = h.contextTokens
      this.window = h.window
      this.permissionMode = h.permissionMode
      this.approvals = h.pending.filter((p): p is ApprovalPayload => 'approvalId' in p)
      this.clarify = (h.pending.find((p) => 'clarifyId' in p) as ClarifyPayload | undefined) ?? null
      if (this.approvals.length) this.state = 'awaiting_approval'
    },
    addUser(text: string) {
      this.items.push({ kind: 'user', text })
    },
    apply(frame: EventFrame) {
      const p = frame.payload as { sessionKey?: string }
      if (p.sessionKey && p.sessionKey !== this.sessionKey) return
      if (frame.event === 'agent') this.applyAgent(frame.payload as unknown as AgentEvent)
      else if (frame.event === 'approval') this.applyApproval(frame.payload as unknown as ApprovalPayload)
      else if (frame.event === 'clarify') {
        const c = frame.payload as unknown as ClarifyPayload
        this.clarify = c.phase === 'resolved' ? null : c
      } else if (frame.event === 'compaction') {
        const c = frame.payload as unknown as CompactionPayload
        this.items.push({ kind: 'notice', tone: 'info', text: `上下文已压缩：~${c.beforeTokens} → ~${c.afterTokens} tokens` })
      } else if (frame.event === 'session') {
        const s = frame.payload as unknown as { queued?: number }
        if (typeof s.queued === 'number') this.queued = s.queued
      }
    },
    applyAgent(e: AgentEvent) {
      const last = this.items[this.items.length - 1]
      switch (e.stream) {
        case 'lifecycle':
          if (e.phase === 'start') {
            this.runId = e.runId
            this.state = 'streaming'
            this.lastError = ''
          } else {
            this.finishStreaming()
            this.runId = null
            this.approvals = []
            this.clarify = null
            if (e.phase === 'end') {
              this.state = 'done'
              for (const [k, v] of Object.entries(e.usage ?? {})) this.usage[k] = (this.usage[k] ?? 0) + v
              // a reply rendered entirely from `end` (no deltas, e.g. budget message)
              const hasText = this.items.some((i) => i.kind === 'assistant' && i.runId === e.runId)
              if (!hasText && e.text) this.items.push({ kind: 'assistant', text: e.text, runId: e.runId })
            } else if (e.phase === 'error') {
              this.state = 'error'
              this.lastError = e.error
              this.items.push({ kind: 'notice', tone: 'error', text: e.error })
            } else {
              this.state = 'aborted'
              this.items.push({ kind: 'notice', tone: 'info', text: '已中断当前回复' })
            }
          }
          break
        case 'assistant':
          if (last?.kind === 'reasoning') last.streaming = false
          if (last?.kind === 'assistant' && last.streaming) last.text += e.delta
          else this.items.push({ kind: 'assistant', text: e.delta, streaming: true, runId: e.runId })
          if (this.state !== 'awaiting_approval') this.state = 'streaming'
          break
        case 'reasoning':
          if (last?.kind === 'reasoning' && last.streaming) last.text += e.delta
          else this.items.push({ kind: 'reasoning', text: e.delta, streaming: true })
          if (this.state !== 'awaiting_approval') this.state = 'streaming'
          break
        case 'tool':
          this.finishStreaming()
          if (e.phase === 'start') {
            this.items.push({ kind: 'tool', callId: e.callId, name: e.name, args: e.args, ok: null, preview: '' })
            this.state = 'tool_running'
          } else {
            const t = this.items.find((i) => i.kind === 'tool' && i.callId === e.callId)
            if (t && t.kind === 'tool') {
              t.ok = e.ok
              t.preview = e.preview
              t.durationMs = e.durationMs
            }
            if (!this.items.some((i) => i.kind === 'tool' && i.ok === null)) this.state = 'streaming'
          }
          break
        case 'subagent': {
          const c = e.child as { stream?: string; phase?: string; name?: string; text?: string; error?: string }
          let item = this.items.find((i) => i.kind === 'subagent' && i.session === e.childSession)
          if (!item) {
            item = { kind: 'subagent', index: e.taskIndex, task: e.task, session: e.childSession, status: 'running', steps: [], result: '' }
            this.items.push(item)
          }
          if (item.kind !== 'subagent') break
          if (c.stream === 'tool' && c.phase === 'start' && c.name) item.steps.push(c.name)
          else if (c.stream === 'lifecycle' && c.phase === 'end') { item.status = 'ok'; item.result = c.text ?? '' }
          else if (c.stream === 'lifecycle' && (c.phase === 'error' || c.phase === 'aborted')) { item.status = 'failed'; item.result = c.error ?? c.phase }
          break
        }
        case 'steer':
          this.items.push({ kind: 'notice', tone: 'info', text: `已插入当前任务：${e.text}` })
          break
      }
    },
    applyApproval(a: ApprovalPayload) {
      if (a.phase === 'resolved') {
        this.approvals = this.approvals.filter((x) => x.approvalId !== a.approvalId)
        if (!this.approvals.length && this.state === 'awaiting_approval') this.state = 'tool_running'
      } else if (!this.approvals.some((x) => x.approvalId === a.approvalId)) {
        this.approvals.push(a)
        this.state = 'awaiting_approval'
      }
    },
    finishStreaming() {
      for (const i of this.items) if (i.kind === 'assistant' || i.kind === 'reasoning') i.streaming = false
    },
  },
})
