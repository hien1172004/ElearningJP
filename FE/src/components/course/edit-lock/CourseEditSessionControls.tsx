import React from 'react'
import { Button as AntdButton, Tooltip } from 'antd'
import { Check, Pencil } from 'lucide-react'
import type { useCourseEditSession } from '@/hooks'

interface CourseEditSessionControlsProps {
  /** Kết quả {@code useCourseEditSession(courseId)} của trang (1 phiên mỗi trang). */
  session: ReturnType<typeof useCourseEditSession>
  /** Lý do không bắt đầu sửa được (giáo viên: cả khóa chờ duyệt; ADMIN: còn bài chờ duyệt) — hiện ở tooltip. */
  disabledReason?: string | null
  size?: 'small' | 'middle'
}

/**
 * Phiên sửa khóa học của phía mình (V65): "Sửa khóa học" → vào sửa (người cùng phía đang sửa thì sửa cùng), "Xong" →
 * rời phiên; chủ phiên (người vào trước) bấm "Xong" thì người sửa cùng bị đẩy ra.
 */
export const CourseEditSessionControls: React.FC<CourseEditSessionControlsProps> = ({ session, disabledReason, size = 'small' }) => {
  const disabled = !!disabledReason
  const { mine, leader, start, stop, isLoading } = session

  if (mine) {
    return (
      <AntdButton size={size} icon={<Check className="w-3.5 h-3.5" />} loading={stop.isPending} onClick={() => stop.mutate()}>
        Xong
      </AntdButton>
    )
  }
  return (
    <Tooltip
      title={disabledReason ?? (leader ? `${leader.userName || 'Người khác'} đang sửa — bạn sẽ sửa cùng; khi họ bấm "Xong", phiên sửa của bạn cũng kết thúc` : undefined)}
    >
      <AntdButton
        size={size}
        type="primary"
        icon={<Pencil className="w-3.5 h-3.5" />}
        disabled={disabled || isLoading}
        loading={start.isPending}
        onClick={() => start.mutate()}
      >
        Sửa khóa học
      </AntdButton>
    </Tooltip>
  )
}
