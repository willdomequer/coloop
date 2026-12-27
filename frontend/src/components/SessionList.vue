<script setup lang="ts">
import type { SessionRow } from '@/api/protocol'

defineProps<{ sessions: SessionRow[]; active: string }>()
const emit = defineEmits<{ open: [key: string]; create: [] }>()
const ago = (iso: string) => {
  const s = (Date.now() - new Date(iso).getTime()) / 1000
  if (s < 60) return '刚刚'
  if (s < 3600) return `${Math.floor(s / 60)} 分钟前`
  if (s < 86400) return `${Math.floor(s / 3600)} 小时前`
  return new Date(iso).toLocaleDateString()
}
</script>

<template>
  <aside class="sessions">
    <button class="primary new" @click="emit('create')">＋ 新会话</button>
    <div class="list">
      <button
        v-for="s in sessions" :key="s.sessionKey" class="item ghost" :class="{ active: s.sessionKey === active }"
        @click="emit('open', s.sessionKey)"
      >
        <div class="title">
          <span v-if="s.status === 'running'" class="live" title="运行中" />{{ s.title || '(无标题)' }}
        </div>
        <div class="meta muted">{{ s.messages }} 条 · {{ ago(s.updatedAt) }} · {{ s.sessionKey.slice(0, 8) }}</div>
      </button>
      <div v-if="!sessions.length" class="muted empty">还没有会话</div>
    </div>
  </aside>
</template>

<style scoped>
.sessions { width: 250px; border-right: 1px solid var(--line); display: flex; flex-direction: column; background: var(--bg); }
.new { margin: 12px; }
.list { overflow: auto; flex: 1; padding: 0 6px 12px; }
.item { display: block; width: 100%; text-align: left; padding: 8px 10px; border-radius: 6px; color: var(--text); }
.item.active { background: var(--bg-3); border-color: var(--line); }
.title { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.meta { font-size: 11.5px; }
.live { display: inline-block; width: 7px; height: 7px; border-radius: 50%; background: var(--accent); margin-right: 6px; vertical-align: middle; }
.empty { padding: 12px; text-align: center; }
</style>
