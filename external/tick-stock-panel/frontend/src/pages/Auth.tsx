/**
 * 访问认证页 — 处理「首次设密码」「登录」「注册新账号」三种状态。
 *
 * 根据后端 /api/auth/status 决定:
 *   - configured=false → 「设置访问密码」(首次)
 *   - configured=true → 「登录」；registration=OPEN/INVITE 时提供「注册新账号」切换
 *     （用户体系 v2；CLOSED 不渲染注册入口，INVITE 要求邀请码）
 *
 * 多用户语义（用户体系 v2）: 登录用户名留空 = 主账号（后端 tsp-bridge，兼容上游
 * 单密码形态）；填用户名则按多用户登录。注册成功即自动登录进面板。
 *
 * 安全:
 *   - 设密码接口后端限本机/内网; 公网用户设密码会被 403 拒绝, 页面据此提示。
 *   - 登录失败由后端限流(5次锁5分钟), 429 时前端显示等待提示。
 */
import { useEffect, useState, type FormEvent } from 'react'
import { useNavigate } from 'react-router-dom'
import { useMutation } from '@tanstack/react-query'
import { motion } from 'framer-motion'
import { Eye, EyeOff, Loader2, Lock, ShieldCheck, ShieldAlert, Sparkles, UserPlus, UserRound } from 'lucide-react'
import { api } from '@/lib/api'
import { Logo } from '@/components/Logo'
import { cn } from '@/lib/cn'

type Mode = 'login' | 'register'

export function Auth() {
  const navigate = useNavigate()
  const [mode, setMode] = useState<Mode>('login')
  const [username, setUsername] = useState('')
  const [nickname, setNickname] = useState('')
  const [inviteCode, setInviteCode] = useState('')
  const [password, setPassword] = useState('')
  const [confirmPassword, setConfirmPassword] = useState('')  // 注册/设密码确认用
  const [showPwd, setShowPwd] = useState(false)
  const [localError, setLocalError] = useState('')

  // 取认证状态(是否已设密码 + 注册策略)
  const [status, setStatus] = useState<{ configured: boolean; registration?: string } | null>(null)
  useEffect(() => {
    api.authStatus().then(s => {
      setStatus(s)
      // 已登录的话直接进面板(避免登录页死循环)
      if (s.authenticated) navigate('/', { replace: true })
    }).catch(() => setStatus({ configured: false }))
  }, [navigate])

  const isSetup = !status?.configured  // configured=false → 设密码模式
  const registration = status?.registration ?? 'OPEN'
  const registerAllowed = !isSetup && (registration === 'OPEN' || registration === 'INVITE')

  // 登录 / 设密码 / 注册 共用 mutation(按模式调不同接口)
  const submitMut = useMutation({
    mutationFn: async () => {
      if (isSetup) {
        return api.authSetup(password)
      }
      if (mode === 'register') {
        // 注册成功即自动登录（后端语义: 密码至少 8 位, 用户名 3-32 位字母数字下划线）
        await api.authRegister(username.trim(), password, nickname.trim(), inviteCode.trim())
      }
      return api.authLogin(password, mode === 'register' ? username.trim() : username.trim() || undefined)
    },
    onSuccess: () => {
      // 成功: 跳回原页面(或首页)
      const redirect = new URLSearchParams(window.location.search).get('redirect') || '/'
      navigate(redirect, { replace: true })
    },
    onError: (err: any) => {
      const msg = err?.message || (isSetup ? '设置失败' : mode === 'register' ? '注册失败' : '登录失败')
      // 失败必须显示: 401(密码错)/403(公网设密码被拒/注册关闭)/429(限流)/409(用户名占用) 都要提示
      setLocalError(msg)
    },
  })

  const handleSubmit = (e: FormEvent) => {
    e.preventDefault()
    setLocalError('')
    if (isSetup) {
      if (password.length < 6) { setLocalError('密码至少 6 位'); return }
      if (password !== confirmPassword) { setLocalError('两次密码不一致'); return }
    }
    if (mode === 'register') {
      if (!/^[a-zA-Z0-9_]{3,32}$/.test(username.trim())) { setLocalError('用户名须为 3-32 位字母数字下划线'); return }
      if (password.length < 8) { setLocalError('密码至少 8 位'); return }
      if (password !== confirmPassword) { setLocalError('两次密码不一致'); return }
      if (registration === 'INVITE' && !inviteCode.trim()) { setLocalError('请输入邀请码'); return }
    }
    submitMut.mutate()
  }

  if (!status) {
    return (
      <div className="flex min-h-screen items-center justify-center bg-base">
        <Loader2 className="h-6 w-6 animate-spin text-muted" />
      </div>
    )
  }

  return (
    <div className="relative flex min-h-screen items-center justify-center overflow-hidden bg-base px-4">
      {/* 背景辉光(与 Onboarding 风格一致) */}
      <div className="pointer-events-none absolute inset-0 bg-[radial-gradient(circle_at_30%_20%,rgba(139,92,246,0.15),transparent_40%),radial-gradient(circle_at_70%_80%,rgba(59,130,246,0.12),transparent_40%)]" />

      <motion.div
        initial={{ opacity: 0, y: 16 }}
        animate={{ opacity: 1, y: 0 }}
        transition={{ duration: 0.4, ease: [0.16, 1, 0.3, 1] }}
        className="relative w-full max-w-sm"
      >
        {/* Logo */}
        <div className="mb-6 flex flex-col items-center gap-2">
          <Logo className="h-10 w-10" />
          <h1 className="text-lg font-semibold text-foreground">Tick Stock Panel</h1>
        </div>

        <div className="rounded-card border border-border bg-surface/90 p-6 shadow-2xl backdrop-blur">
          {/* 标题区: 图标 + 文案随模式切换 */}
          <div className="mb-5 flex items-center gap-2.5">
            <div className={cn(
              'grid h-9 w-9 place-items-center rounded-lg',
              isSetup ? 'bg-accent/15 text-accent'
                : mode === 'register' ? 'bg-emerald-500/15 text-emerald-400'
                : 'bg-purple-500/15 text-purple-400',
            )}>
              {isSetup ? <ShieldCheck className="h-5 w-5" />
                : mode === 'register' ? <UserPlus className="h-5 w-5" />
                : <Lock className="h-5 w-5" />}
            </div>
            <div>
              <div className="text-sm font-medium text-foreground">
                {isSetup ? '设置访问密码' : mode === 'register' ? '注册新账号' : '登录访问'}
              </div>
              <div className="text-[11px] text-muted">
                {isSetup ? '首次使用, 请为面板设置访问密码'
                  : mode === 'register' ? '注册后自动登录（数据与你个人绑定）'
                  : '用户名留空 = 主账号；填用户名按多用户登录'}
              </div>
            </div>
          </div>

          <form onSubmit={handleSubmit} className="space-y-3">
            {/* 用户名(登录可选 / 注册必填; 设密码模式不显示) */}
            {!isSetup && (
              <div className="relative">
                <UserRound className="pointer-events-none absolute left-3 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted" />
                <input
                  type="text"
                  value={username}
                  onChange={e => setUsername(e.target.value)}
                  placeholder={mode === 'register' ? '用户名（3-32 位字母数字下划线）' : '用户名（可选，留空 = 主账号）'}
                  autoComplete="username"
                  className="h-10 w-full rounded-btn border border-border bg-base pl-9 pr-3 text-sm text-foreground outline-none transition-colors focus:border-accent/50"
                />
              </div>
            )}

            {/* 昵称 + 邀请码(仅注册; 邀请码 INVITE 策略才要求) */}
            {mode === 'register' && !isSetup && (
              <div className="grid grid-cols-2 gap-3">
                <input
                  type="text"
                  value={nickname}
                  onChange={e => setNickname(e.target.value)}
                  placeholder="昵称（可选）"
                  autoComplete="nickname"
                  className="h-10 w-full rounded-btn border border-border bg-base px-3 text-sm text-foreground outline-none transition-colors focus:border-accent/50"
                />
                {registration === 'INVITE' && (
                  <input
                    type="text"
                    value={inviteCode}
                    onChange={e => setInviteCode(e.target.value)}
                    placeholder="邀请码"
                    className="h-10 w-full rounded-btn border border-border bg-base px-3 text-sm text-foreground outline-none transition-colors focus:border-accent/50"
                  />
                )}
              </div>
            )}

            {/* 密码输入 */}
            <div className="relative">
              <input
                type={showPwd ? 'text' : 'password'}
                value={password}
                onChange={e => setPassword(e.target.value)}
                placeholder={isSetup ? '访问密码' : mode === 'register' ? '密码（至少 8 位）' : '访问密码'}
                autoFocus
                autoComplete={mode === 'register' ? 'new-password' : 'current-password'}
                className="h-10 w-full rounded-btn border border-border bg-base px-3 pr-9 text-sm text-foreground outline-none transition-colors focus:border-accent/50"
              />
              <button
                type="button"
                onClick={() => setShowPwd(s => !s)}
                className="absolute right-2 top-1/2 -translate-y-1/2 p-1 text-muted hover:text-foreground"
                tabIndex={-1}
              >
                {showPwd ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
              </button>
            </div>

            {/* 确认密码(设密码 / 注册模式) */}
            {(isSetup || mode === 'register') && (
              <input
                type={showPwd ? 'text' : 'password'}
                value={confirmPassword}
                onChange={e => setConfirmPassword(e.target.value)}
                placeholder="再次输入密码"
                autoComplete={mode === 'register' ? 'new-password' : 'off'}
                className="h-10 w-full rounded-btn border border-border bg-base px-3 text-sm text-foreground outline-none transition-colors focus:border-accent/50"
              />
            )}

            {/* 错误提示 */}
            {(localError || submitMut.error) && (
              <div className="flex items-start gap-1.5 rounded-btn bg-danger/10 px-3 py-2 text-[11px] text-danger">
                <ShieldAlert className="mt-px h-3.5 w-3.5 shrink-0" />
                <span>{localError}</span>
              </div>
            )}

            <button
              type="submit"
              disabled={submitMut.isPending || !password || (!isSetup && mode === 'register' && !username)}
              className="inline-flex h-10 w-full items-center justify-center gap-1.5 rounded-btn bg-accent text-sm font-medium text-white transition-colors hover:bg-accent/90 disabled:opacity-50"
            >
              {submitMut.isPending ? (
                <><Loader2 className="h-4 w-4 animate-spin" />处理中…</>
              ) : (
                <>{isSetup ? '设置并进入' : mode === 'register' ? '注册并登录' : '登录'}</>
              )}
            </button>
          </form>

          {/* 模式切换（仅已配置且注册开放时显示） */}
          {registerAllowed && (
            <button
              type="button"
              onClick={() => {
                setMode(mode === 'login' ? 'register' : 'login')
                setLocalError('')
                setConfirmPassword('')
              }}
              className="mt-3 w-full text-center text-[11px] text-accent underline-offset-2 hover:underline"
            >
              {mode === 'login' ? '没有账号？注册新账号' : '已有账号？返回登录'}
            </button>
          )}

          {/* 提示: 设密码模式告知本机限制 */}
          {isSetup && (
            <div className="mt-3 space-y-1.5 text-[10px] leading-relaxed text-muted/70">
              <p>
                首次设置请使用服务器本机的回环地址。Docker 或远程部署可在启动前设置 AUTH_PASSWORD。
              </p>
              <p>
                详细配置说明见{' '}
                <a
                  href="https://github.com/shy3130/tickflow-stock-panel/blob/main/docs/deploy-password.md"
                  target="_blank"
                  rel="noreferrer"
                  className="text-accent underline-offset-2 hover:underline"
                >
                  访问密码部署文档
                </a>
              </p>
            </div>
          )}
        </div>

        <div className="mt-4 flex items-center justify-center gap-1.5 text-[10px] text-muted/60">
          <Sparkles className="h-3 w-3" />
          自托管量化工作台 · 数据完全掌握在自己手里
        </div>
      </motion.div>
    </div>
  )
}
