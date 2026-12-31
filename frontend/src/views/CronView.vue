<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { useConnection } from '@/stores/connection'
import type { EventFrame } from '@/api/protocol'

interface Job {
  id: string; name: string; schedule: string; describe: string; prompt: string; timezone: string | null
  enabled: boolean; next_run_at: string | null; last_run_at: string | null; last_status: string | null
  delivery: { channel: string; peer_id: string } | null; running: boolean
}
interface Run { id: number; started_at: string; finished_at: string | null; status: string | null; output: string | null; delivered: string | null; missed: number }

const conn = useConnection()
const jobs = ref<Job[]>([])
const logs = ref<Record<string, Run[]>>({})
const form = ref({ schedule: 'every 1h', prompt: '', name: '', deliverTo: '', timezone: '' })
const error = ref('')
const busy = ref<string | null>(null)

const local = (iso: string | null) => (iso ? new Date(iso).toLocaleString() : '-')

async function load() {
  jobs.value = (await conn.rpc<{ jobs: Job[] }>('cron.list')).jobs
}
async function add() {
  error.value = ''
  try {
    await conn.rpc('cron.add', { ...form.value, deliverTo: form.value.deliverTo || null, timezone: form.value.timezone || null })
    form.value.prompt = ''
    form.value.name = ''
    await load()
  } catch (e) {
    error.value = (e as Error).message
  }
}
async function toggle(j: Job) {
  await conn.rpc('cron.toggle', { id: j.id, enabled: !j.enabled })
  await load()
}
async function remove(j: Job) {
  if (!confirm(`删除定时任务「${j.name}」？`)) return
  await conn.rpc('cron.remove', { id: j.id })
  await load()
}
async function runNow(j: Job) {
  busy.value = j.id
  try {
    await conn.rpc('cron.run', { id: j.id })
  } finally {
    busy.value = null
    await load()
    await showLogs(j, true)
  }
}
async function showLogs(j: Job, force = false) {
  if (logs.value[j.id] && !force) {
    delete logs.value[j.id]
    return
  }
  logs.value[j.id] = (await conn.rpc<{ runs: Run[] }>('cron.logs', { id: j.id, limit: 10 })).runs
}

let off: (() => void) | undefined
onMounted(async () => {
  await load()
  off = conn.client?.onEvent((ev: EventFrame) => {
    if (ev.event === 'cron') {
      void load()
      const id = (ev.payload as { jobId?: string }).jobId
      if (id && logs.value[id]) {
        const j = jobs.value.find((x) => x.id === id)
        if (j) void showLogs(j, true)
      }
    }
  })
})
onUnmounted(() => off?.())
</script>

<template>
  <div class="page">
    <h2>定时任务</h2>
    <form class="card add" @submit.prevent="add">
      <div class="row">
        <input v-model="form.schedule" placeholder="every 1h / */5 * * * * / @daily" style="width: 220px" />
        <input v-model="form.name" placeholder="名称（可选）" style="width: 160px" />
        <input v-model="form.timezone" placeholder="时区，如 Asia/Shanghai" style="width: 190px" />
        <input v-model="form.deliverTo" placeholder="推送 channel:peer（可选）" style="width: 200px" />
      </div>
      <div class="row">
        <input v-model="form.prompt" placeholder="每次执行时让 agent 做什么（需自包含）" style="flex: 1" />
        <button class="primary" :disabled="!form.prompt.trim() || !form.schedule.trim()">添加</button>
      </div>
      <div v-if="error" class="err">{{ error }}</div>
    </form>
    <p v-if="!jobs.length" class="muted">还没有定时任务。也可以直接对 agent 说「每天 9 点帮我……」，它会用 cron_add 创建。</p>
    <div v-for="j in jobs" :key="j.id" class="card job" :class="{ off: !j.enabled }">
      <div class="row">
        <span class="tag" :class="{ ok: j.enabled }">{{ j.enabled ? 'on' : 'off' }}</span>
        <strong>{{ j.name }}</strong>
        <span class="mono muted">{{ j.schedule }}</span>
        <span class="muted">· {{ j.describe }}</span>
        <span v-if="j.running" class="tag warn">运行中</span>
        <span class="spacer" />
        <button class="ghost" @click="showLogs(j)">记录</button>
        <button :disabled="busy === j.id || j.running" @click="runNow(j)">{{ busy === j.id ? '运行中…' : '立即运行' }}</button>
        <button @click="toggle(j)">{{ j.enabled ? '停用' : '启用' }}</button>
        <button class="danger" @click="remove(j)">删除</button>
      </div>
      <div class="muted meta">
        下次 {{ local(j.next_run_at) }} · 上次 {{ local(j.last_run_at) }} {{ j.last_status ?? '' }}
        <template v-if="j.delivery"> · 推送到 {{ j.delivery.channel }}:{{ j.delivery.peer_id }}</template>
        · <span class="mono">{{ j.id }}</span>
      </div>
      <div class="prompt">{{ j.prompt }}</div>
      <div v-if="logs[j.id]" class="logs">
        <div v-if="!logs[j.id]!.length" class="muted">暂无运行记录</div>
        <div v-for="r in logs[j.id]" :key="r.id" class="run">
          <div class="row">
            <span class="tag" :class="{ ok: r.status === 'ok', err: r.status && r.status !== 'ok' }">{{ r.status ?? 'running' }}</span>
            <span class="muted">{{ local(r.started_at) }}</span>
            <span v-if="r.missed" class="muted">（合并了 {{ r.missed }} 次错过的执行）</span>
            <span v-if="r.delivered" class="muted">→ {{ r.delivered }}</span>
          </div>
          <pre v-if="r.output">{{ r.output }}</pre>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.add { padding: 12px 14px; display: grid; gap: 8px; margin-bottom: 16px; }
.job { padding: 10px 14px; margin-bottom: 10px; }
.job.off { opacity: .65; }
.meta { font-size: 12px; margin-top: 4px; }
.prompt { margin-top: 6px; white-space: pre-wrap; }
.logs { margin-top: 8px; border-top: 1px solid var(--line); padding-top: 6px; }
.run { padding: 4px 0; }
.run pre { background: var(--bg); padding: 6px 8px; border-radius: 6px; margin-top: 4px; max-height: 200px; overflow: auto; }
.err { color: var(--err); font-size: 12px; }
</style>
