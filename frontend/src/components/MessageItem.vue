<script setup lang="ts">
import { computed } from 'vue'
import { renderMarkdown } from '@/api/markdown'
import type { ChatItem } from '@/stores/chat'
import ToolCard from './ToolCard.vue'

const props = defineProps<{ item: ChatItem }>()
const html = computed(() => (props.item.kind === 'assistant' ? renderMarkdown(props.item.text) : ''))
</script>

<template>
  <div v-if="item.kind === 'user'" class="msg user"><div class="bubble">{{ item.text }}</div></div>
  <div v-else-if="item.kind === 'assistant'" class="msg assistant">
    <!-- renderMarkdown escapes all input before adding whitelisted tags -->
    <div class="md" :class="{ streaming: item.streaming }" v-html="html" />
  </div>
  <div v-else-if="item.kind === 'reasoning'" class="reasoning" :class="{ streaming: item.streaming }">
    <div class="rlabel">💭 思考</div>{{ item.text }}
  </div>
  <ToolCard v-else-if="item.kind === 'tool'" v-bind="item" />
  <div v-else class="notice" :class="item.tone">{{ item.text }}</div>
</template>

<style scoped>
.msg { margin: 10px 0; }
.user { display: flex; justify-content: flex-end; }
.user .bubble { background: var(--bg-3); border: 1px solid var(--line); padding: 8px 12px; border-radius: 12px 12px 2px 12px; max-width: 78%; white-space: pre-wrap; }
.md :deep(p) { margin: 4px 0 8px; }
.md :deep(pre.code) { background: var(--bg-2); border: 1px solid var(--line); padding: 8px 10px; border-radius: 6px; margin: 6px 0; overflow: auto; }
.md :deep(code) { background: var(--bg-3); padding: 0 4px; border-radius: 4px; }
.md :deep(pre code) { background: none; padding: 0; }
.md :deep(ul), .md :deep(ol) { margin: 4px 0 8px; padding-left: 22px; }
.md :deep(h3), .md :deep(h4), .md :deep(h5) { margin: 10px 0 4px; }
.streaming::after { content: '▍'; color: var(--accent); animation: blink 1s steps(1) infinite; }
.reasoning { color: var(--muted); font-size: 13px; white-space: pre-wrap; margin: 6px 0; padding: 6px 10px; background: var(--bg-2); border-radius: 6px; }
.rlabel { font-size: 11.5px; margin-bottom: 2px; }
.notice { text-align: center; font-size: 12px; color: var(--muted); margin: 8px 0; }
.notice.error { color: var(--err); }
@keyframes blink { 50% { opacity: 0; } }
</style>
