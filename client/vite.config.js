import { fileURLToPath } from 'node:url'
import { defineConfig, loadEnv, searchForWorkspaceRoot } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, '..', '')
  const backend = env.VITE_DEV_PROXY_TARGET || 'http://localhost:9090'
  return {
    envDir: '..',
    plugins: [vue()],
    server: {
      fs: {
        allow: [
          searchForWorkspaceRoot(fileURLToPath(new URL('.', import.meta.url))),
          fileURLToPath(new URL('../extension/lib/sseParser.js', import.meta.url)),
        ],
      },
      proxy: Object.fromEntries(
        ['/user', '/media', '/analysis', '/admin', '/health'].map((path) => [
          path,
          { target: backend, changeOrigin: true },
        ]),
      ),
    },
  }
})
