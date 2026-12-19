import { fileURLToPath, URL } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { loadEnv } from 'vite'
import { defineConfig } from 'vitest/config'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), ['MANAGEMENT_', 'CENTER_', 'GATEWAY_'])

  return {
    plugins: [vue()],
    resolve: { alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) } },
    server: {
      host: '127.0.0.1',
      proxy:
        mode === 'development'
          ? {
              '/actuator': env.MANAGEMENT_TARGET,
              '/api/v1': env.CENTER_TARGET,
              '/gateway': {
                target: env.GATEWAY_TARGET,
                rewrite: (path) => path.replace(/^\/gateway/, ''),
              },
            }
          : undefined,
    },
    test: { environment: 'jsdom', include: ['tests/**/*.test.ts'] },
  }
})
