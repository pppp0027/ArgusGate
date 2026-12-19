const decimal = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 })
const cost = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 6 })

export function formatNumber(value: number) {
  return Number.isFinite(value) ? decimal.format(value) : '—'
}

export function formatCost(microunits: number) {
  return cost.format(microunits / 1_000_000)
}

export function formatTime(value?: string | null) {
  if (!value) return '—'
  return new Date(value).toLocaleString('zh-CN', { hour12: false })
}
