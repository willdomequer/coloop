<script setup lang="ts">
import type { ApprovalChoice, ApprovalPayload } from '@/api/protocol'

defineProps<{ approval: ApprovalPayload; busy?: boolean }>()
const emit = defineEmits<{ respond: [choice: ApprovalChoice] }>()
const labels: Record<ApprovalChoice, string> = { allow_once: '允许本次', allow_session: '本会话允许同类', deny: '拒绝' }
</script>

<template>
  <div class="approval card" role="alertdialog" aria-label="需要确认">
    <div class="title">⚠ 需要确认 <span class="muted">({{ approval.tool }})</span></div>
    <pre class="cmd">{{ approval.command || approval.summary }}</pre>
    <div class="muted">原因：{{ approval.reason }} <span class="tag">{{ approval.rule }}</span></div>
    <div class="row actions">
      <button
        v-for="o in approval.options" :key="o" :disabled="busy"
        :class="{ primary: o === 'allow_once', danger: o === 'deny' }" :data-choice="o"
        @click="emit('respond', o)"
      >{{ labels[o] ?? o }}</button>
    </div>
  </div>
</template>

<style scoped>
.approval { border-color: #5c4d1d; padding: 12px 14px; margin: 8px 0; background: #1d1a12; }
.title { color: var(--warn); font-weight: 600; margin-bottom: 6px; }
.cmd { background: var(--bg); padding: 6px 8px; border-radius: 6px; margin-bottom: 6px; }
.actions { margin-top: 10px; }
</style>
