import axios from 'axios'

export const client = axios.create({ baseURL: '/actuator', timeout: 4500 })

export function errorMessage(error: unknown) {
  if (axios.isAxiosError(error)) {
    if (error.code === 'ECONNABORTED') return '请求超时，请稍后重试'
    switch (error.response?.status) {
      case 401:
        return '需要身份认证（401），请检查访问凭据'
      case 403:
        return '访问被拒绝（403），请检查管理面权限'
      case 503:
        return '网关暂时不可用（503），请稍后重试'
      case undefined:
      case 500:
      case 502:
      case 504:
        return '无法连接网关管理面，请检查网关与代理地址'
      default:
        return '管理面请求失败（' + error.response?.status + '）'
    }
  }
  return '无法读取管理面数据，请检查接口响应'
}
