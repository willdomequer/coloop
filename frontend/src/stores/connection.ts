import { defineStore } from 'pinia'
import { markRaw } from 'vue'
import { GatewayClient, wsUrl, type ConnState } from '@/api/ws'
import type { EventFrame, Hello, Method, SessionRow } from '@/api/protocol'
import { useChatStore } from './chat'

export const useConnection = defineStore('connection', {
  state: () => ({
    client: null as GatewayClient | null,
    status: 'idle' as ConnState,
    detail: '',
    hello: null as Hello | null,
    token: '' as string,
    sessions: [] as SessionRow[],
    presence: 0,
  }),
  actions: {
    async start(token?: string) {
      const t = token ?? sessionStorage.getItem('coloop.token') ?? ''
      this.token = t
      if (!t) {
        this.status = 'unauthorized'
        this.detail = '缺少 token：请用 `coloop dashboard` 打印的链接打开控制台'
        return
      }
      this.client?.close()
      const c = markRaw(new GatewayClient(wsUrl(), t))
      this.client = c
      c.onState((s, d) => {
        this.status = s
        this.detail = d ?? ''
        if (s === 'open') void this.resync()
      })
      c.onEvent((ev) => this.onEvent(ev))
      try {
        this.hello = await c.connect()
      } catch {
        /* state listener already reflects the failure */
      }
    },
    saveToken(t: string) {
      sessionStorage.setItem('coloop.token', t)
      void this.start(t)
    },
    onEvent(ev: EventFrame) {
      const chat = useChatStore()
      chat.apply(ev)
      if (ev.event === 'session') {
        const p = ev.payload as { sessionKey: string; status: string }
        const row = this.sessions.find((s) => s.sessionKey === p.sessionKey)
        if (p.status === 'deleted') this.sessions = this.sessions.filter((s) => s.sessionKey !== p.sessionKey)
        else if (row) row.status = p.status
        else if (p.status !== 'idle') void this.refreshSessions()
        if (p.status === 'idle') {
          void this.refreshSessions().then(() => {
            const chat = useChatStore()
            const cur = this.sessions.find((x) => x.sessionKey === chat.sessionKey)
            if (cur?.title && !chat.title) chat.title = cur.title
          })
        }
      } else if (ev.event === 'presence') {
        this.presence = ((ev.payload as { clients?: unknown[] }).clients ?? []).length
      } else if (ev.event === 'gateway') {
        const p = ev.payload as { phase: string; config?: { model?: { primary: string }; permissions?: { mode: string } } }
        if (p.phase === 'config' && p.config && this.hello) {
          if (p.config.model) this.hello.model = p.config.model.primary
          if (p.config.permissions) this.hello.permissionMode = p.config.permissions.mode
        }
      }
    },
    /** Events are not replayed: after (re)connect pull the list and the open session's state. */
    async resync() {
      await this.refreshSessions()
      const chat = useChatStore()
      if (chat.sessionKey) await this.openSession(chat.sessionKey)
    },
    async refreshSessions() {
      if (this.status !== 'open') return
      const r = await this.rpc<{ sessions: SessionRow[] }>('sessions.list', { limit: 100 })
      this.sessions = r.sessions
    },
    async openSession(key: string) {
      const chat = useChatStore()
      chat.reset(key)
      const h = await this.rpc<import('@/api/protocol').HistoryPayload>('chat.history', { sessionKey: key })
      if (chat.sessionKey === key) chat.loadHistory(h)
    },
    rpc<T>(method: Method, params: Record<string, unknown> = {}): Promise<T> {
      if (!this.client) return Promise.reject(new Error('not connected'))
      return this.client.request<T>(method, params)
    },
  },
})
