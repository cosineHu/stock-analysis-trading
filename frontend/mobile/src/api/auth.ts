// 认证端点族（AuthController，COLA SingleResponse 信封已由 client.ts 解包）。
// spec Q2：Redis session cookie 共享——登录成功后端 Set-Cookie，移动端零新认证面。
import { apiGet, apiPost } from './client'

/** AuthController#me 投影（UserVO，不含密码哈希） */
export interface UserVO {
  id: number | null
  username: string
  nickname: string | null
  role: string
}

export const authApi = {
  /** {username,password} → COLA 形态 SingleResponse<UserVO>（200 置 session cookie） */
  login: (username: string, password: string) =>
    apiPost<UserVO>('/auth/login', { username, password }),
  /** 会话失效：后端 invalidate session 并清 cookie */
  logout: () => apiPost<null>('/auth/logout'),
  me: () => apiGet<UserVO>('/auth/me'),
}
