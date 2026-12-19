import { defineStore } from 'pinia'
import { ref } from 'vue'
import { getInstances } from '@/api/console'
import { resource } from './refresh'

export const useInstancesStore = defineStore('instances', () => {
  const page = ref(1)
  const directory = resource(async (signal) => {
    const result = await getInstances(page.value, signal)
    if (!signal.aborted && page.value > 1 && !result.services.length) {
      page.value = 1
      return getInstances(1, signal)
    }
    return result
  })
  function select(next: number) {
    page.value = next
    return directory.load(true)
  }
  return { ...directory, page, select }
})
