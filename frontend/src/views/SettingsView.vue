<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useConnection } from '@/stores/connection'
import type { ModelRow } from '@/api/protocol'

interface Cfg { model: { primary: string; fallback: string[] }; permissions: { mode: string; modes: Record<string, string> }; [k: string]: unknown }
const conn = useConnection()
const cfg = ref<Cfg | null>(null)
const models = ref<ModelRow[]>([])
const persist = ref(false)
const msg = ref('')

async function load() {
  cfg.value = await conn.rpc<Cfg>('config.get')
  models.value = (await conn.rpc<{ models: ModelRow[] }>('models.list')).models
}
onMounted(load)

async function set(key: string, value: string) {
  msg.value = ''
  try {
    cfg.value = await conn.rpc<Cfg>('config.set', { key, value, persist: persist.value })
    msg.value = persist.value ? '已保存到 coloop.toml' : '已生效（仅本次运行）'
    models.value = (await conn.rpc<{ models: ModelRow[] }>('models.list')).models
  } catch (e) {
    msg.value = (e as Error).message
  }
}
</script>

<template>
  <div v-if="cfg" class="page">
    <h2>设置</h2>
    <div class="card box">
      <label>模型</label>
      <select :value="cfg.model.primary" @change="set('model.primary', ($event.target as HTMLSelectElement).value)">
        <option v-for="m in models" :key="m.spec" :value="m.spec">{{ m.spec }}{{ m.description ? ' — ' + m.description.slice(0, 40) : '' }}</option>
      </select>
      <label>权限模式</label>
      <select :value="cfg.permissions.mode" @change="set('permissions.mode', ($event.target as HTMLSelectElement).value)">
        <option v-for="(d, m) in cfg.permissions.modes" :key="m" :value="m">{{ m }} — {{ d }}</option>
      </select>
      <label class="row"><input v-model="persist" type="checkbox" /> 同时写入配置文件（下次启动仍生效）</label>
      <div v-if="msg" class="muted">{{ msg }}</div>
    </div>
    <h3>当前配置（只读，已脱敏）</h3>
    <pre class="card box">{{ JSON.stringify(cfg, null, 2) }}</pre>
  </div>
</template>

<style scoped>
.box { padding: 14px 18px; display: grid; gap: 8px; max-width: 640px; }
label { color: var(--muted); font-size: 12px; }
h3 { font-size: 14px; margin: 22px 0 8px; }
pre.box { max-width: none; }
</style>
