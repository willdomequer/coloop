<script setup lang="ts">
import { computed } from 'vue'
import { useConnection } from '@/stores/connection'
import { useChatStore } from '@/stores/chat'

const conn = useConnection()
const chat = useChatStore()
const label = computed(() => ({ idle: '未连接', connecting: '连接中…', open: '已连接', closed: '已断开，重连中…', unauthorized: '未授权' })[conn.status])
const pct = computed(() => (chat.window ? Math.round((chat.contextTokens / chat.window) * 1000) / 10 : 0))
</script>

<template>
  <footer class="status">
    <span class="conn" :class="conn.status">● {{ label }}</span>
    <template v-if="conn.hello">
      <span>{{ conn.hello.model }}</span>
      <span>{{ chat.permissionMode || conn.hello.permissionMode }}</span>
      <span v-if="chat.sessionKey">in {{ chat.usage.input_tokens ?? 0 }} · out {{ chat.usage.output_tokens ?? 0 }}</span>
      <span v-if="chat.window">上下文 {{ pct }}%</span>
      <span v-if="conn.presence > 1">{{ conn.presence }} 个客户端在线</span>
      <span class="spacer" />
      <span class="mono">{{ conn.hello.workspace }}</span>
    </template>
  </footer>
</template>

<style scoped>
.status { flex: none !important; height: 26px; display: flex; gap: 16px; align-items: center; padding: 0 14px; border-top: 1px solid var(--line); background: var(--bg-2); color: var(--muted); font-size: 12px; white-space: nowrap; overflow: hidden; }
.conn.open { color: var(--ok); }
.conn.closed, .conn.connecting { color: var(--warn); }
.conn.unauthorized { color: var(--err); }
</style>
