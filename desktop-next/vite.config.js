import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  base: './',
  server: { port: 5317, strictPort: true },
  build: {
    // 本机沙箱里批量删除 dist 会被拦，构建时直接覆盖文件即可
    emptyOutDir: false,
  },
})
