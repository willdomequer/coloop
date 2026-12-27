import { describe, expect, it, vi } from 'vitest'
import { GatewayClient, RpcError, takeToken } from '@/api/ws'

class MockWs {
  static last: MockWs
  readyState = 1
  sent: Record<string, unknown>[] = []
  onopen: ((ev: unknown) => void) | null = null
  onmessage: ((ev: { data: unknown }) => void) | null = null
  onclose: ((ev: { code: number }) => void) | null = null
  onerror: ((ev: unknown) => void) | null = null
  constructor(public url: string) {
    MockWs.last = this
    queueMicrotask(() => this.onopen?.({}))
  }
  send(d: string) { this.sent.push(JSON.parse(d)) }
  close(code = 1000) { this.onclose?.({ code }) }
  reply(id: string, ok: boolean, payload: unknown = {}, error?: { code: string; message: string }) {
    this.onmessage?.({ data: JSON.stringify({ type: 'res', id, ok, payload, error }) })
  }
  event(event: string, payload: unknown, seq = 1) {
    this.onmessage?.({ data: JSON.stringify({ type: 'event', event, seq, payload }) })
  }
}

const factory = (u: string) => new MockWs(u)
const tick = () => new Promise((r) => setTimeout(r, 0))

async function connected() {
  const c = new GatewayClient('ws://x/ws', 'tok', factory)
  const p = c.connect()
  await tick()
  const ws = MockWs.last
  const connect = ws.sent[0] as { id: string; method: string; params: { token: string; protocol: number } }
  expect(connect.method).toBe('connect')
  expect(connect.params).toMatchObject({ token: 'tok', protocol: 1 })
  ws.reply(connect.id, true, { server: 'coloop', protocol: 1 })
  await p
  return { c, ws }
}

describe('GatewayClient', () => {
  it('handshakes, pairs requests by id, and dispatches events', async () => {
    const { c, ws } = await connected()
    expect(c.state).toBe('open')
    const events: unknown[] = []
    c.onEvent((e) => events.push(e.payload))
    const a = c.request('sessions.list')
    const b = c.request('status')
    const [ra, rb] = ws.sent.slice(1) as { id: string }[]
    ws.reply(rb!.id, true, { which: 'b' })
    ws.reply(ra!.id, true, { which: 'a' })
    await expect(a).resolves.toEqual({ which: 'a' })
    await expect(b).resolves.toEqual({ which: 'b' })
    ws.event('agent', { stream: 'assistant', delta: 'hi' })
    expect(events).toEqual([{ stream: 'assistant', delta: 'hi' }])
  })

  it('rejects with RpcError on error responses', async () => {
    const { c, ws } = await connected()
    const p = c.request('chat.send', {})
    ws.reply((ws.sent[1] as { id: string }).id, false, undefined, { code: 'bad_request', message: 'text is required' })
    await expect(p).rejects.toMatchObject({ code: 'bad_request' })
  })

  it('marks unauthorized and does not reconnect on bad token', async () => {
    vi.useFakeTimers()
    const c = new GatewayClient('ws://x/ws', 'bad', factory)
    const p = c.connect()
    await vi.advanceTimersByTimeAsync(0)
    const ws = MockWs.last
    ws.reply((ws.sent[0] as { id: string }).id, false, undefined, { code: 'unauthorized', message: 'invalid gateway token' })
    await expect(p).rejects.toBeInstanceOf(RpcError)
    ws.close(4401)
    expect(c.state).toBe('unauthorized')
    await vi.advanceTimersByTimeAsync(20_000)
    expect(MockWs.last).toBe(ws)
    vi.useRealTimers()
  })

  it('fails pending requests and reconnects after a drop', async () => {
    vi.useFakeTimers()
    const { c, ws } = await (async () => {
      const c = new GatewayClient('ws://x/ws', 'tok', factory)
      const p = c.connect()
      await vi.advanceTimersByTimeAsync(0)
      const ws = MockWs.last
      ws.reply((ws.sent[0] as { id: string }).id, true, {})
      await p
      return { c, ws }
    })()
    const pending = c.request('status')
    ws.close(1006)
    await expect(pending).rejects.toMatchObject({ code: 'closed' })
    expect(c.state).toBe('closed')
    await vi.advanceTimersByTimeAsync(600)
    expect(MockWs.last).not.toBe(ws)
    vi.useRealTimers()
  })
})

describe('takeToken', () => {
  it('reads #token from the fragment, stores it and strips it from the URL', () => {
    const store = new Map<string, string>()
    const storage = { getItem: (k: string) => store.get(k) ?? null, setItem: (k: string, v: string) => { store.set(k, v) } } as unknown as Storage
    const spy = vi.spyOn(history, 'replaceState')
    const loc = { hash: '#token=a%2Bb', pathname: '/chat', search: '' } as Location
    expect(takeToken(loc, storage)).toBe('a+b')
    expect(store.get('coloop.token')).toBe('a+b')
    expect(spy).toHaveBeenCalledWith(null, '', '/chat')
    expect(takeToken({ hash: '', pathname: '/', search: '' } as Location, storage)).toBe('a+b')
  })
})
