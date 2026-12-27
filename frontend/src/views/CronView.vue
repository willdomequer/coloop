<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useConnection } from '@/stores/connection'

const conn = useConnection()
const note = ref('')
const jobs = ref<unknown[]>([])
onMounted(async () => {
  const r = await conn.rpc<{ jobs: unknown[]; note?: string }>('cron.list')
  jobs.value = r.jobs
  note.value = r.note ?? ''
})
</script>

<template>
  <div class="page">
    <h2>定时任务</h2>
    <p class="muted">{{ note || (jobs.length ? '' : '暂无定时任务') }}</p>
  </div>
</template>
