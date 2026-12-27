<script setup lang="ts">
import { computed, ref } from 'vue'

const props = defineProps<{ name: string; args: string; ok: boolean | null; preview: string; durationMs?: number }>()
const open = ref(false)
const summary = computed(() => {
  try {
    const a = JSON.parse(props.args) as Record<string, unknown>
    const first = a.command ?? a.path ?? a.url ?? a.query ?? a.name ?? Object.values(a)[0]
    return typeof first === 'string' ? first : props.args
  } catch {
    return props.args
  }
})
const status = computed(() => (props.ok === null ? 'running' : props.ok ? 'ok' : 'failed'))
</script>

<template>
  <div class="tool card" :class="status">
    <button class="head ghost" @click="open = !open">
      <span class="dot" />
      <span class="name">{{ name }}</span>
      <span class="sum mono">{{ summary }}</span>
      <span class="spacer" />
      <span v-if="durationMs !== undefined" class="muted">{{ durationMs }}ms</span>
      <span class="tag" :class="{ ok: status === 'ok', err: status === 'failed' }">{{ status }}</span>
      <span class="muted">{{ open ? '▾' : '▸' }}</span>
    </button>
    <div v-if="open" class="body">
      <div class="muted">参数</div>
      <pre>{{ args }}</pre>
      <template v-if="preview">
        <div class="muted">结果</div>
        <pre>{{ preview }}</pre>
      </template>
    </div>
  </div>
</template>

<style scoped>
.tool { margin: 6px 0; overflow: hidden; }
.head { display: flex; align-items: center; gap: 8px; width: 100%; padding: 6px 10px; text-align: left; color: var(--text); }
.name { font-weight: 600; color: var(--accent); }
.sum { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--muted); max-width: 60%; }
.dot { width: 8px; height: 8px; border-radius: 50%; background: var(--muted); flex: none; }
.running .dot { background: var(--accent); animation: pulse 1s infinite alternate; }
.ok .dot { background: var(--ok); }
.failed .dot { background: var(--err); }
.body { padding: 4px 12px 10px; border-top: 1px solid var(--line); }
.body pre { background: var(--bg); padding: 6px 8px; border-radius: 6px; margin: 4px 0 8px; max-height: 240px; overflow: auto; }
@keyframes pulse { to { opacity: .3; } }
</style>
