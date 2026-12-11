import React, { useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'
import { Modal, Tabs, Divider, Form, Input, Button, Checkbox } from 'antd'
import { Mail, Lock, User, Phone, Send, ArrowLeft } from 'lucide-react'
import { z } from 'zod'
import { useAuthModalStore, useAuthStore, useThemeStore } from '@/stores'
import {
  useForgotPassword,
  useGoogleLogin,
  useLogin,
  useRegister,
} from '@/hooks'
import {
  getGoogleClientId,
  loadGoogleIdentityServices,
} from '@/hooks/useGoogleLogin'
import { GoogleButton } from './GoogleButton'
import { BrandLogo } from '@/components/common/BrandLogo'
import { AUTH_EXPIRED_EVENT, type AuthExpiredDetail } from '@/utils/authEvents'

// ============================================================================
// Schema validation (giữ nguyên như các page login/register cũ)
// ============================================================================

const loginSchema = z.object({
  email: z.string().min(1, 'Vui lòng nhập email').email('Email không hợp lệ'),
  password: z
    .string()
    .min(1, 'Vui lòng nhập mật khẩu')
    .min(5, 'Mật khẩu phải có ít nhất 5 ký tự'),
})
type LoginFormValues = z.infer<typeof loginSchema>

const forgotSchema = z.object({
  email: z.string().min(1, 'Vui lòng nhập email').email('Email không hợp lệ'),
})
type ForgotFormValues = z.infer<typeof forgotSchema>

const phoneRegex = /^(0|\+84)(3|5|7|8|9|1[2|6|8|9])\d{8}$/

const registerSchema = z
  .object({
    fullName: z
      .string()
      .min(1, 'Vui lòng nhập họ tên')
      .min(2, 'Họ tên phải có ít nhất 2 ký tự')
      .max(100, 'Họ tên quá dài'),
    email: z.string().min(1, 'Vui lòng nhập email').email('Email không hợp lệ'),
    phone: z
      .string()
      .min(1, 'Vui lòng nhập số điện thoại')
      .regex(phoneRegex, 'Số điện thoại không hợp lệ (VD: 0912345678)'),
    password: z
      .string()
      .min(8, 'Mật khẩu phải có ít nhất 8 ký tự')
      .max(72, 'Mật khẩu quá dài'),
    confirmPassword: z.string().min(1, 'Vui lòng xác nhận mật khẩu'),
  })
  .refine((data) => data.password === data.confirmPassword, {
    message: 'Mật khẩu xác nhận không khớp',
    path: ['confirmPassword'],
  })
type RegisterFormValues = z.infer<typeof registerSchema>

// ============================================================================
// Component
// ============================================================================

export const AuthModal: React.FC = () => {
  const { open, mode, redirectTo, close, setMode } = useAuthModalStore()
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)

  // Tự động đóng modal nếu người dùng đã đăng nhập thành công (kể cả qua Google popup/One Tap)
  useEffect(() => {
    if (open && isAuthenticated) {
      close()
    }
  }, [open, isAuthenticated, close])
  const { mutate: googleLoginWithToken, isPending: isGooglePending } = useGoogleLogin({
    redirectTo: redirectTo ?? undefined,
  })
  const resolvedTheme = useThemeStore((s) => s.resolved)
  const googleBtnContainerRef = useRef<HTMLDivElement | null>(null)
  const googleLoginRef = useRef(googleLoginWithToken)
  googleLoginRef.current = googleLoginWithToken
  const [googleBtnReady, setGoogleBtnReady] = useState(false)
  const [googleBtnError, setGoogleBtnError] = useState(false)

  // Render nút Google Identity Services chính chủ trong modal:
  // mở popup chọn tài khoản Google trực tiếp bằng user-gesture, không bị One Tap cooldown hay kẹt "Đang chuyển hướng…"
  useEffect(() => {
    if (!open || mode === 'forgot' || isGooglePending) return
    let cancelled = false
    setGoogleBtnReady(false)
    setGoogleBtnError(false)

    loadGoogleIdentityServices()
      .then((gsi) => {
        if (cancelled || !googleBtnContainerRef.current) return
        const container = googleBtnContainerRef.current
        const fallbackWidth =
          typeof window !== 'undefined' ? Math.min(window.innerWidth - 96, 360) : 360
        const width = Math.max(220, Math.min(400, container.clientWidth || fallbackWidth))

        gsi.accounts.id.initialize({
          client_id: getGoogleClientId(),
          callback: (response) => {
            if (response.credential) {
              googleLoginRef.current(response.credential)
            }
          },
        })

        container.innerHTML = ''
        gsi.accounts.id.renderButton(container, {
          type: 'standard',
          theme: resolvedTheme === 'dark' ? 'filled_black' : 'outline',
          size: 'large',
          text: mode === 'register' ? 'signup_with' : 'signin_with',
          shape: 'rectangular',
          width,
          locale: 'vi',
        })
        setGoogleBtnReady(true)
      })
      .catch(() => {
        if (!cancelled) setGoogleBtnError(true)
      })

    return () => {
      cancelled = true
    }
  }, [open, mode, isGooglePending, resolvedTheme])

  // Form instances
  const [loginForm] = Form.useForm<LoginFormValues>()
  const [registerForm] = Form.useForm<RegisterFormValues>()
  const [forgotForm] = Form.useForm<ForgotFormValues>()
  const [remember, setRemember] = React.useState(true)

  // Lưu redirectTo vào sessionStorage để hook Google đọc lại khi cần
  useEffect(() => {
    if (open && redirectTo) {
      try {
        sessionStorage.setItem('elearning_google_redirect', redirectTo)
      } catch {
        /* ignore */
      }
    }
  }, [open, redirectTo])

  // Lắng nghe event từ axiosClient khi token hết hạn / refresh fail
  useEffect(() => {
    const handler = (e: Event) => {
      const detail = (e as CustomEvent<AuthExpiredDetail>).detail
      // Mở modal đăng nhập với redirect về trang hiện tại
      useAuthModalStore.getState().openLogin(detail.redirectTo)
    }
    window.addEventListener(AUTH_EXPIRED_EVENT, handler)
    return () => window.removeEventListener(AUTH_EXPIRED_EVENT, handler)
  }, [])

  // Reset forms khi đóng modal
  useEffect(() => {
    if (!open) {
      loginForm.resetFields()
      registerForm.resetFields()
      forgotForm.resetFields()
    }
  }, [open, loginForm, registerForm, forgotForm])

  const { mutate: loginMutate, isPending: isLoginPending } = useLogin({
    remember,
  })
  const { mutate: registerMutate, isPending: isRegisterPending } = useRegister()
  const { mutate: forgotMutate, isPending: isForgotPending } = useForgotPassword({
    navigateOnSuccess: false,
  })

  // ------------------------------------------------------------------
  // Submit handlers
  // ------------------------------------------------------------------
  const onLogin = async () => {
    try {
      const values = (await loginForm.validateFields()) as LoginFormValues
      const parsed = loginSchema.safeParse(values)
      if (!parsed.success) {
        toast.error(parsed.error.issues[0].message)
        return
      }
      // Truyền redirectTo qua __redirectTo để override default trong hook.
      loginMutate(
        { ...parsed.data, __redirectTo: redirectTo ?? '/' } as LoginFormValues & {
          __redirectTo?: string
        },
        {
          onSuccess: () => {
            // Sau khi login thành công, useLogin đã navigate tới redirectTo.
            close()
          },
        },
      )
    } catch {
      /* validateFields đã hiện lỗi */
    }
  }

  const onRegister = async () => {
    try {
      const values = (await registerForm.validateFields()) as RegisterFormValues
      const parsed = registerSchema.safeParse(values)
      if (!parsed.success) {
        toast.error(parsed.error.issues[0].message)
        return
      }
      registerMutate(
        { ...parsed.data, __redirectTo: redirectTo ?? '/' } as RegisterFormValues & {
          __redirectTo?: string
        },
        {
          onSuccess: () => {
            // Sau khi đăng ký, useRegister đã navigate về '/'
            close()
          },
        },
      )
    } catch {
      /* validateFields đã hiện lỗi */
    }
  }

  const onForgot = async () => {
    try {
      const values = (await forgotForm.validateFields()) as ForgotFormValues
      const parsed = forgotSchema.safeParse(values)
      if (!parsed.success) {
        toast.error(parsed.error.issues[0].message)
        return
      }
      forgotMutate(parsed.data, {
        // Gửi xong thì quay lại tab đăng nhập ngay trong modal
        onSuccess: () => setMode('login'),
      })
    } catch {
      /* validateFields đã hiện lỗi */
    }
  }

  const handleForgotPassword = () => setMode('forgot')

  // ------------------------------------------------------------------
  // Render
  // ------------------------------------------------------------------
  const isPending = isLoginPending || isRegisterPending || isForgotPending || isGooglePending

  return (
    <Modal
      open={open}
      onCancel={close}
      footer={null}
      width={460}
      centered
      destroyOnHidden
      maskClosable={!isPending}
      closable={!isPending}
      className="auth-modal"
      styles={{
        body: { padding: 0 },
      }}
    >
      <div className="flex flex-col bg-surface max-h-[90vh]">
        {/* ============================================================
            HEADER — Logo + Title
           ============================================================ */}
        <div className="px-6 sm:px-8 pt-7 pb-5 text-center border-b border-gray-100">
          <div className="flex justify-center mb-4">
            <BrandLogo size="md" withLink={false} />
          </div>
          <h2 className="text-base font-semibold text-gray-900">
            {mode === 'login'
              ? 'Đăng nhập tài khoản'
              : mode === 'register'
                ? 'Tạo tài khoản mới'
                : 'Quên mật khẩu?'}
          </h2>
          <p className="text-xs text-gray-500 mt-1">
            {mode === 'login'
              ? 'Chào mừng bạn quay lại'
              : mode === 'register'
                ? 'Bắt đầu hành trình N5 → N1'
                : 'Nhập email đã đăng ký, chúng tôi sẽ gửi liên kết để đặt lại mật khẩu an toàn.'}
          </p>
        </div>

        {/* ============================================================
            TAB SWITCH
           ============================================================ */}
        {mode !== 'forgot' && (
        <div className="px-6 sm:px-8 pt-4">
          <Tabs
            activeKey={mode}
            onChange={(key) => setMode(key as 'login' | 'register')}
            centered
            items={[
              {
                key: 'login',
                label: (
                  <span className="px-3 font-semibold text-sm">Đăng nhập</span>
                ),
              },
              {
                key: 'register',
                label: (
                  <span className="px-3 font-semibold text-sm">Đăng ký</span>
                ),
              },
            ]}
          />
        </div>
        )}

        <div
          className={`flex-1 overflow-y-auto px-6 sm:px-8 pb-6 ${mode === 'forgot' ? 'pt-5' : ''}`}
        >
            {/* ===== Nút Google sạch (không lộ email/tên), phủ lớp GSI vô hình để bấm mở thẳng popup Google ===== */}
            {mode !== 'forgot' && (
              <>
                {isGooglePending ? (
                  <div className="w-full h-11 rounded-md border border-suna bg-surface flex items-center justify-center gap-2.5 text-sm font-semibold text-sumi/80">
                    <span
                      className="inline-block w-4 h-4 border-2 border-suna border-t-ai rounded-full animate-spin"
                      aria-hidden="true"
                    />
                    <span>Đang xác thực với Google…</span>
                  </div>
                ) : googleBtnError ? (
                  <div className="w-full py-2.5 px-3 rounded-md border border-suna bg-kinari text-center text-xs text-nibi">
                    Không tải được nút đăng nhập Google. Vui lòng kiểm tra mạng hoặc đăng nhập bằng email bên dưới.
                  </div>
                ) : null}

                <div
                  className={
                    isGooglePending || googleBtnError
                      ? 'hidden'
                      : 'relative w-full h-11 rounded-md overflow-hidden group cursor-pointer'
                  }
                >
                  {/* Giao diện nút Google sạch bình thường (không lộ tên/email cá nhân) */}
                  <GoogleButton
                    onClick={() => {}}
                    disabled={!googleBtnReady}
                    label={
                      mode === 'login'
                        ? 'Đăng nhập với Google'
                        : 'Đăng ký với Google'
                    }
                    className="pointer-events-none group-hover:bg-gray-50 group-hover:border-gray-400 group-hover:shadow"
                  />

                  {/* Lớp nút GSI chính chủ phủ lên trên (trong suốt hoàn toàn) để nhận click thật từ người dùng */}
                  <div
                    ref={googleBtnContainerRef}
                    aria-label={
                      mode === 'login'
                        ? 'Đăng nhập với Google'
                        : 'Đăng ký với Google'
                    }
                    className="absolute inset-0 z-10 flex items-center justify-center opacity-[0.01] cursor-pointer [&>div]:w-full [&_iframe]:!w-full [&_iframe]:!h-11"
                  />
                </div>

                <Divider plain className="!my-4 !text-xs text-gray-400">
                  hoặc {mode === 'login' ? 'đăng nhập' : 'tạo tài khoản'} bằng
                  email
                </Divider>
              </>
            )}

            {/* ============= FORGOT FORM ============= */}
            {mode === 'forgot' && (
              <Form
                form={forgotForm}
                layout="vertical"
                onFinish={onForgot}
                disabled={isForgotPending}
                initialValues={{ email: '' }}
              >
                <Form.Item
                  label="Email đã đăng ký"
                  name="email"
                  rules={[
                    { required: true, message: 'Vui lòng nhập email' },
                    { type: 'email', message: 'Email không hợp lệ' },
                  ]}
                >
                  <Input
                    prefix={<Mail className="w-4 h-4 text-gray-400" />}
                    placeholder="your-email@example.com"
                    autoComplete="email"
                    size="large"
                  />
                </Form.Item>

                <Form.Item className="!mb-0">
                  <Button
                    type="primary"
                    size="large"
                    htmlType="submit"
                    block
                    loading={isForgotPending}
                    icon={<Send className="w-4 h-4" />}
                    className="!font-semibold"
                  >
                    Gửi link đặt lại
                  </Button>
                </Form.Item>

                <p className="text-sm text-gray-600 mt-4 flex items-center justify-center gap-1.5">
                  <ArrowLeft className="w-3.5 h-3.5" />
                  Nhớ mật khẩu rồi?{' '}
                  <button
                    type="button"
                    onClick={() => setMode('login')}
                    className="text-indigo-600 hover:text-indigo-700 font-medium"
                  >
                    Đăng nhập ngay
                  </button>
                </p>
              </Form>
            )}

            {/* ============= LOGIN FORM ============= */}
            {mode === 'login' && (
              <Form
                form={loginForm}
                layout="vertical"
                onFinish={onLogin}
                disabled={isLoginPending}
                initialValues={{ email: '', password: '' }}
              >
                <Form.Item
                  name="email"
                  rules={[
                    { required: true, message: 'Vui lòng nhập email' },
                    { type: 'email', message: 'Email không hợp lệ' },
                  ]}
                >
                  <Input
                    prefix={<Mail className="w-4 h-4 text-gray-400" />}
                    placeholder="Email"
                    autoComplete="email"
                    size="large"
                  />
                </Form.Item>

                <Form.Item
                  name="password"
                  rules={[
                    { required: true, message: 'Vui lòng nhập mật khẩu' },
                    { min: 5, message: 'Mật khẩu phải có ít nhất 5 ký tự' },
                  ]}
                >
                  <Input.Password
                    prefix={<Lock className="w-4 h-4 text-gray-400" />}
                    placeholder="Mật khẩu"
                    autoComplete="current-password"
                    size="large"
                  />
                </Form.Item>

                <div className="flex items-center justify-between mb-5 -mt-1">
                  <Checkbox
                    checked={remember}
                    onChange={(e) => setRemember(e.target.checked)}
                  >
                    <span className="text-sm text-gray-600">Nhớ mật khẩu</span>
                  </Checkbox>
                  <button
                    type="button"
                    onClick={handleForgotPassword}
                    className="text-sm text-indigo-600 hover:text-indigo-700 font-medium"
                  >
                    Quên mật khẩu?
                  </button>
                </div>

                <Form.Item className="!mb-0">
                  <Button
                    type="primary"
                    size="large"
                    htmlType="submit"
                    block
                    loading={isLoginPending}
                  >
                    Đăng nhập
                  </Button>
                </Form.Item>

                <p className="text-center text-sm text-gray-600 mt-4">
                  Chưa có tài khoản?{' '}
                  <button
                    type="button"
                    onClick={() => setMode('register')}
                    className="text-indigo-600 hover:text-indigo-700 font-medium"
                  >
                    Đăng ký ngay
                  </button>
                </p>
              </Form>
            )}

            {/* ============= REGISTER FORM ============= */}
            {mode === 'register' && (
              <Form
                form={registerForm}
                layout="vertical"
                onFinish={onRegister}
                disabled={isRegisterPending}
                initialValues={{
                  fullName: '',
                  email: '',
                  phone: '',
                  password: '',
                  confirmPassword: '',
                }}
              >
                <Form.Item
                  name="fullName"
                  rules={[
                    { required: true, message: 'Vui lòng nhập họ tên' },
                    { min: 2, message: 'Họ tên phải có ít nhất 2 ký tự' },
                  ]}
                >
                  <Input
                    prefix={<User className="w-4 h-4 text-gray-400" />}
                    placeholder="Họ và tên"
                    autoComplete="name"
                    size="large"
                  />
                </Form.Item>

                <Form.Item
                  name="email"
                  rules={[
                    { required: true, message: 'Vui lòng nhập email' },
                    { type: 'email', message: 'Email không hợp lệ' },
                  ]}
                >
                  <Input
                    prefix={<Mail className="w-4 h-4 text-gray-400" />}
                    placeholder="Email"
                    autoComplete="email"
                    size="large"
                  />
                </Form.Item>

                <Form.Item
                  name="phone"
                  rules={[
                    { required: true, message: 'Vui lòng nhập số điện thoại' },
                    {
                      pattern: phoneRegex,
                      message: 'Số điện thoại không hợp lệ (VD: 0912345678)',
                    },
                  ]}
                >
                  <Input
                    prefix={<Phone className="w-4 h-4 text-gray-400" />}
                    placeholder="Số điện thoại"
                    autoComplete="tel"
                    size="large"
                  />
                </Form.Item>

                <Form.Item
                  name="password"
                  extra={
                    <span className="text-xs text-gray-400">
                      Tối thiểu 8 ký tự
                    </span>
                  }
                  rules={[
                    { required: true, message: 'Vui lòng nhập mật khẩu' },
                    { min: 8, message: 'Mật khẩu phải có ít nhất 8 ký tự' },
                  ]}
                >
                  <Input.Password
                    prefix={<Lock className="w-4 h-4 text-gray-400" />}
                    placeholder="Mật khẩu"
                    autoComplete="new-password"
                    size="large"
                  />
                </Form.Item>

                <Form.Item
                  name="confirmPassword"
                  dependencies={['password']}
                  rules={[
                    { required: true, message: 'Vui lòng xác nhận mật khẩu' },
                    ({ getFieldValue }) => ({
                      validator(_, value) {
                        if (!value || getFieldValue('password') === value) {
                          return Promise.resolve()
                        }
                        return Promise.reject(
                          new Error('Mật khẩu xác nhận không khớp'),
                        )
                      },
                    }),
                  ]}
                >
                  <Input.Password
                    prefix={<Lock className="w-4 h-4 text-gray-400" />}
                    placeholder="Xác nhận mật khẩu"
                    autoComplete="new-password"
                    size="large"
                  />
                </Form.Item>

                <Form.Item className="!mb-0">
                  <Button
                    type="primary"
                    size="large"
                    htmlType="submit"
                    block
                    loading={isRegisterPending}
                  >
                    Tạo tài khoản
                  </Button>
                </Form.Item>

                <p className="text-center text-sm text-gray-600 mt-4">
                  Đã có tài khoản?{' '}
                  <button
                    type="button"
                    onClick={() => setMode('login')}
                    className="text-indigo-600 hover:text-indigo-700 font-medium"
                  >
                    Đăng nhập
                  </button>
                </p>
              </Form>
            )}
          </div>
      </div>
    </Modal>
  )
}
