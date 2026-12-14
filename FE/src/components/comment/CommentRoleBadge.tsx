import React from 'react'
import { cn } from '@/utils/cn'
import type { CommentUserBadge } from '@/types/comment.types'

const BADGE_STYLE: Record<CommentUserBadge, { label: string; className: string }> = {
  ADMIN: { label: 'Quản trị viên', className: 'bg-red-50 text-red-600 border-red-200' },
  TEACHER: { label: 'Giáo viên', className: 'bg-blue-50 text-blue-600 border-blue-200' },
}

/** Nhãn vai trò cạnh tên người bình luận (giáo viên / quản trị viên). Học viên: không hiện gì. */
export const CommentRoleBadge: React.FC<{ badge?: CommentUserBadge; className?: string }> = ({ badge, className }) => {
  if (!badge) return null
  const style = BADGE_STYLE[badge]
  if (!style) return null
  return (
    <span
      className={cn(
        'inline-flex items-center rounded border px-1.5 py-px text-[10px] font-semibold leading-4',
        style.className,
        className,
      )}
    >
      {style.label}
    </span>
  )
}
