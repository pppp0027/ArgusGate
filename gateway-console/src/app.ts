import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { ElConfigProvider, ElIcon, ElLoading } from 'element-plus'
import App from './App.vue'
import router from './router'

export function createConsole() {
  return createApp(App)
    .use(createPinia())
    .use(router)
    .use(ElConfigProvider)
    .use(ElIcon)
    .use(ElLoading)
}
