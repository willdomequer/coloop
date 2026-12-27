<script setup lang="ts">
import { onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { useConnection } from '@/stores/connection'

const conn = useConnection()
const router = useRouter()
onMounted(() => conn.refreshSessions())

async function remove(key: string) {
  if (!confirm('删除这个会话？原始记录将从数据库移除。')) return
  await conn.rpc('sessions.delete', { sessionKey: key })
  await conn.refreshSessions()
}
async function compact(key: string) {
  const r = await conn.rpc<{ compacted: boolean; beforeTokens?: number; afterTokens?: number }>('sessions.compact', { sessionKey: key })
  alert(r.compacted ? `已压缩：~${r.beforeTokens} → ~${r.afterTokens} tokens` : '没有可压缩的内容')
}
</script>

<template>
  <div class="page">
    <h2>会话</h2>
    <table class="grid">
      <thead><tr><th>标题</th><th>消息</th><th>更新</th><th>状态</th><th>工作区</th><th /></tr></thead>
      <tbody>
        <tr v-for="s in conn.sessions" :key="s.sessionKey">
          <td><a href="#" @click.prevent="router.push({ name: 'chat', params: { key: s.sessionKey } })">{{ s.title || '(无标题)' }}</a>
            <div class="muted mono">{{ s.sessionKey }}</div></td>
          <td>{{ s.messages }}</td>
          <td>{{ new Date(s.updatedAt).toLocaleString() }}</td>
          <td><span class="tag" :class="{ ok: s.status === 'running' }">{{ s.status }}</span></td>
          <td class="muted mono">{{ s.workspace }}</td>
          <td class="row"><button @click="compact(s.sessionKey)">压缩</button><button class="danger" @click="remove(s.sessionKey)">删除</button></td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<style scoped>
.grid { width: 100%; border-collapse: collapse; }
.grid th, .grid td { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--line); vertical-align: top; }
.grid th { color: var(--muted); font-weight: 500; font-size: 12px; }
</style>
