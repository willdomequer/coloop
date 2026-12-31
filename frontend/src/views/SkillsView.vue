<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useConnection } from '@/stores/connection'
import { renderMarkdown } from '@/api/markdown'

interface SkillRow { name: string; description: string; source: string; available: boolean; missingTools: string[]; path: string }
const conn = useConnection()
const skills = ref<SkillRow[]>([])
const errors = ref<string[]>([])
const view = ref<{ name: string; html: string; files: string[] } | null>(null)

onMounted(async () => {
  const r = await conn.rpc<{ skills: SkillRow[]; errors?: string[] }>('skills.list')
  skills.value = r.skills
  errors.value = r.errors ?? []
})
async function show(name: string) {
  const r = await conn.rpc<{ name: string; body: string; files: string[] }>('skills.view', { name })
  view.value = { name: r.name, html: renderMarkdown(r.body), files: r.files }
}
</script>

<template>
  <div class="page split">
    <div class="list">
      <h2>技能</h2>
      <button v-for="s in skills" :key="s.name" class="item ghost" :class="{ active: view?.name === s.name }" @click="show(s.name)">
        <div class="row"><strong>{{ s.name }}</strong><span class="tag">{{ s.source }}</span>
          <span v-if="!s.available" class="tag warn">缺少 {{ s.missingTools.join(', ') }}</span></div>
        <div class="muted">{{ s.description }}</div>
      </button>
      <p v-for="e in errors" :key="e" class="err">{{ e }}</p>
    </div>
    <div v-if="view" class="card detail">
      <div class="md" v-html="view.html" />
      <div v-if="view.files.length" class="muted">附带文件：{{ view.files.join('，') }}</div>
    </div>
  </div>
</template>

<style scoped>
.split { display: flex; gap: 20px; }
.list { width: 360px; flex: none; }
.item { display: block; width: 100%; text-align: left; padding: 8px 10px; color: var(--text); border-radius: 6px; }
.item.active { background: var(--bg-3); }
.detail { flex: 1; padding: 14px 20px; overflow: auto; }
.err { color: var(--err); font-size: 12px; }
</style>
