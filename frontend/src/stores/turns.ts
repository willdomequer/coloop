import type { ChatItem } from './chat'

export interface Turn {
  user: Extract<ChatItem, { kind: 'user' }> | null
  /** reasoning, tool calls, intermediate assistant text and info notices — foldable */
  process: ChatItem[]
  /** the final reply of the round (last assistant text not followed by a tool call) */
  answer: Extract<ChatItem, { kind: 'assistant' }> | null
  /** errors / interruptions — always visible */
  alerts: ChatItem[]
  toolCount: number
  failedTools: number
  hasReasoning: boolean
}

/** Split the flat item list into rounds that start at each user message. */
export function groupTurns(items: ChatItem[]): Turn[] {
  const turns: Turn[] = []
  let body: ChatItem[] = []
  let user: Turn['user'] = null
  const flush = () => {
    if (!user && !body.length) return
    turns.push(buildTurn(user, body))
    body = []
  }
  for (const it of items) {
    if (it.kind === 'user') {
      flush()
      user = it
    } else {
      body.push(it)
    }
  }
  flush()
  return turns
}

function buildTurn(user: Turn['user'], body: ChatItem[]): Turn {
  const isAlert = (i: ChatItem) => i.kind === 'notice' && (i.tone === 'error' || i.text === '已中断当前回复')
  const alerts = body.filter(isAlert)
  const rest = body.filter((i) => !isAlert(i))
  // the answer is the trailing assistant text: nothing but notices may follow it
  let answerIdx = -1
  for (let k = rest.length - 1; k >= 0; k--) {
    const it = rest[k]!
    if (it.kind === 'assistant') {
      answerIdx = k
      break
    }
    if (it.kind !== 'notice') break
  }
  const answer = answerIdx >= 0 ? (rest[answerIdx] as Turn['answer']) : null
  const process = rest.filter((_, k) => k !== answerIdx)
  const tools = process.filter((i): i is Extract<ChatItem, { kind: 'tool' }> => i.kind === 'tool')
  return {
    user, process, answer, alerts,
    toolCount: tools.length,
    failedTools: tools.filter((t) => t.ok === false).length,
    hasReasoning: process.some((i) => i.kind === 'reasoning'),
  }
}

export function processLabel(t: Turn): string {
  const parts: string[] = []
  if (t.hasReasoning) parts.push('思考过程')
  if (t.toolCount) parts.push(`${t.toolCount} 次工具调用${t.failedTools ? `（${t.failedTools} 次失败）` : ''}`)
  const subs = t.process.filter((i) => i.kind === 'subagent').length
  if (subs) parts.push(`${subs} 个子任务`)
  const other = t.process.length - t.toolCount - subs - t.process.filter((i) => i.kind === 'reasoning').length
  if (!parts.length && other) parts.push(`${other} 条中间过程`)
  return parts.join(' · ')
}
