import React, { useEffect, useState } from 'react'
import { useParams, Link } from 'react-router-dom'
import { Users, BookOpen, GraduationCap, ArrowRight, LogIn, Award, FileCheck, Clock, Crown, Lock } from 'lucide-react'
import { Button as AntdButton, Tooltip } from 'antd'
import { PageHeader, LoadingState, BackButton } from '@/components/common'
import { CourseContentUpdateNotice, LessonOutlineList } from '@/components/course'
import { CourseProgressBar } from '@/components/common'
import { useCourseDetail, useEnrollCourse, useMyEnrollments } from '@/hooks'
import { useAuthStore, useSubscriptionStore } from '@/stores'
import { getTeacherDisplay, toSlug } from '@/utils'
import { cn } from '@/utils/cn'
import { canPreviewCourse } from '@/utils/roles'
import { LESSON_FROM_COURSE_STATE } from '@/utils/lessonNav'
import { examService } from '@/services/exam.service'
import type { ExamSummary } from '@/types/exam.types'

export const CourseDetailPage: React.FC = () => {
  const { id } = useParams<{ id: string }>()
  const courseId = Number(id)
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const user = useAuthStore((s) => s.user)
  const { data: course, isLoading, isError } = useCourseDetail(courseId)
  const { data: enrollments = [] } = useMyEnrollments(true)
  const enroll = useEnrollCourse()
  const [courseExams, setCourseExams] = useState<ExamSummary[]>([])

  useEffect(() => {
    // API bài test của khóa cần đăng nhập — khách gọi sẽ nhận 401
    if (!courseId || !isAuthenticated) return
    examService
      .getCourseExams(courseId)
      .then((data) => setCourseExams(data || []))
      .catch((err) => console.error('Lỗi tải bài test của khóa học:', err))
  }, [courseId, isAuthenticated])

  const myEnrollment = enrollments.find((e) => e.courseId === courseId)
  const isEnrolled = course?.isEnrolled ?? !!myEnrollment
  const isProStore = useSubscriptionStore((s) => s.isPro)
  const openPaywall = useSubscriptionStore((s) => s.openPaywall)
  const isUserPro = isProStore || !!user?.isPro
  const isManager = canPreviewCourse(user, course?.canManage)
  // Khóa PRO bị khóa nếu người dùng không có PRO và không phải admin/quản lý khóa
  const isLockedForNonPro = Boolean(course?.isPremium) && !isUserPro && !isManager
  // Admin (mọi khóa) / giáo viên chủ khóa được xem bài học mà không cần đăng ký
  const isPreview = !isEnrolled && isManager
  const canOpenLessons = !isLockedForNonPro && (isEnrolled || isPreview)

  if (isLoading) return <LoadingState message="Đang tải thông tin khóa học..." fullHeight />
  if (isError || !course) {
    return (
      <div className="text-center py-20 text-sm text-rose-600">
        Không tìm thấy khóa học này.
        <br />
        <Link to="/courses" className="text-indigo-600 underline mt-2 inline-block">
          Quay lại danh sách
        </Link>
      </div>
    )
  }

  const firstLesson = course.lessons?.[0]
  const lessons = course.lessons ?? []
  // Giáo viên phụ trách: 1 người → tên trong ô thống kê; nhiều người → ô hiện số lượng,
  // đủ tên liệt kê ở dòng "Giáo viên phụ trách" bên dưới. Chưa có giáo viên → ẩn hẳn ô (không hiện "—").
  const { names: teacherNames, fullLabel: teacherLabel } = getTeacherDisplay(course.teacherNames)

  return (
    <div className="max-w-5xl mx-auto px-3 sm:px-4 space-y-4 pb-12">
      {/* Khóa vừa có phiên bản mới / bị ẩn trong lúc đang xem → nhắc tải lại */}
      <CourseContentUpdateNotice courseId={courseId} audience="learner" />
      <BackButton to="/courses" />
      {/* Hero */}
      <PageHeader
        title={
          <div className="flex items-center gap-2 flex-wrap">
            <h1 className="text-xl sm:text-2xl font-bold text-sumi leading-tight">{course.title}</h1>
            {course.isPremium && (
              <span className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full text-xs font-black tracking-wide bg-gradient-to-r from-amber-500 to-amber-600 text-white shadow-xs">
                <Crown className="w-3.5 h-3.5 fill-white" />
                PRO
              </span>
            )}
          </div>
        }
        subtitle={
          // Mô tả dài → chỉ hiện tối đa 2 dòng, rê chuột để xem đầy đủ (Tooltip antd, rộng hơn mặc định)
          <Tooltip
            title={course.description || undefined}
            placement="bottomLeft"
            styles={{ root: { maxWidth: 'min(480px, calc(100vw - 24px))' } }}
          >
            <span className="block max-w-3xl line-clamp-2">
              {course.description ||
                `Khóa học tiếng Nhật cấp độ ${course.jlptLevel} dành cho người học.`}
            </span>
          </Tooltip>
        }
        variant="indigo"
        actions={
          !isAuthenticated ? (
            <Link to="/login">
              <AntdButton
                type="primary"
                size="large"
                icon={<LogIn className="w-5 h-5" />}
                className="!rounded-md !font-bold"
              >
                Đăng nhập để học
              </AntdButton>
            </Link>
          ) : isLockedForNonPro ? null : !canOpenLessons ? (
            <AntdButton
              type="primary"
              size="large"
              icon={<LogIn className="w-5 h-5" />}
              loading={enroll.isPending}
              onClick={() => enroll.mutate(courseId)}
              className="!rounded-md !font-bold"
            >
              Đăng ký học ngay
            </AntdButton>
          ) : canOpenLessons && firstLesson ? (
            <Link
              to={
                course?.slug
                  ? `/learn/${course.slug}/${toSlug(firstLesson.title)}?courseId=${courseId}&lessonId=${firstLesson.id}`
                  : `/learn/${courseId}/${firstLesson.id}`
              }
              state={LESSON_FROM_COURSE_STATE}
            >
              <AntdButton
                type="primary"
                size="large"
                icon={<ArrowRight className="w-5 h-5" />}
                className="!rounded-md !font-bold"
              >
                {isPreview ? 'Xem bài học' : 'Vào học ngay'}
              </AntdButton>
            </Link>
          ) : null
        }
      />

      <div className="space-y-6">
        {/* Stats tổng quan — tiến độ hiển thị riêng ở khối "Tiến độ học tập" bên dưới */}
        <div
          className={cn(
            'bg-surface rounded-2xl border border-suna/90 shadow-2xs p-6 grid gap-4',
            // 3 ô khi chưa có giáo viên → luôn 3 cột để không lẻ cột trên mobile
            teacherLabel ? 'grid-cols-2 sm:grid-cols-4' : 'grid-cols-3',
          )}
        >
          <div className="text-center">
            <p className="text-2xl font-black text-ai">{course.jlptLevel}</p>
            <p className="text-xs text-nibi mt-1">Cấp độ</p>
          </div>
          <div className="text-center">
            <p className="text-2xl font-black text-sumi flex items-center justify-center gap-1">
              <BookOpen className="w-5 h-5 text-ai" />
              {course.totalLessons ?? lessons.length}
            </p>
            <p className="text-xs text-nibi mt-1">Bài học</p>
          </div>
          <div className="text-center">
            <p className="text-2xl font-black text-sumi flex items-center justify-center gap-1">
              <Users className="w-5 h-5 text-nibi" />
              {course.totalEnrollments ?? 0}
            </p>
            <p className="text-xs text-nibi mt-1">Học viên</p>
          </div>
          {teacherLabel && (
            // Tooltip antd (cùng kiểu tooltip "Token AI") thay cho title mặc định của trình duyệt
            <Tooltip title={`Giáo viên: ${teacherLabel}`} placement="bottom">
              <div className="text-center min-w-0 cursor-default">
                {teacherNames.length > 1 ? (
                  // Nhiều giáo viên: ô chỉ đếm số lượng (đồng bộ với Bài học / Học viên), tên liệt kê ở dòng dưới
                  <p className="text-2xl font-black text-gray-900 flex items-center justify-center gap-1">
                    <GraduationCap className="w-5 h-5 shrink-0" />
                    {teacherNames.length}
                  </p>
                ) : (
                  <p className="min-h-8 text-base sm:text-xl font-black text-gray-900 flex items-center justify-center gap-1 min-w-0">
                    <GraduationCap className="w-5 h-5 shrink-0" />
                    <span className="line-clamp-2 break-words leading-tight">{teacherLabel}</span>
                  </p>
                )}
                <p className="text-xs text-gray-500 mt-1">Giáo viên</p>
              </div>
            </Tooltip>
          )}

          {teacherNames.length > 1 && (
            <p className="col-span-full border-t border-suna/70 pt-3 text-xs sm:text-sm text-nibi text-center leading-relaxed">
              Giáo viên phụ trách:{' '}
              <span className="font-semibold text-sumi break-words">{teacherLabel}</span>
            </p>
          )}
        </div>

        {isEnrolled && (
          <div className="bg-indigo-50/60 rounded-md border border-indigo-200/80 p-5 flex flex-col items-stretch sm:flex-row sm:items-center justify-between gap-3 sm:gap-4">
            <div>
              <p className="font-bold text-indigo-800">Tiến độ học tập</p>
              <p className="text-sm text-indigo-600 mt-0.5">
                {course.completedLessonsCount ?? 0}/{course.totalLessons ?? lessons.length} bài hoàn thành
              </p>
            </div>
            <CourseProgressBar
              percent={course.progressPercent ?? 0}
              completedLessons={course.completedLessonsCount}
              totalLessons={course.totalLessons ?? lessons.length}
              className="w-full sm:w-auto"
            />
          </div>
        )}

        {/* Danh sách bài kiểm tra / Thi thử của khóa học */}
        {courseExams.length > 0 && (
          <div className="bg-surface rounded-md border border-gray-200/80 shadow-xs p-6">
            <h2 className="font-bold text-base text-gray-900 mb-4 flex items-center gap-2">
              <Award className="w-5 h-5 text-indigo-600" />
              Bài kiểm tra & Thi thử của khóa học ({courseExams.length})
            </h2>
            <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
              {courseExams.map((exam) => (
                <div
                  key={exam.id}
                  className="p-4 rounded-xl border border-gray-200/80 hover:border-indigo-400 hover:shadow-xs transition bg-gradient-to-br from-surface to-slate-50/50 flex flex-col justify-between gap-3"
                >
                  <div>
                    <div className="flex items-center justify-between gap-2 mb-2">
                      <span className="text-[11px] font-bold px-2.5 py-0.5 rounded-full bg-indigo-50 text-indigo-700 border border-indigo-100">
                        {exam.jlptLevel ? `JLPT ${exam.jlptLevel}` : 'Mini-test'}
                      </span>
                      <span className="text-xs text-gray-400 flex items-center gap-1 font-medium">
                        <Clock className="w-3.5 h-3.5" />
                        {exam.totalDurationMinutes} phút
                      </span>
                    </div>
                    <h3 className="font-bold text-sm text-gray-800 line-clamp-1 mb-1">{exam.title}</h3>
                    <p className="text-xs text-gray-500">
                      Tổng số câu: <strong className="text-gray-700">{exam.totalQuestions}</strong> câu • Điểm tối đa: <strong className="text-gray-700">{exam.totalScaledMaxScore || 180}</strong>
                    </p>
                  </div>
                  {canOpenLessons ? (
                    <Link
                      to={`/exams?examId=${exam.id}`}
                      state={{ backTo: `/courses/${courseId}` }}
                      className="w-full inline-flex items-center justify-center gap-1.5 py-2 px-3 rounded-lg bg-indigo-600 hover:bg-indigo-700 text-white text-xs font-bold transition shadow-xs"
                    >
                      <FileCheck className="w-4 h-4" />
                      Vào phòng thi thử
                    </Link>
                  ) : (
                    <p className="w-full inline-flex items-center justify-center gap-1.5 py-2 px-3 rounded-lg bg-gray-100 text-gray-500 text-xs font-semibold">
                      <Lock className="w-4 h-4" />
                      {isLockedForNonPro ? 'Cần gói PRO để thi' : 'Đăng ký khóa học để vào thi'}
                    </p>
                  )}
                </div>
              ))}
            </div>
          </div>
        )}

        {/* Mục lục bài học */}
        <div className="bg-surface rounded-md border border-gray-200/80 shadow-xs p-6">
          <h2 className="font-bold text-base text-gray-900 mb-4 flex items-center gap-2">
            <BookOpen className="w-5 h-5 text-indigo-600" />
            Mục lục bài học ({lessons.length})
          </h2>
          <LessonOutlineList
            lessons={lessons}
            courseId={courseId}
            courseSlug={course?.slug ?? ''}
            isEnrolled={canOpenLessons}
            showProgress={isEnrolled && !isLockedForNonPro}
            isLocked={isLockedForNonPro}
            onLockedClick={() =>
              openPaywall(
                'Khóa học này dành riêng cho hội viên PRO. Hãy nâng cấp gói PRO để mở khóa toàn bộ bài học!',
              )
            }
          />
          {!canOpenLessons && (
            <div className="mt-4 p-4 bg-kinari dark:bg-slate-800/50 rounded-xl text-center text-sm text-nibi border border-suna/80">
              {isLockedForNonPro ? (
                <div className="space-y-2">
                  <p className="font-semibold text-sumi">Bạn cần tài khoản PRO để học khóa học này.</p>
                  <AntdButton
                    type="primary"
                    onClick={() =>
                      openPaywall('Nâng cấp PRO để mở khóa toàn bộ khóa học chuyên sâu!')
                    }
                    className="!rounded-lg !font-bold !bg-gradient-to-r !from-amber-500 !to-amber-600 !border-none !text-white"
                  >
                    Mở khóa ngay 👑
                  </AntdButton>
                </div>
              ) : (
                <div>
                  <p>Vui lòng đăng ký khóa học để xem chi tiết bài học.</p>
                  {!isAuthenticated && (
                    <Link to="/login">
                      <AntdButton type="primary" className="!rounded-md !font-semibold mt-3">
                        Đăng nhập và đăng ký
                      </AntdButton>
                    </Link>
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  )
}
