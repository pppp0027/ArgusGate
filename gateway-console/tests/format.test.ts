import { expect, it } from 'vitest'
import { formatNumber, formatCost } from '@/utils/format'

it('格式化指标并保留成本微单位精度', () => {
  expect(formatNumber(1234.567)).toBe('1,234.57')
  expect(formatNumber(0)).toBe('0')
  expect(formatNumber(NaN)).toBe('—')
  expect(formatCost(1200001)).toBe('1.200001')
})
