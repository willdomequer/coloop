<script setup lang="ts">
import { ref } from 'vue'
import type { ClarifyPayload } from '@/api/protocol'

defineProps<{ clarify: ClarifyPayload }>()
const emit = defineEmits<{ answer: [text: string] }>()
const text = ref('')
</script>

<template>
  <div class="clarify card">
    <div class="q">? {{ clarify.question }}</div>
    <div v-if="clarify.options.length" class="row opts">
      <button v-for="o in clarify.options" :key="o" @click="emit('answer', o)">{{ o }}</button>
    </div>
    <form class="row" @submit.prevent="text.trim() && emit('answer', text.trim())">
      <input v-model="text" placeholder="输入回答…" style="flex: 1" />
      <button class="primary" :disabled="!text.trim()">回答</button>
    </form>
  </div>
</template>

<style scoped>
.clarify { padding: 12px 14px; margin: 8px 0; border-color: var(--accent-2); }
.q { color: var(--accent); font-weight: 600; margin-bottom: 8px; }
.opts { flex-wrap: wrap; margin-bottom: 8px; }
</style>
