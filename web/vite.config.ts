import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

const proxy = { '/api': 'http://127.0.0.1:18081' }
export default defineConfig({
  plugins:[vue()],
  server: { proxy, host:'127.0.0.1' },
  preview: { proxy, host:'127.0.0.1' },
})
