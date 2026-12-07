/**
 * Chuẩn hóa tên giáo viên phụ trách (BE trả `teacherNames` từ bảng course_teachers).
 *
 * - `names`: danh sách đã bỏ tên rỗng.
 * - `fullLabel`: đủ tên, ngăn bằng dấu phẩy — dùng ở trang chi tiết và làm `title` khi rê chuột.
 * - `shortLabel`: cho chỗ hẹp (thẻ khóa học): 1 giáo viên → tên; nhiều giáo viên → "N giáo viên".
 * Không có giáo viên → cả hai nhãn là `undefined` (ẩn mục Giáo viên).
 */
export function getTeacherDisplay(teacherNames?: string[] | null): {
  names: string[]
  fullLabel: string | undefined
  shortLabel: string | undefined
} {
  const names = (teacherNames ?? []).map((name) => name.trim()).filter(Boolean)
  if (names.length === 0) {
    return { names, fullLabel: undefined, shortLabel: undefined }
  }
  return {
    names,
    fullLabel: names.join(', '),
    shortLabel: names.length === 1 ? names[0] : `${names.length} giáo viên`,
  }
}
