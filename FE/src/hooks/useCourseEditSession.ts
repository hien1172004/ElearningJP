import { useEffect, useRef, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { toast } from 'sonner'
import type { AxiosError } from 'axios'
import { lessonReviewService } from '@/services'
import { QUERY_KEYS } from '@/lib/queryKeys'
import { useAuthStore } from '@/stores/useAuthStore'
import type { ApiResponse, CourseEditLock, LessonContentChanges, LessonDraftSnapshot } from '@/types'

/** Khớp CourseEditLockService.TTL (5 phút) ở BE — gia hạn đều đặn trước khi hết. */
const HEARTBEAT_MS = 60_000
/**
 * Rời trang soạn → nhả khóa sau một nhịp ngắn: chuyển giữa trang khóa ↔ trang bài (cùng khóa học) hoặc StrictMode
 * gỡ / gắn lại effect ngay → trang mới hủy lệnh nhả, giữ nguyên phiên sửa.
 */
const RELEASE_DELAY_MS = 800
const pendingRelease = new Map<number, number>()

const errorMessage = (error: unknown, fallback: string) =>
  (error as AxiosError<ApiResponse<unknown>>)?.response?.data?.message ?? fallback

/**
 * Ai đang trong phiên sửa khóa học của phía mình (V65: giáo viên dùng chung 1 phiên, ADMIN dùng chung 1 phiên; hai
 * phía không ảnh hưởng nhau). Nhiều người cùng phía sửa cùng lúc được; {@code leader} = chủ phiên (vào sớm nhất).
 * Làm mới mỗi 30 giây: hết hạn (đóng tab, mất mạng) không có tín hiệu realtime.
 */
export function useCourseEditLock(courseId: number) {
  const userId = useAuthStore((s) => s.user?.id)
  const query = useQuery<CourseEditLock[]>({
    queryKey: QUERY_KEYS.courseEditLock.detail(courseId),
    queryFn: async () => (await lessonReviewService.getEditLock(courseId)).data ?? [],
    enabled: courseId > 0,
    refetchInterval: 30_000,
    staleTime: 10_000,
  })
  const holders = query.data ?? []
  const leader = holders[0] ?? null
  const mine = holders.some((h) => h.userId === userId)
  const others = holders.filter((h) => h.userId !== userId)
  return { ...query, holders, leader, mine, others }
}

/**
 * Phiên sửa khóa học của người dùng hiện tại — dùng 1 lần mỗi trang soạn (nút "Sửa khóa học"):
 * - {@code start()}: vào sửa (người cùng phía đang sửa thì sửa cùng); {@code stop()}: "Xong" (phần đã ghi vẫn ở nháp
 *   của phía mình). Chủ phiên bấm "Xong" → cả phiên kết thúc.
 * - Đang sửa cùng mà chủ phiên bấm "Xong" → bị đẩy ra: báo, gọi {@code onKicked} (trang đóng form đang mở), tăng
 *   {@code kickCount} (trang dùng làm key để dựng lại vùng soạn, bỏ phần đang gõ dở) và tải lại bản mới nhất.
 * - Đang sửa: gia hạn mỗi 60 giây; hết hạn → báo và tải lại trạng thái.
 * - Rời trang soạn khi đang sửa → tự rời phiên (BE bỏ qua nếu không còn trong phiên).
 */
export function useCourseEditSession(courseId: number, onKicked?: () => void) {
  const qc = useQueryClient()
  const lockQuery = useCourseEditLock(courseId)
  const { mine, leader, holders } = lockQuery
  const [kickCount, setKickCount] = useState(0)
  const stopping = useRef(false)
  const prev = useRef<{ mine: boolean; leader: CourseEditLock | null }>({ mine: false, leader: null })
  const onKickedRef = useRef(onKicked)
  useEffect(() => {
    onKickedRef.current = onKicked
  })
  const invalidate = () => {
    void qc.invalidateQueries({ queryKey: QUERY_KEYS.courseEditLock.detail(courseId) })
    void qc.invalidateQueries({ queryKey: QUERY_KEYS.lessonReview.all })
  }

  const start = useMutation({
    mutationFn: () => lessonReviewService.acquireEditLock(courseId),
    onSuccess: () => {
      toast.success('Đã bắt đầu sửa khóa học', {
        description: leader
          ? `Bạn đang sửa cùng ${leader.userName || 'người khác'}. Khi họ bấm "Xong", phiên sửa của bạn cũng kết thúc.`
          : 'Bấm "Xong" khi sửa xong — người vào sửa cùng sau bạn cũng sẽ kết thúc phiên sửa.',
      })
      invalidate()
    },
    onError: (error) => {
      toast.error('Chưa bắt đầu sửa được', { description: errorMessage(error, 'Vui lòng thử lại.') })
      invalidate()
    },
  })

  const stop = useMutation({
    mutationFn: () => {
      stopping.current = true // tự bấm "Xong" → không báo bị đẩy ra
      return lessonReviewService.releaseEditLock(courseId)
    },
    onSuccess: () => {
      qc.setQueryData(QUERY_KEYS.courseEditLock.detail(courseId), [])
      toast.success('Đã kết thúc sửa khóa học', {
        description: 'Phần đã sửa vẫn ở bản nháp, chưa lên bản học viên đang học.',
      })
      invalidate()
    },
    onError: (error) => {
      stopping.current = false
      toast.error('Kết thúc sửa thất bại', { description: errorMessage(error, 'Vui lòng thử lại.') })
    },
  })

  // Đang sửa cùng → chủ phiên bấm "Xong" (mình và chủ phiên cũ đều không còn trong phiên) → bị đẩy ra
  useEffect(() => {
    const was = prev.current
    prev.current = { mine, leader }
    if (!was.mine || mine) return
    if (stopping.current) {
      stopping.current = false
      return
    }
    const owner = was.leader
    if (!owner || owner.userId === useAuthStore.getState().user?.id) return // mình là chủ phiên, hết hạn → heartbeat đã báo
    if (holders.some((h) => h.userId === owner.userId)) return // chủ phiên còn sửa → mình tự hết hạn
    toast.warning(`${owner.userName || 'Người khác'} đã sửa xong khóa học`, {
      description: 'Bạn đã thoát khỏi chế độ sửa, phần đang sửa dở chưa lưu bị bỏ. Bấm "Sửa khóa học" để sửa tiếp trên bản mới nhất.',
      duration: 10_000,
    })
    setKickCount((n) => n + 1)
    onKickedRef.current?.()
    void qc.invalidateQueries() // tải lại bản mới nhất (khóa, bài, section, item...)
  }, [mine, leader, holders, qc])

  // Gia hạn khi đang giữ khóa
  useEffect(() => {
    if (!mine || courseId <= 0) return
    const timer = window.setInterval(() => {
      lessonReviewService.heartbeatEditLock(courseId).catch((error) => {
        toast.error('Phiên sửa khóa học đã kết thúc', {
          description: errorMessage(error, 'Phiên sửa đã hết hạn hoặc chủ phiên đã bấm "Xong".'),
        })
        void qc.invalidateQueries({ queryKey: QUERY_KEYS.courseEditLock.detail(courseId) })
      })
    }, HEARTBEAT_MS)
    return () => window.clearInterval(timer)
  }, [mine, courseId, qc])

  // Rời trang soạn khi đang giữ khóa → nhả
  useEffect(() => {
    if (!mine || courseId <= 0) return
    const scheduled = pendingRelease.get(courseId)
    if (scheduled) {
      window.clearTimeout(scheduled)
      pendingRelease.delete(courseId)
    }
    return () => {
      pendingRelease.set(
        courseId,
        window.setTimeout(() => {
          pendingRelease.delete(courseId)
          lessonReviewService.releaseEditLock(courseId).catch(() => undefined) // khóa tự hết hạn nếu lỗi
          qc.setQueryData(QUERY_KEYS.courseEditLock.detail(courseId), [])
        }, RELEASE_DELAY_MS),
      )
    }
  }, [mine, courseId, qc])

  return { ...lockQuery, start, stop, kickCount }
}

/**
 * Nháp của phía mình (V65): "Bỏ nháp" (dựng lại từ bản học viên đang học) và "Cập nhật bản mới" (nháp hiện tại thành
 * nháp cũ chỉ đọc, nháp mới từ bản học viên). Cả hai cần giữ khóa sửa khóa học; nội dung bài đổi → làm mới mọi query.
 */
export function useLessonDraftActions(lessonId: number) {
  const qc = useQueryClient()
  const onError = (title: string) => (error: unknown) => {
    toast.error(title, { description: errorMessage(error, 'Vui lòng thử lại.') })
    void qc.invalidateQueries({ queryKey: QUERY_KEYS.lessonReview.all })
  }

  const discard = useMutation({
    mutationFn: () => lessonReviewService.discardDraft(lessonId),
    onSuccess: () => {
      toast.success('Đã bỏ nháp', { description: 'Bài đã quay về đúng bản học viên đang học.' })
      void qc.invalidateQueries()
    },
    onError: onError('Chưa bỏ được bản nháp'),
  })

  const rebase = useMutation({
    mutationFn: () => lessonReviewService.rebaseDraft(lessonId),
    onSuccess: () => {
      toast.success('Đã cập nhật bản mới', {
        description: 'Nháp mới lấy từ bản học viên đang học. Nháp cũ được giữ để bạn chép lại phần còn thiếu.',
      })
      void qc.invalidateQueries()
    },
    onError: onError('Chưa cập nhật được bản mới'),
  })

  return { discard, rebase }
}

/** Bản giáo viên đã gửi của 1 yêu cầu duyệt — ADMIN xem để duyệt (chỉ tải khi mở xem). */
export function useLessonReviewRequestContent(requestId: number | null | undefined, enabled: boolean) {
  return useQuery<LessonDraftSnapshot | null>({
    queryKey: QUERY_KEYS.lessonReview.content(requestId ?? 0),
    queryFn: async () => (await lessonReviewService.getRequestContent(requestId as number)).data ?? null,
    enabled: enabled && !!requestId,
    staleTime: 5 * 60_000, // bản chụp không đổi
  })
}

/** Thay đổi của bản gửi so với bản học viên đang học lúc gửi — tô màu mục thêm / bỏ / sửa (chỉ tải khi mở xem). */
export function useLessonReviewRequestChanges(requestId: number | null | undefined, enabled: boolean) {
  return useQuery<LessonContentChanges | null>({
    queryKey: QUERY_KEYS.lessonReview.changes(requestId ?? 0),
    queryFn: async () => (await lessonReviewService.getRequestChanges(requestId as number)).data ?? null,
    enabled: enabled && !!requestId,
    staleTime: 5 * 60_000, // so với bản lúc gửi → không đổi theo thời gian
  })
}

/** Nháp cũ chỉ đọc của phía mình (chỉ tải khi mở xem). */
export function useArchivedLessonDraft(lessonId: number, enabled: boolean) {
  return useQuery<LessonDraftSnapshot | null>({
    queryKey: QUERY_KEYS.lessonReview.archived(lessonId),
    queryFn: async () => (await lessonReviewService.getArchivedDraft(lessonId)).data ?? null,
    enabled: enabled && lessonId > 0,
  })
}
