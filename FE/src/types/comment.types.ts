/**
 * Types cho module bình luận (Comment).
 *
 * Đối chiếu với BE:
 *  - CommentResponse        → CommentItem
 *  - CommentReplyResponse   → CommentReplyItem
 *  - CommentListResponse    → CommentListResponse
 *  - CommentReplyListResponse → CommentReplyListResponse
 */

/** Loại đối tượng mà bình luận được gắn vào. */
export type CommentTargetType = 'LESSON' | 'VOCABULARY' | 'KANJI' | 'GRAMMAR'

/** Nhãn vai trò của người bình luận — admin (kể cả có thêm role khác) luôn là 'ADMIN'. */
export type CommentUserBadge = 'ADMIN' | 'TEACHER'

/** Thông tin tối giản của user — BE cố tình không trả email / danh sách role, chỉ trả nhãn. */
export interface CommentUserInfo {
  id: number
  fullName?: string
  avatarUrl?: string
  /** Không có = học viên thường. */
  badge?: CommentUserBadge
}

/**
 * Trạng thái reaction sau khi toggle like / dislike.
 *
 * Đối chiếu với BE: `CommentReactionResponse`.
 *
 * FE dùng object này làm **source of truth** trong `onSuccess` để cập nhật
 * tag like/dislike ngay sau khi server xác nhận — không cần reload trang.
 */
export interface CommentReactionState {
  liked: boolean
  disliked: boolean
  likeCount: number
  dislikeCount: number
}

export interface CommentItem {
  id: number
  targetType: CommentTargetType
  targetId: number
  user?: CommentUserInfo | null
  content: string
  status?: string
  likeCount: number
  dislikeCount: number
  replyCount: number
  /** Cờ: user hiện tại đã like / dislike comment này. */
  liked: boolean
  disliked: boolean
  /** Cờ: user hiện tại là chủ sở hữu (dùng để hiện nút sửa / xoá). */
  owner: boolean
  /** Được xoá: chủ bình luận hoặc admin */
  deletable?: boolean
  /** Người xem là người kiểm duyệt (admin, hoặc giáo viên chủ khóa) → không hiện nút báo cáo */
  moderator?: boolean
  createdAt: string
  updatedAt: string
}

export interface CommentReplyItem {
  id: number
  commentId: number
  /** Reply lồng nhau — client tự dựng cây từ trường này. */
  parentReplyId?: number | null
  user?: CommentUserInfo | null
  content: string
  status?: string
  likeCount: number
  dislikeCount: number
  liked: boolean
  disliked: boolean
  owner: boolean
  /** Được xoá: chủ trả lời hoặc admin */
  deletable?: boolean
  /** Người xem là người kiểm duyệt (admin, hoặc giáo viên chủ khóa) → không hiện nút báo cáo */
  moderator?: boolean
  createdAt: string
  updatedAt: string
}

/**
 * Vị trí của 1 bình luận — dùng để mở thẳng tới bình luận khi bấm thông báo.
 * Đối chiếu với BE: `CommentLocationResponse`.
 */
export interface CommentLocation {
  commentId: number
  /** `null` nếu không yêu cầu hoặc reply không còn hiển thị. */
  replyId?: number | null
  targetType: CommentTargetType
  targetId: number
  /** Chỉ có với LESSON. */
  courseId?: number | null
  /** Từ khóa tra cứu (từ / chữ Hán / tiêu đề ngữ pháp) — `null` với LESSON. */
  keyword?: string | null
  /** Thứ tự 0-based trong danh sách mới nhất trước → trang = position / size + 1. */
  position: number
}

export interface CommentListResponse {
  items: CommentItem[]
  total: number
  page: number
  size: number
  totalPages: number
}

export interface CommentReplyListResponse {
  items: CommentReplyItem[]
  total: number
  page: number
  size: number
  totalPages: number
}

/** Lý do báo cáo vi phạm — khớp enum `ReportReason` ở BE. */
export type ReportReason = 'SPAM' | 'OFFENSIVE' | 'WRONG_INFO' | 'OFF_TOPIC' | 'OTHER'

/** Khớp `CommentReportRequest` ở BE (POST /comments/{id}/report, /comment-replies/{id}/report). */
export interface CommentReportPayload {
  reason: ReportReason
  detail?: string
}
