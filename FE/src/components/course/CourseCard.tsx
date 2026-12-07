import React from 'react'
import { Link } from 'react-router-dom'
import { Tooltip } from 'antd'
import { BookOpen, Users, GraduationCap, Crown, Lock } from 'lucide-react'
import type { CourseSummary } from '@/types'
import { JLPT_LEVEL_BADGE } from '@/utils/jlpt'
import { useAuthStore, useSubscriptionStore } from '@/stores'
import { canPreviewCourse } from '@/utils/roles'
import { getTeacherDisplay } from '@/utils/courseTeachers'
import { cn } from '@/utils/cn'

interface CourseCardProps {
  course: CourseSummary
  showStatus?: boolean
  to?: string
  action?: React.ReactNode
}

function slugify(input: string): string {
  return input
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase()
    .replace(/[^a-z0-9\s-]/g, '')
    .trim()
    .replace(/\s+/g, '-')
    .slice(0, 80)
}

export const CourseCard: React.FC<CourseCardProps> = ({
  course,
  showStatus = false,
  to,
  action,
}) => {
  const user = useAuthStore((s) => s.user)
  const isProStore = useSubscriptionStore((s) => s.isPro)
  const isUserPro = isProStore || !!user?.isPro
  const isLocked = course.isPremium && !isUserPro && !canPreviewCourse(user, (course as any)?.canManage)

  const target = to ?? `/courses/${course.id}`
  const teacher = getTeacherDisplay(course.teacherNames)
  const statusLabel = course.published
    ? course.archivedAt
      ? 'Đã lưu trữ'
      : 'Đã xuất bản'
    : 'Bản nháp'

  const statusColor = course.published
    ? course.archivedAt
      ? 'bg-rose-50 text-shu border-rose-200'
      : 'bg-emerald-50 text-emerald-700 border-emerald-200'
    : 'bg-kinari text-nibi border-suna'

  return (
    <div className="group relative bg-surface rounded-2xl border border-suna/90 hover:border-ai/50 hover:shadow-md transition-all duration-300 overflow-hidden flex flex-col shadow-2xs">
      {/* Thumbnail */}
      <Link to={target} className="block">
        <div className="relative aspect-[16/9] bg-[#f4efe6] dark:bg-[#1a1e28] border-b border-suna/80 overflow-hidden">
          {course.thumbnailUrl ? (
            <img
              src={course.thumbnailUrl}
              alt={course.title}
              className="w-full h-full object-cover group-hover:scale-105 transition-transform duration-300"
            />
          ) : (
            <div className="w-full h-full flex flex-col items-center justify-center p-6 text-center relative">
              {/* Subtle Japanese watermarking */}
              <span className="absolute -right-3 -bottom-5 text-7xl font-serif font-black text-sumi/5 dark:text-white/5 select-none pointer-events-none">
                {course.jlptLevel}
              </span>
              <div className="w-12 h-12 rounded-xl bg-surface border border-suna/80 shadow-2xs flex items-center justify-center mb-2.5 text-ai group-hover:scale-105 transition-transform">
                <BookOpen className="w-6 h-6" />
              </div>
              <p className="font-serif font-bold text-xs text-sumi/80 line-clamp-1 max-w-[85%]">
                {course.title}
              </p>
            </div>
          )}
          <div className="absolute top-3 left-3 flex items-center gap-1.5 flex-wrap">
            <span
              className={`px-2.5 py-0.5 rounded-lg text-xs font-black shadow-2xs backdrop-blur-xs ${
                JLPT_LEVEL_BADGE[course.jlptLevel] || 'bg-surface text-sumi border border-suna'
              }`}
            >
              {course.jlptLevel}
            </span>
            {course.isPremium && (
              <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-lg text-[10px] font-black tracking-wide bg-gradient-to-r from-amber-500 to-amber-600 text-white shadow-xs">
                <Crown className="w-3 h-3 fill-white" />
                PRO
                {isLocked && <Lock className="w-2.5 h-2.5 ml-0.5 opacity-90" />}
              </span>
            )}
            {showStatus && (
              <span
                className={`px-2 py-0.5 rounded-lg text-[10px] font-bold uppercase tracking-wider border shadow-2xs ${statusColor}`}
              >
                {statusLabel}
              </span>
            )}
          </div>
        </div>
      </Link>

      {/* Body */}
      <div className="p-4 sm:p-5 flex-1 flex flex-col justify-between">
        <div>
          <Link to={target} className="block">
            <h3 className="font-bold text-base text-sumi line-clamp-2 group-hover:text-ai transition-colors leading-snug">
              {course.title}
            </h3>
          </Link>

          {course.description && (
            <p className="text-xs sm:text-sm text-nibi line-clamp-2 mt-2 leading-relaxed">
              {course.description}
            </p>
          )}
        </div>

        <div className="pt-4 mt-4 border-t border-suna/60 flex flex-wrap items-center justify-between gap-x-3 gap-y-1.5 text-xs">
          <div className="flex items-center gap-3 text-nibi">
            <Tooltip title="Số bài học" placement="bottom">
              <span className="inline-flex items-center gap-1 cursor-default">
                <BookOpen className="w-3.5 h-3.5 text-ai" />
                <strong className="text-sumi font-bold">
                  {course.totalLessons ?? 0}
                </strong>{' '}
                bài
              </span>
            </Tooltip>
            {course.totalEnrollments != null && (
              <Tooltip title="Học viên" placement="bottom">
                <span className="inline-flex items-center gap-1 cursor-default">
                  <Users className="w-3.5 h-3.5 text-nibi" />
                  <strong className="text-sumi font-bold">
                    {course.totalEnrollments}
                  </strong>
                </span>
              </Tooltip>
            )}
          </div>
          {teacher.shortLabel && (
            // Tooltip antd (cùng kiểu tooltip "Token AI") thay cho title mặc định của trình duyệt
            <Tooltip title={`Giáo viên: ${teacher.fullLabel}`} placement="bottom">
              <span
                className={cn(
                  'inline-flex items-center gap-1 text-nibi cursor-default',
                  // "N giáo viên" ngắn → không cho co (tránh "2 g…"); tên 1 giáo viên dài thì được cắt
                  teacher.names.length > 1 ? 'shrink-0 whitespace-nowrap' : 'min-w-0 max-w-[140px]',
                )}
              >
                <GraduationCap className="w-3.5 h-3.5 shrink-0" />
                {/* 1 giáo viên → tên; nhiều giáo viên → "N giáo viên" (rê chuột xem đủ tên) */}
                <span className="truncate">{teacher.shortLabel}</span>
              </span>
            </Tooltip>
          )}
        </div>

        {action && <div className="pt-3 mt-3 border-t border-suna/60">{action}</div>}
      </div>
    </div>
  )
}

// Re-export tiện ích slugify
export { slugify }
