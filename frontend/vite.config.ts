import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

const gateway = process.env.COLOOP_GATEWAY ?? 'http://127.0.0.1:18790'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
      // 品牌图片的唯一来源是仓库根目录的 docs/img（README 也引用它）
      '@img': fileURLToPath(new URL('../docs/img', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    fs: { allow: ['..'] }, // 允许 dev server 读取 frontend/ 之外的 docs/img
    proxy: {
      '/api': gateway,
      '/ws': { target: gateway.replace(/^http/, 'ws'), ws: true },
    },
  },
  build: {
    outDir: fileURLToPath(new URL('../backend/src/main/resources/static', import.meta.url)),
    emptyOutDir: true,
  },
  test: { environment: 'jsdom', globals: true, include: ['tests/**/*.test.ts'] },
})
