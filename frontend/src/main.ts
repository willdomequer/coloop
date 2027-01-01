import { createApp } from 'vue'
import { createPinia } from 'pinia'
import App from './App.vue'
import { router } from './router'
import './styles/tokens.css'
import faviconUrl from '@img/coloop-favicon.svg'

// 站点图标来自 docs/img（构建时由 Vite 打包为带 hash 的资源）
document.querySelector<HTMLLinkElement>('#favicon')?.setAttribute('href', faviconUrl)

createApp(App).use(createPinia()).use(router).mount('#app')
