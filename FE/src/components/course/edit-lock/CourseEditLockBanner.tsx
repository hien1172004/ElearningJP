import React from 'react'
import { Lock, Users } from 'lucide-react'
import { useAuthStore } from '@/stores/useAuthStore'
import type { CourseEditLock } from '@/types'
import { formatRelativeTime } from '@/utils/format'
import { useCourseEditLockReason } from './editLockContext'

interface CourseEditLockBannerProps {
  /** Chủ phiên sửa của phía mình (người vào sửa sớm nhất); null = chưa ai sửa. */
  leader?: CourseEditLock | null
  /** Người dùng hiện tại đang ở trong phiên sửa. */
  mine?: boolean
  /** Số bài chờ duyệt (lý do REVIEWS_PENDING). */
  pendingReviews?: number
}

/** Thanh báo khóa sửa (khi đang bị khóa) / đang sửa cùng chủ phiên khác. */
export const CourseEditLockBanner: React.FC<CourseEditLockBannerProps> = ({ leader, mine = false, pendingReviews = 0 }) => {
  const reason = useCourseEditLockReason()
  const userId = useAuthStore((s) => s.user?.id)
  const otherLeader = leader && leader.userId !== userId ? leader : null
  const leaderName = otherLeader?.userName || 'Người khác'
  if (!reason) {
    if (!mine || !otherLeader) return null
    return (
      <div role="status" className="rounded-lg border px-3 py-2 text-sm flex items-start gap-2 border-sky-200 bg-sky-50/70 text-sky-800">
        <Users className="w-4 h-4 mt-0.5 shrink-0" />
        <p>
          Bạn đang sửa cùng <strong>{leaderName}</strong>
          {otherLeader.since && <> (bắt đầu {formatRelativeTime(otherLeader.since)})</>}. Khi {leaderName} bấm{' '}
          <strong>Xong</strong>, bạn sẽ bị thoát khỏi chế độ sửa — hãy lưu phần đang sửa sớm.
        </p>
      </div>
    )
  }
  const tone =
    reason === 'NOT_EDITING'
      ? 'border-sky-200 bg-sky-50/70 text-sky-800'
      : 'border-amber-200 bg-amber-50/70 text-amber-800'
  return (
    <div role="status" className={`rounded-lg border px-3 py-2 text-sm flex items-start gap-2 ${tone}`}>
      <Lock className="w-4 h-4 mt-0.5 shrink-0" />
      {reason === 'PENDING_REVIEW' && (
        <p>
          Khóa học đang chờ quản trị viên duyệt nên tạm khóa chỉnh sửa. Bạn vẫn xem được nội dung; muốn sửa tiếp hãy
          rút yêu cầu ở mục <strong>Duyệt</strong>.
        </p>
      )}
      {reason === 'LESSON_PENDING_REVIEW' && (
        <p>
          Bài học đã gửi duyệt nên tạm khóa chỉnh sửa. Bạn vẫn xem được nội dung; quản trị viên duyệt / từ chối, hoặc
          giáo viên được giao rút yêu cầu để sửa tiếp.
        </p>
      )}
      {reason === 'REVIEWS_PENDING' && (
        <p>
          <strong>
            Khóa học còn {pendingReviews > 0 ? `${pendingReviews} bài chờ duyệt` : 'yêu cầu duyệt cả khóa'}
          </strong>
          . Hãy duyệt / từ chối hết ở mục <strong>Duyệt</strong> trước khi sửa — để không sửa chồng lên bản giáo viên
          đang chờ.
        </p>
      )}
      {reason === 'NOT_EDITING' && (
        <p>
          Bạn đang xem.{' '}
          {otherLeader ? (
            <>
              <strong>{leaderName} đang sửa khóa học này</strong>
              {otherLeader.since && <> (từ {formatRelativeTime(otherLeader.since)})</>}. Bấm{' '}
              <strong>Sửa khóa học</strong> để sửa cùng — khi {leaderName} bấm <strong>Xong</strong>, bạn sẽ bị thoát
              khỏi chế độ sửa.
            </>
          ) : (
            <>
              Bấm <strong>Sửa khóa học</strong> để bắt đầu sửa. Bấm <strong>Xong</strong> khi sửa xong — người vào sửa
              cùng sau bạn cũng sẽ kết thúc phiên sửa.
            </>
          )}
        </p>
      )}
    </div>
  )
}
