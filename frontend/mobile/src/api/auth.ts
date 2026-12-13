// 认证端点族（AuthController，COLA SingleResponse 信封已由 client.ts 解包）。
// spec Q2：Redis session cookie 共享——登录成功后端 Set-Cookie，Web 零新认证面。
// 原生壳（M10a 票03）：token 认证双通道——tokenLogin 走 /api/auth/token/login，
// 后续请求由 client.ts 自动附 Authorization: Bearer + 401 自动 refresh 重放。
import { apiGet, apiPost } from './client.ts'
import { getOrCreateDeviceId, markSessionChanged, parseDeviceName, parseTokenPair, setTokens } from './native.ts'

/** 先使旧任务失效；收尾再隔离认证期间产生的任务（失败也保守失效）。 */
async function cookieSessionChange<T>(operation: () => Promise<T>): Promise<T> {
  markSessionChanged()
  try {
    return await operation()
  } finally {
    // 必须在 request() 完成之后推进，否则认证响应会被自身 generation 检查拒绝。
    markSessionChanged()
  }
}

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
    cookieSessionChange(() => apiPost<UserVO>('/auth/login', { username, password })),
  /**
   * 原生环境 token 登录（票 01 冻结契约）：{username,password,device_id,device_name?} →
   * 200 {access_token, refresh_token, ...}；成功即落库（client.ts 后续自动附 Bearer）。
   * device_id = localStorage 持久随机 id（无 @capacitor/device 插件）；device_name = UA 摘要。
   */
  tokenLogin: async (username: string, password: string): Promise<void> => {
    const body = await apiPost<unknown>('/api/auth/token/login', {
      username,
      password,
      device_id: getOrCreateDeviceId(),
      device_name: parseDeviceName(typeof navigator !== 'undefined' ? navigator.userAgent : ''),
    })
    const pair = parseTokenPair(body)
    if (!pair) throw new Error('登录响应格式异常（缺少 access_token/refresh_token）')
    setTokens(pair.access_token, pair.refresh_token)
  },
  /** 会话失效：后端 invalidate session 并清 cookie（Web）；原生侧仅清本地 token 由 MePage 处理 */
  logout: () => cookieSessionChange(() => apiPost<null>('/auth/logout')),
  me: () => apiGet<UserVO>('/auth/me'),
  /** 注册新账号（registration-strategy=OPEN；成功后调用方自动登录） */
  register: (username: string, password: string, nickname?: string) =>
    cookieSessionChange(() => apiPost<UserVO>('/auth/register', {
      username,
      password,
      nickname: nickname ?? '',
      inviteCode: '',
    })),

  // ── M98 设备会话管理（原生壳；AuthTokenController）────────────────────
  // 后端 AuthTokenFlowTest 早已覆盖，但两端都没入口——用户看不到「我在哪些
  // 设备上登录着」，也踢不掉丢失的设备。这是原生壳的标配安全面。
  /** GET /api/auth/token/devices：已登录设备清单（Bearer）。 */
  devices: () => apiGet<AuthDevice[]>('/auth/token/devices'),
  /**
   * POST /api/auth/token/revoke：吊销单设备（传 device_id）或全部（空体）。
   * 吊销「本机」等于登出，调用方需自行清本地 token。
   */
  revokeDevice: (deviceId?: string) =>
    apiPost<Record<string, unknown>>('/auth/token/revoke',
      deviceId == null ? {} : { device_id: deviceId }),

  // ── M103 修改密码 ──────────────────────────────────────────────────
  // 后端 AuthTspController 早已实现（验旧密码 → BCrypt 换新 + 清 failed_attempts
  // 与 locked_until），桌面端也有入口，唯独移动端没有——手机丢了想改密码自救
  // 都没门路。snake_case 载荷（后端按 old_password/new_password 读）。
  /** POST /api/auth/change-password：{old_password,new_password} → {ok:true}。 */
  changePassword: (oldPassword: string, newPassword: string) =>
    apiPost<{ ok: boolean }>('/auth/change-password', {
      old_password: oldPassword,
      new_password: newPassword,
    }),
}

/** 设备视图（AuthDeviceVO，snake_case——后端 @JsonProperty 显式映射）。
 *  refresh 凭据 hash 与任何密钥材料不回显（§9.4）。 */
export interface AuthDevice {
  device_id: string
  device_name: string | null
  status: string
  last_seen_at: string | null
  created_at: string | null
}
