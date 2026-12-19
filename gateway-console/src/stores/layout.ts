import { defineStore } from 'pinia'

export const useLayoutStore = defineStore('layout', {
  state: () => ({ collapsed: false }),
})
