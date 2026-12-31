import { createRouter, createWebHistory } from 'vue-router'
import ChatView from '@/views/ChatView.vue'
import { takeToken } from '@/api/ws'

// 必须在 createWebHistory() 读取 location 之前执行，否则重定向会带上 #token=…。
takeToken()

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', redirect: '/chat' },
    { path: '/chat/:key?', name: 'chat', component: ChatView },
    { path: '/sessions', component: () => import('@/views/SessionsView.vue') },
    { path: '/memory', component: () => import('@/views/MemoryView.vue') },
    { path: '/skills', component: () => import('@/views/SkillsView.vue') },
    { path: '/cron', component: () => import('@/views/CronView.vue') },
    { path: '/settings', component: () => import('@/views/SettingsView.vue') },
    { path: '/:pathMatch(.*)*', redirect: '/chat' },
  ],
})
