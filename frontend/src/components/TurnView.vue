<script setup lang="ts">
import { computed, ref } from 'vue'
import { processLabel, type Turn } from '@/stores/turns'
import MessageItem from './MessageItem.vue'

const props = defineProps<{ turn: Turn; live: boolean }>()
const expanded = ref(false)
// while the round is still running everything is shown; once it is done the process folds away
const foldable = computed(() => !props.live && props.turn.process.length > 0)
const showProcess = computed(() => props.live || expanded.value)
const label = computed(() => processLabel(props.turn))
</script>

<template>
  <div class="turn">
    <MessageItem v-if="turn.user" :item="turn.user" />
    <button
      v-if="foldable" class="fold ghost" :class="{ open: expanded }" :aria-expanded="expanded"
      @click="expanded = !expanded"
    >
      <span class="chev">{{ expanded ? '▾' : '▸' }}</span>
      <span class="flabel">{{ expanded ? '收起' : '查看' }} {{ label }}</span>
      <span v-if="turn.failedTools" class="tag err">失败 {{ turn.failedTools }}</span>
    </button>
    <div v-if="turn.process.length && showProcess" class="process" :class="{ folded: foldable }">
      <MessageItem v-for="(it, i) in turn.process" :key="i" :item="it" />
    </div>
    <MessageItem v-if="turn.answer" :item="turn.answer" />
    <MessageItem v-for="(it, i) in turn.alerts" :key="'a' + i" :item="it" />
  </div>
</template>

<style scoped>
.fold { display: inline-flex; align-items: center; gap: 6px; padding: 2px 10px 2px 8px; margin: 6px 0 2px -8px; font-size: 12.5px; border-radius: 12px; border: 1px solid transparent; }
.fold:hover, .fold.open { border-color: var(--line); }
.fold:hover, .fold.open { color: var(--accent); background: var(--bg-2); }
.chev { font-size: 10px; }
.process.folded { border-left: 2px solid var(--line); padding-left: 12px; margin: 0 0 6px 6px; }
</style>
