import axios from 'axios'
import type { Preview, Configuration } from '@/utils/configDiff'

export interface Session {
  actor: string
  expiresAt: string
  remainingSeconds: number
}
export interface Version {
  versionId: string
  versionNumber: number
  contentSha256: string
  routeCount: number
  keyCount: number
  changeReason: string
  createdBy: string
  createdAt: string
  sourceVersionId: string | null
}
export interface Task {
  taskId: string
  stateRevision: number
  attemptCount: number
  status: string
  lastErrorCode: string | null
}
export interface Publication {
  desiredVersion: Version | null
  confirmedVersion: Version | null
  stateRevision: number
  task: Task | null
  activeTask: Task | null
  blockingTask: Task | null
  blockingReason: string | null
  updatedAt: string
  updatedBy: string
}
export interface Audit {
  eventId: string
  occurredAt: string
  actor: string
  action: string
  versionId: string | null
  sourceVersionId: string | null
  result: string
  requestId: string
  detailCode: string | null
}
export interface Page<T> {
  items: T[]
  page: number
  size: number
  total: number
}
export interface Draft {
  configuration: Configuration
  changeReason: string
}
export type ValidationDraft = Pick<Draft, 'configuration'> & { changeReason?: string }
interface Accepted {
  versionNumber: number
  stateRevision: number
  unchanged: boolean
  task: Task | null
}

const client = axios.create({
  baseURL: '/api/v1',
  timeout: 40000,
  headers: { 'X-ArgusGate-Console': '1' },
})
const sessionPath = '/console/session'
const versions = '/config-versions'

export function onExpired(expire: () => void) {
  const id = client.interceptors.response.use(undefined, (error) => {
    if (error.response?.status === 401 && error.config.url !== sessionPath) expire()
    return Promise.reject(error)
  })
  return () => client.interceptors.response.eject(id)
}

export const center = {
  async session() {
    return (await client.get<Session>(sessionPath)).data
  },
  async login(token: string) {
    return (
      await client.post<Session>(sessionPath, null, {
        headers: { Authorization: 'Bearer ' + token },
      })
    ).data
  },
  async logout() {
    await client.delete(sessionPath)
  },
  async publication(signal?: AbortSignal) {
    return (await client.get<Publication>('/publication', { signal })).data
  },
  async versions(page: number, signal: AbortSignal, size = 10) {
    return (await client.get<Page<Version>>(versions, { params: { page, size }, signal })).data
  },
  async audit(page: number, action: string, versionId: string, signal: AbortSignal) {
    const params = {
      page,
      size: 15,
      action: action || undefined,
      versionId: versionId || undefined,
    }
    return (await client.get<Page<Audit>>('/audit-events', { params, signal })).data
  },
  async preview(id: string, compareTo?: string) {
    return (await client.get<Preview>(versions + '/' + id + '/preview', { params: { compareTo } }))
      .data
  },
  async validateDraft(draft: ValidationDraft, base?: string, compareTo?: string) {
    return (
      await client.post<Preview>(versions + '/validate', draft, {
        headers: { 'X-Base-Version': base },
        params: { compareTo },
      })
    ).data
  },
  async save(draft: Draft, key: string, base?: string) {
    return (
      await client.post<Version>(versions, draft, {
        headers: { 'X-Base-Version': base, 'Idempotency-Key': key },
      })
    ).data
  },
  async release(
    action: 'publish' | 'rollback',
    id: string,
    expectedRevision: number,
    changeReason: string,
    key: string,
  ) {
    return (
      await client.post<Accepted>(
        versions + '/' + id + '/' + action,
        { expectedRevision, changeReason },
        { headers: { 'Idempotency-Key': key } },
      )
    ).data
  },
}

export function centerError(error: unknown) {
  if (!axios.isAxiosError(error)) return '无法读取配置中心响应，请检查代理地址'
  const data = error.response?.data
  switch (error.response?.status) {
    case 400:
      return '请检查字段 ' + (data?.field ?? '$') + ' 的格式、必填项和引用'
    case 401:
      return '管理令牌无效，请重新输入'
    case 403:
      return '访问被拒绝，请检查控制台代理和请求头'
    case 404:
      return '版本不存在，请刷新版本列表'
    case 409:
      return data?.code === 'REVISION_CONFLICT'
        ? '修订号已过期（409），请刷新后重新核对差异并确认'
        : '请求冲突（409），请刷新并核对发布状态与审计记录'
    case 413:
      return '配置过大，请将 JSON 缩减至 1 MB 以内'
    case 429:
      return '登录失败次数过多，请在 ' + (error.response.headers['retry-after'] || 60) + ' 秒后重试'
    case 503:
      return '配置中心暂时不可用（503），请检查 PostgreSQL 等依赖，恢复后重试'
    default:
      return '配置中心请求失败，请检查连接和代理，核对审计后重试'
  }
}

export function errorStatus(error: unknown) {
  return axios.isAxiosError(error) ? error.response?.status : undefined
}

export function errorCode(error: unknown) {
  return axios.isAxiosError(error) ? String(error.response?.data?.code ?? '') : ''
}

export function errorField(error: unknown) {
  return axios.isAxiosError(error) ? String(error.response?.data?.field ?? '') : ''
}

export function newIdempotencyKey() {
  return typeof crypto.randomUUID === 'function'
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2)}`
}
