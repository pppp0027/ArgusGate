import { defineStore } from 'pinia'
import { getSnapshot } from '@/api/console'
import { resource } from './refresh'

export const useSnapshotStore = defineStore('snapshot', () => resource(getSnapshot))
