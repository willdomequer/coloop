<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useConnection } from '@/stores/connection'

interface Entry { target: string; content: string; origin: string; importance: number; created: string | null }
interface Result { content: string; origin: string; file: string; score: number }
const conn = useConnection()
const data = ref<{ enabled: boolean; root?: string; entries?: Entry[] } | null>(null)
const q = ref('')
const results = ref<Result[] | null>(null)

onMounted(async () => { data.value = await conn.rpc('memory.list') })
async function search() {
  results.value = (await conn.rpc<{ results: Result[] }>('memory.search', { query: q.value, k: 20 })).results
}
const groups = [{ t: 'user', label: 'USER.md · 用户画像' }, { t: 'memory', label: 'MEMORY.md · 长期知识' }]
</script>

<template>
  <div class="page">
    <h2>记忆 <span v-if="data?.root" class="muted mono">{{ data.root }}</span></h2>
    <p v-if="data && !data.enabled" class="muted">记忆未启用</p>
    <form class="row" @submit.prevent="search">
      <input v-model="q" placeholder="检索记忆（含每日笔记）" style="flex: 1; max-width: 420px" />
      <button :disabled="!q.trim()">搜索</button>
    </form>
    <div v-if="results" class="card box">
      <div v-if="!results.length" class="muted">无结果</div>
      <div v-for="(r, i) in results" :key="i" class="entry">
        {{ r.content }} <span class="tag" :class="{ warn: r.origin === 'untrusted' }">{{ r.origin }}</span>
        <span class="muted"> {{ r.file }} · {{ r.score }}</span>
      </div>
    </div>
    <section v-for="g in groups" :key="g.t">
      <h3>{{ g.label }}</h3>
      <div class="card box">
        <div v-for="(e, i) in data?.entries?.filter((x) => x.target === g.t)" :key="i" class="entry">
          {{ e.content }} <span class="tag" :class="{ warn: e.origin === 'untrusted' }">{{ e.origin }}</span>
          <span class="muted"> {{ e.created }}</span>
        </div>
        <div v-if="!data?.entries?.some((x) => x.target === g.t)" class="muted">（空）</div>
      </div>
    </section>
  </div>
</template>

<style scoped>
h3 { font-size: 14px; margin: 20px 0 8px; }
.box { padding: 10px 14px; margin-top: 12px; }
.entry { padding: 4px 0; border-bottom: 1px dashed var(--line); }
.entry:last-child { border: none; }
</style>
