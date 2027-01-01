<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { ApprovalChoice, QueueMode } from '@/api/protocol'
import { useChatStore } from '@/stores/chat'
import { useConnection } from '@/stores/connection'
import SessionList from '@/components/SessionList.vue'
import TurnView from '@/components/TurnView.vue'
import { groupTurns } from '@/stores/turns'
import ApprovalCard from '@/components/ApprovalCard.vue'
import logoUrl from '@img/coloop-logo-reversed.svg' // 深色聊天区：用反白横版主标
import ClarifyCard from '@/components/ClarifyCard.vue'

const conn = useConnection()
const chat = useChatStore()
const route = useRoute()
const router = useRouter()
const draft = ref('')
const mode = ref<QueueMode>('followup')
const error = ref('')
const responding = ref(false)
const scroller = ref<HTMLElement | null>(null)
const ready = computed(() => conn.status === 'open')
const turns = computed(() => groupTurns(chat.items))

const modeHelp: Record<QueueMode, string> = {
  followup: '排队：当前任务结束后执行',
  steer: '插入：注入正在运行的任务',
  collect: '暂存：攒几条后合并发送',
  interrupt: '打断：中止当前任务，立即处理',
}

async function open(key: string) {
  error.value = ''
  if (route.params.key !== key) await router.replace({ name: 'chat', params: { key } })
  try {
    await conn.openSession(key)
  } catch (e) {
    error.value = (e as Error).message
  }
}

async function create() {
  const r = await conn.rpc<{ sessionKey: string }>('sessions.create')
  await open(r.sessionKey)
}

watch(
  () => [route.params.key, ready.value] as const,
  async ([key, ok]) => {
    if (!ok) return
    if (typeof key === 'string' && key && key !== chat.sessionKey) await open(key)
    else if (!key && !chat.sessionKey) chat.reset('')
  },
  { immediate: true },
)

async function send() {
  const text = draft.value.trim()
  if (!text || !ready.value) return
  error.value = ''
  if (!chat.sessionKey) {
    const r = await conn.rpc<{ sessionKey: string }>('sessions.create')
    chat.reset(r.sessionKey)
    await router.replace({ name: 'chat', params: { key: r.sessionKey } })
  }
  draft.value = ''
  const m = chat.busy || mode.value === 'collect' ? mode.value : 'followup'
  if (m !== 'steer' || !chat.busy) chat.addUser(text)
  if (!chat.title) chat.title = text.slice(0, 60)
  try {
    await conn.rpc('chat.send', { sessionKey: chat.sessionKey, text, mode: m, idempotencyKey: crypto.randomUUID() })
    void conn.refreshSessions()
  } catch (e) {
    error.value = (e as Error).message
  }
}

async function flush() {
  await conn.rpc('chat.flush', { sessionKey: chat.sessionKey })
}

async function abort() {
  await conn.rpc('chat.abort', { sessionKey: chat.sessionKey })
}

async function respond(approvalId: string, choice: ApprovalChoice) {
  responding.value = true
  try {
    await conn.rpc('approval.respond', { approvalId, choice })
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    responding.value = false
  }
}

async function answer(clarifyId: string, text: string) {
  await conn.rpc('clarify.respond', { clarifyId, answer: text })
}

function onKey(e: KeyboardEvent) {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault()
    void send()
  } else if (e.key === 'Escape' && chat.busy) {
    void abort()
  }
}

watch(
  () => [chat.items.length, chat.items[chat.items.length - 1]] as const,
  async () => {
    await nextTick()
    const el = scroller.value
    if (el && el.scrollHeight - el.scrollTop - el.clientHeight < 200) el.scrollTop = el.scrollHeight
  },
  { deep: true },
)
</script>

<template>
  <div class="chat">
    <SessionList :sessions="conn.sessions" :active="chat.sessionKey" @open="open" @create="create" />
    <section class="pane">
      <header class="bar">
        <strong>{{ chat.title || (chat.sessionKey ? '新会话' : 'Coloop') }}</strong>
        <span v-if="chat.sessionKey" class="muted mono">{{ chat.sessionKey.slice(0, 8) }}</span>
        <span class="spacer" />
        <span v-if="chat.queued" class="tag">排队 {{ chat.queued }}</span>
        <span class="tag" :class="{ warn: chat.state === 'awaiting_approval', err: chat.state === 'error' }">{{ chat.state }}</span>
      </header>
      <div ref="scroller" class="scroll">
        <div class="inner">
          <div v-if="!chat.items.length" class="empty">
            <img class="big" :src="logoUrl" alt="coloop" />
            <p>有什么可以帮你？</p>
            <p class="muted">Enter 发送 · Shift+Enter 换行 · 运行中 Esc 中断</p>
          </div>
          <TurnView v-for="(t, i) in turns" :key="i" :turn="t" :live="chat.busy && i === turns.length - 1" />
          <ApprovalCard
            v-for="a in chat.approvals" :key="a.approvalId" :approval="a" :busy="responding"
            @respond="(c) => respond(a.approvalId, c)"
          />
          <ClarifyCard v-if="chat.clarify" :clarify="chat.clarify" @answer="(t) => answer(chat.clarify!.clarifyId, t)" />
          <div v-if="chat.state === 'streaming' && chat.items[chat.items.length - 1]?.kind !== 'assistant'" class="thinking muted">思考中…</div>
        </div>
      </div>
      <footer class="composer">
        <div v-if="error" class="err">{{ error }}</div>
        <div class="box card">
          <textarea
            v-model="draft" rows="3" :disabled="!ready" :placeholder="ready ? '输入消息…' : '未连接'"
            @keydown="onKey"
          />
          <div class="row tools">
            <select v-model="mode" :title="modeHelp[mode]">
              <option v-for="(h, m) in modeHelp" :key="m" :value="m">{{ m }} · {{ h }}</option>
            </select>
            <button v-if="mode === 'collect'" class="ghost" @click="flush">合并发送</button>
            <span class="spacer" />
            <button v-if="chat.busy" class="danger" @click="abort">■ 停止</button>
            <button class="primary" :disabled="!draft.trim() || !ready" @click="send">发送</button>
          </div>
        </div>
      </footer>
    </section>
  </div>
</template>

<style scoped>
.chat { display: flex; height: 100%; min-height: 0; }
.pane { flex: 1; display: flex; flex-direction: column; min-width: 0; }
.bar { display: flex; gap: 10px; align-items: center; padding: 10px 20px; border-bottom: 1px solid var(--line); }
.scroll { flex: 1; overflow: auto; }
.inner { max-width: 860px; margin: 0 auto; padding: 16px 24px 24px; }
.empty { text-align: center; margin-top: 18vh; }
.empty .big { display: block; height: 96px; margin: 0 auto 4px; }
.thinking { font-size: 12px; margin: 8px 0; }
.composer { padding: 0 24px 16px; max-width: 908px; width: 100%; margin: 0 auto; }
.box { padding: 8px 10px; }
.box textarea { width: 100%; border: none; background: transparent; resize: none; padding: 4px; }
.tools select { max-width: 260px; font-size: 12px; padding: 3px 6px; }
.err { color: var(--err); font-size: 12px; margin-bottom: 6px; }
</style>
