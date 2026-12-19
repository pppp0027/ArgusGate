import { createRouter, createWebHistory } from 'vue-router'
import { pages } from './routes'

const router = createRouter({
  history: createWebHistory(),
  routes: [...pages, { path: '/:pathMatch(.*)*', redirect: '/' }],
})

router.afterEach((route, _from, failure) => {
  if (!failure) document.title = `${route.meta.title} | ArgusGate`
})

export default router
