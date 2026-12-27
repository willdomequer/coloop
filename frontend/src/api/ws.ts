import { PROTOCOL_VERSION, type EventFrame, type Frame, type Hello, type Method, type ResFrame } from './protocol'

export class RpcError extends Error {
  constructor(public code: string, message: string) {
    super(message)
  }
}

type Listener = (ev: EventFrame) => void
type StateListener = (state: ConnState, detail?: string) => void
export type ConnState = 'idle' | 'connecting' | 'open' | 'closed' | 'unauthorized'

interface WsLike {
  readyState: number
  send(data: string): void
  close(code?: number): void
  onopen: ((ev: unknown) => void) | null
  onmessage: ((ev: { data: unknown }) => void) | null
  onclose: ((ev: { code: number }) => void) | null
  onerror: ((ev: unknown) => void) | null
}
export type WsFactory = (url: string) => WsLike

/**
 * Gateway client: connect handshake, req/res pairing by id, event fan-out, auto-reconnect.
 * Events are not replayed by the server; listeners re-fetch state on 'open' (see stores/connection).
 */
export class GatewayClient {
  hello: Hello | null = null
  state: ConnState = 'idle'
  private ws: WsLike | null = null
  private seq = 0
  private pending = new Map<string, { resolve: (v: unknown) => void; reject: (e: Error) => void }>()
  private listeners = new Set<Listener>()
  private stateListeners = new Set<StateListener>()
  private retry = 0
  private stopped = false
  private timer: ReturnType<typeof setTimeout> | null = null

  constructor(
    private url: string,
    private token: string,
    private factory: WsFactory = (u) => new WebSocket(u) as unknown as WsLike,
  ) {}

  onEvent(fn: Listener): () => void {
    this.listeners.add(fn)
    return () => this.listeners.delete(fn)
  }

  onState(fn: StateListener): () => void {
    this.stateListeners.add(fn)
    return () => this.stateListeners.delete(fn)
  }

  private setState(s: ConnState, detail?: string) {
    this.state = s
    this.stateListeners.forEach((fn) => fn(s, detail))
  }

  connect(): Promise<Hello> {
    this.stopped = false
    this.setState('connecting')
    return new Promise((resolve, reject) => {
      const ws = this.factory(this.url)
      this.ws = ws
      let handshaken = false
      ws.onopen = () => {
        const id = 'c' + ++this.seq
        this.pending.set(id, {
          resolve: (v) => {
            handshaken = true
            this.retry = 0
            this.hello = v as Hello
            this.setState('open')
            resolve(this.hello)
          },
          reject: (e) => {
            if (e instanceof RpcError && e.code === 'unauthorized') {
              this.stopped = true
              this.setState('unauthorized', e.message)
            }
            reject(e)
          },
        })
        ws.send(JSON.stringify({
          type: 'req', id, method: 'connect',
          params: { token: this.token, client: { name: 'web', version: '0.1.0' }, protocol: PROTOCOL_VERSION },
        }))
      }
      ws.onmessage = (msg) => this.handle(String(msg.data))
      ws.onerror = () => { /* onclose follows */ }
      ws.onclose = (ev) => {
        this.failPending(new RpcError('closed', 'connection closed'))
        if (!handshaken) reject(new RpcError(ev.code === 4401 ? 'unauthorized' : 'closed', 'connection closed'))
        if (this.state !== 'unauthorized') this.setState('closed')
        this.scheduleReconnect()
      }
    })
  }

  private handle(raw: string) {
    let frame: Frame
    try {
      frame = JSON.parse(raw) as Frame
    } catch {
      return
    }
    if (frame.type === 'res') {
      const p = this.pending.get(frame.id)
      if (!p) return
      this.pending.delete(frame.id)
      const res = frame as ResFrame
      if (res.ok) p.resolve(res.payload)
      else p.reject(new RpcError(res.error?.code ?? 'error', res.error?.message ?? 'request failed'))
    } else if (frame.type === 'event') {
      this.listeners.forEach((fn) => fn(frame as EventFrame))
    }
  }

  private failPending(err: Error) {
    this.pending.forEach((p) => p.reject(err))
    this.pending.clear()
  }

  private scheduleReconnect() {
    if (this.stopped) return
    const delay = Math.min(10_000, 500 * 2 ** this.retry++)
    this.timer = setTimeout(() => { this.connect().catch(() => undefined) }, delay)
  }

  request<T = unknown>(method: Method, params: Record<string, unknown> = {}): Promise<T> {
    const ws = this.ws
    if (!ws || this.state !== 'open') return Promise.reject(new RpcError('closed', 'not connected'))
    const id = 'r' + ++this.seq
    return new Promise<T>((resolve, reject) => {
      this.pending.set(id, { resolve: (v) => resolve(v as T), reject })
      ws.send(JSON.stringify({ type: 'req', id, method, params }))
    })
  }

  close() {
    this.stopped = true
    if (this.timer) clearTimeout(this.timer)
    this.ws?.close()
  }
}

/** Token comes from the URL fragment (#token=…, never sent to servers/logs) and is kept in sessionStorage. */
export function takeToken(loc: Location = window.location, storage: Storage = window.sessionStorage): string | null {
  const m = /(?:^#|&)token=([^&]+)/.exec(loc.hash)
  if (m?.[1]) {
    const t = decodeURIComponent(m[1])
    storage.setItem('coloop.token', t)
    history.replaceState(null, '', loc.pathname + loc.search)
    return t
  }
  return storage.getItem('coloop.token')
}

export function wsUrl(loc: Location = window.location): string {
  return `${loc.protocol === 'https:' ? 'wss' : 'ws'}://${loc.host}/ws`
}
