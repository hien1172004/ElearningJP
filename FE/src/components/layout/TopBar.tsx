import React from 'react'
import { Link } from 'react-router-dom'
import {
  Menu,
  X,
  LogIn,
  LogOut,
  User as UserIcon,
  UserPlus,
  PanelLeftClose,
  PanelLeftOpen,
  Crown,
} from 'lucide-react'
import { ConfigProvider, Tooltip } from 'antd'
import {
  useAuthStore,
  useAuthModalStore,
  useSidebarStore,
  useSubscriptionStore,
} from '@/stores'
import { useLogout } from '@/hooks'
import { NotificationBell } from '@/components/notification'
import { ThemeToggle } from '@/components/theme'
import { TokenBalanceWidget } from '@/components/subscription'
import { BrandLogo } from '@/components/common/BrandLogo'
import { cn } from '@/utils/cn'

/**
 * Header ngang, dùng cho cả desktop và mobile.
 *
 * - Logo (bên trái) -> /
 * - Nút toggle / hamburger để mở sidebar (bên trái, cạnh logo)
 * - Bên phải: tài khoản + đăng xuất (hoặc đăng nhập / đăng ký)
 *
 * Phần điều hướng chính (Trang chủ, Tra từ điển, Khóa học, Quản lý)
 * đã được chuyển vào Sidebar — Header không chứa nav.
 *
 * Sidebar bắt đầu từ dưới header này (top: var(--topbar-h) = 56px, khai báo ở index.css).
 */

/**
 * Header là `position: fixed`, còn popup antd (Tooltip/Popover) mặc định gắn vào `body` dạng `absolute`
 * → khi cuộn trang, popup trôi theo trang và tách khỏi nút. Gắn popup vào phần tử cha của nút
 * (nằm trong header) để popup đứng yên cùng header.
 */
const getHeaderPopupContainer = (trigger?: HTMLElement) => trigger?.parentElement ?? document.body

export const TopBar: React.FC = () => {
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const user = useAuthStore((s) => s.user)
  const { mutate: logout } = useLogout()
  const openLogin = useAuthModalStore((s) => s.openLogin)
  const openRegister = useAuthModalStore((s) => s.openRegister)
  const isPro = useSubscriptionStore((s) => s.isPro) || Boolean(user?.isPro)

  const collapsed = useSidebarStore((s) => s.collapsed)
  const toggle = useSidebarStore((s) => s.toggle)
  const mobileOpen = useSidebarStore((s) => s.mobileOpen)
  const setMobileOpen = useSidebarStore((s) => s.setMobileOpen)
  const closeMobile = useSidebarStore((s) => s.closeMobile)

  return (
    <header className="fixed top-0 inset-x-0 z-50 bg-surface/90 backdrop-blur-md border-b border-gray-200/80 h-(--topbar-h)">
      <ConfigProvider getPopupContainer={getHeaderPopupContainer}>
      <div className="h-(--topbar-h) flex items-center justify-between gap-2 pl-0 pr-2 sm:pr-4 lg:pr-5">
        {/* Trái: hamburger/toggle + logo */}
        <div className="flex items-center gap-2 sm:gap-3 shrink-0">
          {/* Hamburger — chỉ hiện trên mobile: mở/đóng drawer, icon đổi theo trạng thái */}
          <button
            type="button"
            onClick={() => (mobileOpen ? closeMobile() : setMobileOpen(true))}
            aria-label={mobileOpen ? 'Đóng menu' : 'Mở menu'}
            aria-expanded={mobileOpen}
            className="md:hidden inline-flex items-center justify-center w-9 h-9 rounded-md text-gray-700 hover:bg-gray-100 transition shrink-0"
          >
            {mobileOpen ? <X className="w-5 h-5" /> : <Menu className="w-5 h-5" />}
          </button>

          {/* Toggle sidebar — chỉ hiện trên desktop.
              Inline marginLeft để icon của button thẳng hàng với icon nav bên dưới. */}
          <TooltipToggle collapsed={collapsed} onToggle={toggle} />

          <BrandLogo size="md" hideTextOnMobile className="sm:ml-1" />
        </div>

        {/* Phải: tài khoản + đăng xuất (hoặc đăng nhập / đăng ký) */}
        <div className="flex items-center gap-1 sm:gap-2 shrink-0">
          <TokenBalanceWidget />
          <ThemeToggle />
          {isAuthenticated ? (
            <>
              {/* Chuông thông báo — chỉ hiện khi đã đăng nhập */}
              <NotificationBell />
              <Tooltip title={isPro ? 'Tài khoản Hội viên PRO' : 'Tài khoản cá nhân'} placement="bottom">
                <Link
                  to="/profile"
                  className="inline-flex items-center gap-2 text-sm font-semibold px-1 sm:px-2.5 py-1.5 rounded-full text-sumi hover:bg-suna/30 max-w-[210px] transition border border-transparent hover:border-suna"
                >
                  <div className="relative shrink-0">
                    {user?.avatarUrl ? (
                      <img
                        src={user.avatarUrl}
                        alt={user.fullName || 'Avatar'}
                        className={cn(
                          'w-7 h-7 rounded-full object-cover shadow-2xs',
                          isPro ? 'ring-2 ring-amber-400 border border-amber-300' : 'border border-indigo-200',
                        )}
                        onError={(e) => {
                          e.currentTarget.style.display = 'none'
                        }}
                      />
                    ) : (
                      <div
                        className={cn(
                          'w-7 h-7 rounded-full flex items-center justify-center text-xs font-bold',
                          isPro
                            ? 'bg-amber-50 text-amber-700 ring-2 ring-amber-400 border border-amber-300'
                            : 'bg-indigo-50 text-indigo-600 border border-indigo-200',
                        )}
                      >
                        {user?.fullName ? user.fullName.charAt(0).toUpperCase() : <UserIcon className="w-4 h-4" />}
                      </div>
                    )}

                    {/* Icon vương miện PRO trên góc avatar */}
                    {isPro && (
                      // Không đặt tooltip riêng: tooltip của cả nút tài khoản đã ghi "Tài khoản Hội viên PRO"
                      <span className="absolute -top-1 -right-1 w-3.5 h-3.5 bg-gradient-to-tr from-amber-500 to-yellow-400 text-white rounded-full flex items-center justify-center shadow-xs border border-white">
                        <Crown className="w-2 h-2 fill-current" />
                      </span>
                    )}
                  </div>

                  {/* Ẩn tên trên mobile để nút Đăng xuất không bị đẩy ra ngoài màn hình */}
                  <span className="truncate hidden md:inline">
                    {user?.fullName || user?.email || 'Tài khoản'}
                  </span>
                </Link>
              </Tooltip>
              <Tooltip title="Đăng xuất" placement="bottom">
                <button
                  type="button"
                  onClick={() => logout()}
                  className={cn(
                    'inline-flex items-center gap-1.5',
                    'text-sm font-semibold px-2 sm:px-3 py-2',
                    'bg-rose-50 text-rose-700 rounded-md hover:bg-rose-100 transition',
                  )}
                  aria-label="Đăng xuất"
                >
                  <LogOut className="w-4 h-4" />
                  <span className="hidden sm:inline">Đăng xuất</span>
                </button>
              </Tooltip>
            </>
          ) : (
            <>
              <button
                type="button"
                onClick={() => openLogin()}
                className={cn(
                  'inline-flex items-center gap-1.5',
                  'text-sm font-semibold px-3 py-2',
                  'text-indigo-700 bg-indigo-50/60 rounded-md hover:bg-indigo-100 transition',
                )}
              >
                <LogIn className="w-4 h-4" />
                <span className="hidden sm:inline">Đăng nhập</span>
              </button>
              <button
                type="button"
                onClick={() => openRegister()}
                className={cn(
                  'inline-flex items-center gap-1.5',
                  'text-sm font-semibold px-4 py-2',
                  // Màu cố định: indigo-600 bị đảo sáng ở dark mode nên chữ trắng sẽ chìm
                  'bg-[#2e5c8a] text-white rounded-md hover:bg-[#254b70] shadow-xs',
                  'active:scale-[0.98] transition',
                )}
              >
                <UserPlus className="w-4 h-4" />
                <span>Đăng ký</span>
              </button>
            </>
          )}
        </div>
      </div>
      </ConfigProvider>
    </header>
  )
}

/**
 * Nút toggle sidebar (chỉ hiển thị trên md+).
 *
 * - Khi sidebar đang collapsed: hiện PanelLeftOpen (mở rộng)
 * - Khi sidebar đang expanded: hiện PanelLeftClose (thu lại)
 */
const TooltipToggle: React.FC<{
  collapsed: boolean
  onToggle: () => void
}> = ({ collapsed, onToggle }) => {
  // Căn thẳng hàng icon trong nút toggle với icon trong các nav-row của sidebar:
  // - Sidebar collapsed: width = 64px (w-16), icon w-5 (20px) ở giữa -> tâm icon = 32px.
  //   Button w-9 (36px) có tâm = 18px -> cần margin-left = 14px để tâm trùng.
  // - Sidebar expanded: width = 240px (w-60), icon cách mép trái sidebar = 20px
  //   (px-2 của nav + px-3 của row). Button w-9 có tâm = 18px -> cần margin-left
  //   = 20 - 18 = 2px để tâm icon trùng tâm icon nav.
  const marginLeft = 14

  return (
    <Tooltip title={collapsed ? 'Mở rộng sidebar' : 'Thu gọn sidebar'} placement="bottom">
      <button
        type="button"
        onClick={onToggle}
        aria-label={collapsed ? 'Mở rộng sidebar' : 'Thu gọn sidebar'}
        style={{ marginLeft }}
        className={cn(
          'hidden md:inline-flex items-center justify-center',
          'w-9 h-9 rounded-md text-gray-600 hover:text-indigo-600 hover:bg-gray-100 transition shrink-0',
          'focus:outline-none focus-visible:ring-2 focus-visible:ring-indigo-500',
        )}
      >
        {collapsed ? (
          <PanelLeftOpen className="w-5 h-5" />
        ) : (
          <PanelLeftClose className="w-5 h-5" />
        )}
      </button>
    </Tooltip>
  )
}