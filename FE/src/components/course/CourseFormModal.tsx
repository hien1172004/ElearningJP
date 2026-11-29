import React, { useEffect, useRef } from 'react'
import { toast } from 'sonner'
import { Modal, Form, Input, Select, Switch } from 'antd'
import { Save, BookPlus, BookOpen, Crown } from 'lucide-react'
import { z } from 'zod'
import type { CourseCreateRequest, CourseDetail, CourseUpdateRequest, JlptLevel } from '@/types'
import { useCreateCourse, useUpdateCourse, useOnConcurrentReload } from '@/hooks'
import { MediaUploadField } from '@/components/common'
import { subscribeStomp } from '@/lib/stompSubscriptions'
import { useAuthStore } from '@/stores/useAuthStore'
import type { CourseContentChangedMessage } from '@/hooks/useCourseContentUpdates'

const JLPT_LEVELS: JlptLevel[] = ['N5', 'N4', 'N3', 'N2', 'N1']

const baseSchema = z.object({
  title: z.string().min(1, 'Vui lòng nhập tiêu đề').max(200),
  jlptLevel: z.enum(['N5', 'N4', 'N3', 'N2', 'N1']),
  description: z.string().max(2000).optional().or(z.literal('')),
  thumbnailUrl: z.string().url('URL không hợp lệ').optional().or(z.literal('')),
  isPremium: z.boolean().optional(),
})

type FormValues = z.infer<typeof baseSchema>

interface CourseFormModalProps {
  open: boolean
  course?: CourseDetail | null
  onClose: () => void
  onSuccess?: (saved: boolean) => void
}

export const CourseFormModal: React.FC<CourseFormModalProps> = ({
  open,
  course,
  onClose,
  onSuccess,
}) => {
  const isEdit = !!course
  const [form] = Form.useForm<FormValues>()

  const create = useCreateCourse()
  const update = useUpdateCourse(course?.id ?? 0)
  const isPending = create.isPending || update.isPending

  // "Tải bản mới nhất" sau xung đột: form sửa đang giữ version cũ → đóng, mở lại sẽ lấy bản mới nhất
  useOnConcurrentReload(() => {
    if (open && isEdit) onClose()
  })

  // Người khác vừa lưu thông tin khóa này → đóng form (bản đang sửa đã cũ, phần đang gõ bị bỏ) và báo
  const currentUserId = useAuthStore((s) => s.user?.id)
  const courseId = course?.id
  const onCloseRef = useRef(onClose)
  useEffect(() => {
    onCloseRef.current = onClose
  })
  useEffect(() => {
    if (!open || !courseId) return
    return subscribeStomp(`/topic/courses/${courseId}/content`, (message) => {
      const payload = JSON.parse(message.body) as CourseContentChangedMessage
      if (payload.scope !== 'COURSE_INFO' || payload.actorId === currentUserId) return
      toast.warning('Người khác vừa lưu thông tin khóa học này', {
        description: 'Form sửa đã đóng, phần bạn đang sửa chưa được lưu. Mở lại để sửa trên bản mới nhất.',
        duration: 10_000,
      })
      onCloseRef.current()
    })
  }, [open, courseId, currentUserId])

  useEffect(() => {
    if (open) {
      if (course) {
        form.setFieldsValue({
          title: course.title,
          jlptLevel: course.jlptLevel,
          description: course.description ?? '',
          thumbnailUrl: course.thumbnailUrl ?? '',
          isPremium: course.isPremium ?? false,
        })
      } else {
        form.resetFields()
        form.setFieldsValue({
          jlptLevel: 'N5',
          description: '',
          thumbnailUrl: '',
          isPremium: false,
        })
      }
    }
  }, [open, course, form])

  const onFinish = async () => {
    try {
      const values = (await form.validateFields()) as FormValues
      const parsed = baseSchema.safeParse(values)
      if (!parsed.success) {
        toast.error(parsed.error.issues[0].message)
        return
      }
      const v = parsed.data
      if (isEdit && course) {
        const payload: CourseUpdateRequest = {
          title: v.title,
          jlptLevel: v.jlptLevel,
          description: v.description || undefined,
          thumbnailUrl: v.thumbnailUrl || undefined,
          isPremium: v.isPremium ?? false,
          version: course.version,
        }
        await update.mutateAsync(payload)
        onSuccess?.(true)
      } else {
        const payload: CourseCreateRequest = {
          title: v.title,
          jlptLevel: v.jlptLevel,
          description: v.description || undefined,
          thumbnailUrl: v.thumbnailUrl || undefined,
          isPremium: v.isPremium ?? false,
          published: false,
        }
        await create.mutateAsync(payload)
        onSuccess?.(true)
      }
      onClose()
    } catch {
      /* form đã hiển thị lỗi */
    }
  }

  return (
    <Modal
      open={open}
      onCancel={isPending ? undefined : onClose}
      onOk={onFinish}
      title={
        <div className="flex items-center gap-2 font-bold text-gray-900">
          {isEdit ? (
            <BookOpen className="w-5 h-5 text-indigo-600" />
          ) : (
            <BookPlus className="w-5 h-5 text-indigo-600" />
          )}
          <span>{isEdit ? 'Chỉnh sửa khóa học' : 'Tạo khóa học mới'}</span>
        </div>
      }
      okText={isEdit ? 'Lưu thay đổi' : 'Tạo khóa học'}
      cancelText="Huỷ"
      confirmLoading={isPending}
      okButtonProps={{ icon: <Save className="w-4 h-4" /> }}
      maskClosable={!isPending}
      destroyOnHidden
      width={820}
    >
      <Form
        form={form}
        layout="vertical"
        disabled={isPending}
        className="pt-2"
      >
        <Form.Item
          name="title"
          label="Tiêu đề khóa học"
          rules={[{ required: true, message: 'Vui lòng nhập tiêu đề' }]}
        >
          <Input
            placeholder="VD: Tiếng Nhật N5 - Nền tảng cho người mới bắt đầu"
            size="large"
          />
        </Form.Item>


        <Form.Item
          name="jlptLevel"
          label="Cấp độ"
          rules={[{ required: true, message: 'Vui lòng chọn cấp độ' }]}
        >
          <Select size="large" placeholder="Chọn cấp độ">
            {JLPT_LEVELS.map((lvl) => (
              <Select.Option key={lvl} value={lvl}>
                {lvl}
              </Select.Option>
            ))}
          </Select>
        </Form.Item>

        <Form.Item
          name="isPremium"
          valuePropName="checked"
          label="Gói hội viên truy cập"
        >
          <div className="flex items-center gap-3 p-3 bg-amber-50/50 border border-amber-200/80 rounded-xl">
            <Form.Item name="isPremium" valuePropName="checked" noStyle>
              <Switch
                checkedChildren="PRO"
                unCheckedChildren="Free"
              />
            </Form.Item>
            <div className="text-xs">
              <span className="font-bold text-slate-800 flex items-center gap-1.5">
                <Crown className="w-3.5 h-3.5 text-amber-600" />
                Khóa học Premium (Chỉ dành cho hội viên PRO)
              </span>
              <p className="text-slate-500 text-[11px] mt-0.5">
                Nếu bật, học viên miễn phí cần nâng cấp PRO mới có thể đăng ký khóa học này.
              </p>
            </div>
          </div>
        </Form.Item>

        <Form.Item
          name="description"
          label="Mô tả"
          rules={[{ max: 2000, message: 'Mô tả tối đa 2000 ký tự' }]}
        >
          <Input.TextArea
            rows={3}
            placeholder="Mô tả ngắn về khóa học, mục tiêu, đối tượng..."
            showCount
            maxLength={2000}
          />
        </Form.Item>

        <Form.Item
          name="thumbnailUrl"
          label="Ảnh bìa"
          rules={[
            {
              type: 'url',
              message: 'URL không hợp lệ (phải bắt đầu bằng http/https)',
            },
          ]}
        >
          <MediaUploadField accept="image" folder="elearningJP/courses/thumbnails" />
        </Form.Item>

        {/* {isEdit && (
          <Form.Item label="Trạng thái xuất bản">
            <Switch
              checked={course?.published ?? false}
              disabled
              checkedChildren="Đã xuất bản"
              unCheckedChildren="Bản nháp"
            />
            <span className="ml-2 text-xs text-gray-500">
              Dùng nút "Xuất bản / Bản nháp" trong trang chi tiết khoá học.
            </span>
          </Form.Item>
        )} */}
      </Form>
    </Modal>
  )
}
