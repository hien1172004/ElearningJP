/**
 * Tập trung các cache key cho React Query.
 * Mục đích: tránh typo khi gọi useQuery({ queryKey: ['me'] }) ở nhiều nơi.
 */
export const QUERY_KEYS = {
  me: ['me'] as const,
  subscription: {
    plans: ['subscriptions', 'plans'] as const,
    mine: ['subscriptions', 'mine'] as const,
    wallet: ['subscriptions', 'wallet'] as const,
    order: (orderCode: number) => ['subscriptions', 'order', orderCode] as const,
  },
  course: {
    listAll: ['courses', 'list'] as const,
    list: (params: Record<string, unknown>) => ['courses', 'list', params] as const,
    detailAll: ['courses', 'detail'] as const,
    detail: (id: number | string) => ['courses', 'detail', id] as const,
  },
  exam: {
    all: ['exams'] as const,
    published: (params: Record<string, unknown>) => ['exams', 'published', params] as const,
    // Kèm userId: đăng xuất không xoá cache, tránh hiện lịch sử của tài khoản trước
    myHistory: (userId: number | undefined) => ['exams', 'my-history', userId] as const,
    leaderboard: (params: Record<string, unknown>) => ['exams', 'leaderboard', params] as const,
  },
  enrollment: {
    all: ['enrollments'] as const,
    mine: (activeOnly: boolean) =>
      ['enrollments', 'me', activeOnly ? 'active' : 'all'] as const,
  },
  lesson: {
    detail: (id: number | string) => ['lessons', 'detail', id] as const,
    quiz: (id: number | string) => ['lessons', 'quiz', id] as const,
    quizManage: (id: number | string) => ['lessons', 'quiz', 'manage', id] as const,
    kanjiItem: (id: number | string) => ['lessons', 'kanji-item', id] as const,
    vocabItem: (id: number | string) => ['lessons', 'vocab-item', id] as const,
    grammarItem: (id: number | string) => ['lessons', 'grammar-item', id] as const,
  },
  srs: {
    due: (params: Record<string, unknown>) => ['srs', 'due', params] as const,
    stats: ['srs', 'stats'] as const,
    items: (params: Record<string, unknown>) => ['srs', 'items', params] as const,
    forecast: ['srs', 'forecast'] as const,
    savedIds: ['srs', 'saved-ids'] as const,
  },
  progress: {
    all: ['progress'] as const,
    goal: ['progress', 'goal'] as const,
    summaryAll: ['progress', 'summary'] as const,
    calendarAll: ['progress', 'calendar'] as const,
    summary: (params: Record<string, unknown>) =>
      ['progress', 'summary', params] as const,
    calendar: (month?: string) =>
      ['progress', 'calendar', month ?? 'current'] as const,
    chart: (params: Record<string, unknown>) =>
      ['progress', 'chart', params] as const,
    topLookups: (params: Record<string, unknown>) =>
      ['progress', 'top-lookups', params] as const,
    leaderboard: (week?: string) =>
      ['progress', 'leaderboard', week ?? 'current'] as const,
    myRank: (week?: string) =>
      ['progress', 'my-rank', week ?? 'current'] as const,
  },
  dictionary: {
    unified: (params: Record<string, unknown>) =>
      ['dictionary', 'unified', params] as const,
    vocab: (id: number) => ['dictionary', 'vocab', id] as const,
    kanji: (character: string) => ['dictionary', 'kanji', character] as const,
    grammar: (id: number) => ['dictionary', 'grammar', id] as const,
    kana: (type: string) => ['dictionary', 'kana', type] as const,
  },
  comment: {
    /** Key gốc — mọi danh sách bình luận / trả lời (vd sau khi kiểm duyệt). */
    all: ['comments'] as const,
    /** Key gốc — mọi trang bình luận của 1 target (dùng để invalidate / setQueriesData). */
    listByTarget: (targetType: string, targetId: number | string) =>
      ['comments', 'list', targetType, targetId] as const,
    list: (targetType: string, targetId: number | string, page: number) =>
      ['comments', 'list', targetType, targetId, page] as const,
    /** Key khi query bình luận bị tắt (thiếu targetId). */
    listDisabled: ['comments', 'list', 'disabled'] as const,
    /** Key gốc — mọi trang reply của 1 bình luận. */
    repliesByComment: (commentId: number | string) =>
      ['comments', 'replies', commentId] as const,
    replies: (commentId: number | string, page: number) =>
      ['comments', 'replies', commentId, page] as const,
    /** Key khi query reply bị tắt (chưa mở khối trả lời). */
    repliesDisabled: ['comments', 'replies', 'disabled'] as const,
    /** Vị trí bình luận (mở thẳng từ thông báo). */
    location: (commentId: number, replyId: number | null) =>
      ['comments', 'location', commentId, replyId] as const,
  },
  adminDashboard: {
    overview: (days: number) => ['admin-dashboard', 'overview', days] as const,
  },
  adminBroadcast: {
    /** Key gốc — invalidate sau khi gửi. */
    all: ['admin-broadcasts'] as const,
    history: (params: Record<string, unknown>) => ['admin-broadcasts', 'history', params] as const,
    recipientCount: (params: Record<string, unknown>) => ['admin-broadcasts', 'recipient-count', params] as const,
    recipientCountDisabled: ['admin-broadcasts', 'recipient-count', 'disabled'] as const,
  },
  courseReview: {
    all: ['course-review'] as const,
    changesAll: ['course-review', 'changes'] as const,
    changes: (courseId: number) => ['course-review', 'changes', courseId] as const,
  },
  /** Duyệt theo bài (V62). */
  lessonReview: {
    all: ['lesson-review'] as const,
    states: (courseId: number) => ['lesson-review', 'states', courseId] as const,
    /** Không truyền page = mọi trang lịch sử của khóa (dùng để invalidate). */
    history: (courseId: number, page?: number) =>
      page == null
        ? (['lesson-review', 'history', courseId] as const)
        : (['lesson-review', 'history', courseId, page] as const),
    queue: (params: Record<string, unknown>) => ['lesson-review', 'queue', params] as const,
    /** Nháp cũ chỉ đọc của phía người xem (V65). */
    archived: (lessonId: number) => ['lesson-review', 'archived', lessonId] as const,
    /** Bản giáo viên đã gửi của 1 yêu cầu duyệt (ADMIN xem để duyệt). */
    content: (requestId: number) => ['lesson-review', 'content', requestId] as const,
    /** Bản gửi so với bản học viên đang học lúc gửi (mục thêm / bỏ / sửa). */
    changes: (requestId: number) => ['lesson-review', 'changes', requestId] as const,
  },
  /** Khóa sửa khóa học theo phía (V65). */
  courseEditLock: {
    detail: (courseId: number) => ['course-edit-lock', courseId] as const,
  },
  /** Bản chưa lưu (autosave) của người dùng hiện tại theo bài. */
  lessonAutosave: {
    list: (lessonId: number) => ['lesson-autosave', lessonId] as const,
  },
  courseTeachers: {
    list: (courseId: number) => ['course-teachers', courseId] as const,
  },
  courseStudents: {
    list: (courseId: number, params: Record<string, unknown>) =>
      ['course-students', courseId, 'list', params] as const,
    detail: (courseId: number, userId: number) => ['course-students', courseId, 'detail', userId] as const,
    disabled: ['course-students', 'disabled'] as const,
  },
  adminModeration: {
    /** Key gốc — invalidate sau mỗi thao tác kiểm duyệt. */
    all: ['admin-moderation'] as const,
    queue: (params: Record<string, unknown>) => ['admin-moderation', 'queue', params] as const,
    browse: (params: Record<string, unknown>) => ['admin-moderation', 'browse', params] as const,
  },
  adminScenario: {
    /** Key gốc — invalidate sau khi tạo/sửa/xóa kịch bản. */
    all: ['admin-scenarios'] as const,
    list: (params: Record<string, unknown>) => ['admin-scenarios', 'list', params] as const,
    detail: (id: number) => ['admin-scenarios', 'detail', id] as const,
    /** Key khi query chi tiết bị tắt (trang tạo mới). */
    detailDisabled: ['admin-scenarios', 'detail', 'disabled'] as const,
  },
  adminUser: {
    /** Key gốc — invalidate sau khi khóa/mở khóa hoặc đổi vai trò. */
    all: ['admin-users'] as const,
    list: (params: Record<string, unknown>) => ['admin-users', 'list', params] as const,
  },
  notification: {
    /** Key gốc — invalidate `all` sẽ quét cả list/unread/recent. */
    all: ['notifications'] as const,
    list: (page: number, size: number, filter: object) => ['notifications', 'list', page, size, filter] as const,
    /** Danh sách cuộn vô hạn trong dropdown chuông. */
    feedAll: ['notifications', 'feed'] as const,
    feed: (size: number) => ['notifications', 'feed', size] as const,
    unreadCount: ['notifications', 'unread-count'] as const,
    recent: ['notifications', 'recent'] as const,
  },
  handwriting: {
    /** Key gốc — invalidate sau khi lưu một lần luyện viết. */
    all: ['handwriting'] as const,
    summary: (character: string, lessonId?: number) =>
      ['handwriting', 'summary', character, lessonId ?? null] as const,
  },
}
