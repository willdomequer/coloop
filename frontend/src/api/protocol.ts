// Mirror of src/coloop/gateway/protocol.py (protocol v1). tests/test_gateway.py checks method names.

export const PROTOCOL_VERSION = 1

export const METHODS = [
  "connect", "health", "status",
  "chat.send", "chat.abort", "chat.history", "chat.flush",
  "sessions.list", "sessions.create", "sessions.subscribe", "sessions.reset", "sessions.delete",
  "sessions.compact",
  "agent.wait",
  "approval.respond", "approval.list_pending", "clarify.respond",
  "config.get", "config.set", "models.list",
  "skills.list", "skills.view", "memory.list", "memory.search",
  "cron.list", "cron.add", "cron.remove", "cron.toggle", "cron.run", "cron.logs",
  "plugins.list", "channels.list", "channels.pair",
] as const
export type Method = (typeof METHODS)[number]

export type QueueMode = 'followup' | 'steer' | 'collect' | 'interrupt'
export type ApprovalChoice = 'allow_once' | 'allow_session' | 'deny'

export interface ReqFrame { type: 'req'; id: string; method: Method; params: Record<string, unknown> }
export interface ResFrame {
  type: 'res'; id: string; ok: boolean; payload?: unknown
  error?: { code: string; message: string }
}
export interface EventFrame<P = Record<string, unknown>> { type: 'event'; event: EventName; seq: number; payload: P }
export type Frame = ResFrame | EventFrame
export type EventName = 'agent' | 'approval' | 'clarify' | 'compaction' | 'session' | 'presence' | 'gateway' | 'cron'

export interface Hello {
  server: string; version: string; protocol: number; agents: string[]
  model: string; permissionMode: string; workspace: string; queueModes: QueueMode[]; clientId: string
}

interface AgentBase { runId: string; sessionKey: string }
export type AgentEvent =
  | (AgentBase & { stream: 'lifecycle'; phase: 'start' })
  | (AgentBase & { stream: 'lifecycle'; phase: 'end'; text: string; usage: Record<string, number> })
  | (AgentBase & { stream: 'lifecycle'; phase: 'error'; error: string; retryable?: boolean })
  | (AgentBase & { stream: 'lifecycle'; phase: 'aborted'; reason: string })
  | (AgentBase & { stream: 'assistant' | 'reasoning'; delta: string })
  | (AgentBase & { stream: 'tool'; phase: 'start'; callId: string; name: string; args: string })
  | (AgentBase & { stream: 'tool'; phase: 'end'; callId: string; ok: boolean; preview: string; durationMs: number })
  | (AgentBase & { stream: 'steer'; text: string })
  | (AgentBase & { stream: 'subagent'; depth: number; taskIndex: number; task: string; childSession: string; child: Record<string, unknown> })

export interface ApprovalPayload {
  approvalId: string; sessionKey: string; runId: string; callId: string; tool: string
  command: string | null; summary: string; reason: string; rule: string; options: ApprovalChoice[]
  phase?: 'request' | 'resolved'; answer?: string | null
}
export interface ClarifyPayload {
  clarifyId: string; sessionKey: string; question: string; options: string[]
  phase?: 'request' | 'resolved'; answer?: string | null
}
export interface CompactionPayload { sessionKey: string; runId: string | null; beforeTokens: number; afterTokens: number }
export interface SessionStatusPayload { sessionKey: string; status: string; queued?: number; collecting?: number }

export type HistoryItem =
  | { role: 'user' | 'assistant'; text: string }
  | { role: 'tool'; callId: string; name: string; args: string; ok: boolean | null; preview: string; durationMs?: number }

export interface HistoryPayload {
  sessionKey: string; title: string; items: HistoryItem[]; status: string; currentRun: string | null
  queued: number; pending: (ApprovalPayload | ClarifyPayload)[]; todos: { content: string; status: string }[]
  stateVersion: number; usage: Record<string, number>; contextTokens: number; window: number
  permissionMode: string; compacted: number
}
export interface SessionRow {
  sessionKey: string; title: string; updatedAt: string; messages: number; workspace: string | null; status: string
}
export interface ModelRow { spec: string; id: string; description: string; contextLength: number | null; current: boolean }
