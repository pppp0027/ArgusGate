import { computed } from 'vue'
import { defineStore } from 'pinia'
import { getHealth } from '@/api/console'
import { resource } from './refresh'

export const useHealthStore = defineStore('health', () => {
  const health = resource(getHealth)
  const details = computed(() => health.data.value?.components?.argusgateReadiness?.details)
  return { ...health, details }
})
