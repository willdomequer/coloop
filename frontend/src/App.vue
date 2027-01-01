<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useConnection } from '@/stores/connection'
import StatusBar from '@/components/StatusBar.vue'
import iconUrl from '@img/coloop-icon.svg'
import logoUrl from '@img/coloop-logo-reversed.svg' // 控制台是深色主题：用反白主标

const conn = useConnection()
const tokenInput = ref('')
onMounted(() => conn.start())

const nav = [
  { to: '/chat', label: '对话', icon: '💬' },
  { to: '/sessions', label: '会话', icon: '🗂' },
  { to: '/memory', label: '记忆', icon: '🧠' },
  { to: '/skills', label: '技能', icon: '🧩' },
  { to: '/cron', label: '定时', icon: '⏰' },
  { to: '/settings', label: '设置', icon: '⚙' },
]
</script>

<template>
  <div class="shell">
    <nav class="rail">
      <img class="logo" :src="iconUrl" alt="Coloop" title="Coloop" />
      <RouterLink v-for="n in nav" :key="n.to" :to="n.to" class="nav" active-class="active" :title="n.label">
        <span class="icon">{{ n.icon }}</span><span class="label">{{ n.label }}</span>
      </RouterLink>
    </nav>
    <main class="main">
      <div v-if="conn.status === 'unauthorized'" class="gate card">
        <img class="brand" :src="logoUrl" alt="coloop" />
        <h3>连接 Coloop Gateway</h3>
        <p class="muted">{{ conn.detail || 'token 无效' }}</p>
        <p class="muted">在终端运行 <code>coloop dashboard</code> 获取带 token 的链接，或粘贴 token：</p>
        <form class="row" @submit.prevent="conn.saveToken(tokenInput.trim())">
          <input v-model="tokenInput" type="password" placeholder="gateway token" style="flex: 1" />
          <button class="primary" :disabled="!tokenInput.trim()">连接</button>
        </form>
      </div>
      <RouterView v-else />
      <StatusBar />
    </main>
  </div>
</template>

<style scoped>
.shell { display: flex; height: 100%; }
.rail { width: 76px; background: var(--bg-2); border-right: 1px solid var(--line); display: flex; flex-direction: column; align-items: center; padding: 10px 0; gap: 4px; }
.logo { width: 40px; height: 40px; margin-bottom: 10px; }
.nav { display: flex; flex-direction: column; align-items: center; width: 62px; padding: 6px 0; border-radius: 8px; color: var(--muted); font-size: 12px; }
.nav .icon { font-size: 18px; filter: grayscale(.6); }
.nav:hover { color: var(--text); background: var(--bg-3); }
.nav.active { color: var(--accent); background: var(--bg-3); }
.nav.active .icon { filter: none; }
.main { flex: 1; display: flex; flex-direction: column; min-width: 0; }
.main > :first-child { flex: 1; min-height: 0; }
.gate { max-width: 520px; margin: 80px auto; padding: 24px; flex: none !important; }
.gate h3 { margin-top: 0; }
.brand { display: block; height: 56px; margin: 0 0 16px; }
</style>
