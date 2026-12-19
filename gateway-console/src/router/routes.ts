import {
  DataAnalysis,
  Guide,
  Connection,
  Document,
  Promotion,
  Tickets,
  SetUp,
} from '@element-plus/icons-vue'
import type { RouteRecordRaw } from 'vue-router'

export const pages = [
  {
    path: '/',
    name: 'dashboard',
    component: () => import('@/views/dashboard/index.vue'),
    meta: { title: '总览', icon: DataAnalysis },
  },
  {
    path: '/routes',
    name: 'routes',
    component: () => import('@/views/routes/index.vue'),
    meta: { title: '路由', icon: Guide },
  },
  {
    path: '/instances',
    name: 'instances',
    component: () => import('@/views/instances/index.vue'),
    meta: { title: '实例', icon: Connection },
  },
  {
    path: '/snapshot',
    name: 'snapshot',
    component: () => import('@/views/snapshot/index.vue'),
    meta: { title: '配置快照', icon: Document },
  },
  {
    path: '/playground',
    name: 'playground',
    component: () => import('@/views/playground/index.vue'),
    meta: { title: '试验台', icon: Promotion },
  },
  {
    path: '/logs',
    name: 'logs',
    component: () => import('@/views/logs/index.vue'),
    meta: { title: '访问日志', icon: Tickets },
  },
  {
    path: '/center',
    name: 'center',
    component: () => import('@/views/center/index.vue'),
    meta: { title: '配置中心', icon: SetUp },
  },
] satisfies RouteRecordRaw[]
