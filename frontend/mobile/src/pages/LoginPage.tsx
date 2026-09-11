import { useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { Button, Form, Input, Toast } from 'antd-mobile'
import { authApi } from '../api/auth'
import { scheduleDeviceRegistration } from '../api/jpush'
import { ApiError } from '../api/client'
import { getApiBase, isNative, isValidApiBase, setApiBase } from '../api/native'

// 登录页（票 01，无壳）：Web POST /api/auth/login（{username,password} COLA 形态，
// 成功 200 置 session cookie）→ 跳 /m/；失败展示 errMessage。
// 原生壳分支（M10a 票03）：额外显示「API 地址」输入（localStorage 持久化，默认空 →
// 启动引导输入），登录走 token 模式 POST /api/auth/token/login（device_id 持久随机 id、
// device_name UA 摘要），token 由 authApi.tokenLogin 落库、client.ts 后续自动附 Bearer。
interface LoginFormValues {
  username: string
  password: string
  nickname?: string
  apiBase?: string
}

export default function LoginPage() {
  const navigate = useNavigate()
  const native = isNative()
  const [mode, setMode] = useState<'login' | 'register'>('login')
  const [error, setError] = useState('')
  const [loading, setLoading] = useState(false)

  const onFinish = async (values: LoginFormValues) => {
    setLoading(true)
    setError('')
    try {
      if (native) {
        const base = values.apiBase ?? ''
        if (!isValidApiBase(base) || base.trim() === '') {
          throw new ApiError('请填写正确的后端地址（如 http://192.168.1.10:8080）')
        }
        setApiBase(base) // 先落库：request() 由 getApiBase() 取绝对地址
      }
      const username = values.username.trim()
      const password = values.password
      if (mode === 'register') {
        // M10b：注册成功即自动登录（native=token / web=cookie session）
        await authApi.register(username, password, values.nickname)
        Toast.clear()
        Toast.show({ content: '注册成功，已自动登录', position: 'top' })
      }
      if (native) {
        await authApi.tokenLogin(username, password)
      } else {
        await authApi.login(username, password)
      }
      Toast.clear()
      if (native) {
        // M10b：登录成功后再调度一轮极光设备注册（rid 可能仍在异步注册，10s/60s 兜底重试）
        scheduleDeviceRegistration()
      }
      navigate('/', { replace: true })
    } catch (e) {
      const msg = e instanceof ApiError ? e.message : '登录失败，请稍后重试'
      setError(msg)
      Toast.show({ content: msg, position: 'top' })
    } finally {
      setLoading(false)
    }
  }

  return (
    <div className="flex min-h-full flex-col justify-center px-6 py-10">
      <div className="mb-8 text-center">
        <h1 className="text-xl font-semibold text-slate-100">量化工作台</h1>
        <p className="mt-2 text-sm text-slate-500">移动端 · {mode === 'login' ? '请登录' : '注册新账号'}</p>
      </div>

      <Form
        layout="vertical"
        onFinish={onFinish}
        footer={
          <Button block color="primary" size="large" type="submit" loading={loading}>
            {mode === 'login' ? '登录' : '注册并登录'}
          </Button>
        }
      >
        {native && (
          <Form.Item
            label="后端 API 地址"
            name="apiBase"
            initialValue={getApiBase()}
            rules={[
              {
                required: true,
                validator: (_, v: string) =>
                  isValidApiBase(v) && v.trim() !== ''
                    ? Promise.resolve()
                    : Promise.reject(new Error('须为 http(s):// 完整地址（如 http://192.168.1.10:8080）')),
              },
            ]}
          >
            <Input placeholder="http://192.168.1.10:8080" clearable inputMode="url" />
          </Form.Item>
        )}
        <Form.Item
          label="用户名"
          name="username"
          rules={[{ required: true, message: '请输入用户名' }]}
        >
          <Input placeholder="用户名" clearable autoComplete="username" />
        </Form.Item>
        <Form.Item
          label="密码"
          name="password"
          rules={[{ required: true, message: '请输入密码' }]}
        >
          <Input
            placeholder="密码"
            type="password"
            autoComplete={mode === 'login' ? 'current-password' : 'new-password'}
          />
        </Form.Item>
        {mode === 'register' && (
          <Form.Item label="昵称（可选）" name="nickname">
            <Input placeholder="昵称（可选）" maxLength={20} clearable />
          </Form.Item>
        )}
      </Form>

      {error && <p className="mt-3 text-center text-sm text-red-400">{error}</p>}
      <div className="mt-2 text-center">
        <button
          className="text-sm text-slate-400 hover:text-slate-200"
          onClick={() => {
            setMode(mode === 'login' ? 'register' : 'login')
            setError('')
          }}
        >
          {mode === 'login' ? '没有账号？注册新账号' : '已有账号？去登录'}
        </button>
      </div>
      <p className="mt-6 text-center text-xs text-slate-600">
        {native
          ? '原生壳 · token 认证：登录后自动刷新，后端地址保存在本机设置'
          : '与桌面端共享后端 session cookie（spec Q2）；会话过期将自动回到本页'}
      </p>
    </div>
  )
}
