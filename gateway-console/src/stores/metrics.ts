import { ref } from 'vue'
import { defineStore } from 'pinia'
import { getMetrics } from '@/api/console'
import type { MetricsWindow } from '@/api/types'
import { resource } from './refresh'

export const useMetricsStore = defineStore('metrics', () => {
  const window = ref<MetricsWindow>('5m')
  const metrics = resource((signal) => getMetrics(window.value, signal))
  function select(next: MetricsWindow) {
    if (next === window.value) return
    window.value = next
    return metrics.load(true)
  }
  return { ...metrics, window, select }
})
