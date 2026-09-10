import { useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { Button, Form, Input, Toast } from 'antd-mobile'
import { authApi } from '../api/auth'
import { ApiError } from '../api/client'

// 登录页（票 01，无壳）：POST /api/auth/login（{username,password} COLA 形态，
// 成功 200 置 session cookie）→ 跳 /m/；失败展示 errMessage。
interface LoginFormValues {
  username: string
  password: string
}

export default function LoginPage() {
  const navigate = useNavigate()
  const [error, setError] = useState('')
  const [loading, setLoading] = useState(false)

  const onFinish = async (values: LoginFormValues) => {
    setLoading(true)
    setError('')
    try {
      await authApi.login(values.username.trim(), values.password)
      Toast.clear()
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
        <p className="mt-2 text-sm text-slate-500">移动端 · 请登录</p>
      </div>

      <Form
        layout="vertical"
        onFinish={onFinish}
        footer={
          <Button block color="primary" size="large" type="submit" loading={loading}>
            登录
          </Button>
        }
      >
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
          <Input placeholder="密码" type="password" autoComplete="current-password" />
        </Form.Item>
      </Form>

      {error && <p className="mt-3 text-center text-sm text-red-400">{error}</p>}
      <p className="mt-6 text-center text-xs text-slate-600">
        与桌面端共享后端 session cookie（spec Q2）；会话过期将自动回到本页
      </p>
    </div>
  )
}
