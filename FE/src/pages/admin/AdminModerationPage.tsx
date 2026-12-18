import React, { useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { ShieldAlert } from 'lucide-react'
import { Button as AntdButton, Input, Modal, Pagination, Select } from 'antd'
import { toast } from 'sonner'
import { LoadingState, EmptyState, SearchInput, confirmDialog, FilterBar } from '@/components/common'
import { ModerationItemCard, TARGET_TYPE_LABELS } from '@/components/admin'
import {
  useModerationAction,
  useModerationBrowse,
  useModerationQueue,
} from '@/hooks'
import { extractErrorMessage, useResolveCommentLink } from '@/hooks/useComments'
import { useAuthStore } from '@/stores'
import { isAdmin } from '@/utils/roles'
import type {
  CommentTargetType,
  ModerationAction,
  ModerationItem,
  ModerationReportStatus,
  PageResponse,
} from '@/types'

const PAGE_SIZE = 10
const MAX_NOTE_LENGTH = 300

type TabKey = 'open' | 'handled' | 'browse'

/** Danh sách thẻ + phân trang + 3 trạng thái tải / rỗng / lỗi. */
const ItemList: React.FC<{
  data?: PageResponse<ModerationItem>
  isLoading: boolean
  isError: boolean
  onRetry: () => void
  page: number
  onPageChange: (page: number) => void
  emptyTitle: string
  emptyDescription: string
  showDismiss?: boolean
  busyKey: string | null
  onAction: (item: ModerationItem, action: ModerationAction) => void
  onOpen: (item: ModerationItem) => void
}> = ({
  data,
  isLoading,
  isError,
  onRetry,
  page,
  onPageChange,
  emptyTitle,
  emptyDescription,
  showDismiss,
  busyKey,
  onAction,
  onOpen,
}) => {
    if (isLoading) return <LoadingState message="Đang tải..." />
    if (isError) {
      return (
        <EmptyState
          icon={<ShieldAlert className="w-10 h-10 text-rose-400" />}
          title="Không tải được dữ liệu"
          description="Kiểm tra kết nối hoặc quyền truy cập rồi thử lại."
          action={<AntdButton onClick={onRetry}>Thử lại</AntdButton>}
          card
        />
      )
    }
    const items = data?.items ?? data?.content ?? []
    if (items.length === 0) {
      return (
        <EmptyState
          icon={<ShieldAlert className="w-10 h-10 text-slate-300" />}
          title={emptyTitle}
          description={emptyDescription}
          card
        />
      )
    }
    return (
      <div className="space-y-3">
        {items.map((item) => (
          <ModerationItemCard
            key={`${item.kind}-${item.id}`}
            item={item}
            showDismiss={showDismiss}
            busy={busyKey === `${item.kind}-${item.id}`}
            onAction={onAction}
            onOpen={onOpen}
          />
        ))}
        {(data?.totalPages ?? 0) > 1 && (
          <div className="flex justify-center pt-2">
            <Pagination
              current={page}
              pageSize={PAGE_SIZE}
              total={data?.totalElements ?? 0}
              onChange={onPageChange}
              showSizeChanger={false}
            />
          </div>
        )}
      </div>
    )
  }

export const AdminModerationPage: React.FC = () => {
  const navigate = useNavigate()
  const admin = isAdmin(useAuthStore((s) => s.user))
  const resolveCommentLink = useResolveCommentLink()

  // Vào trang mặc định ở chế độ tra cứu; số báo cáo chờ xử lý hiện badge trên lựa chọn "Chờ xử lý"
  const [tab, setTab] = useState<TabKey>('browse')
  // Từ khóa dùng chung cho cả 3 chế độ (nội dung, tên hoặc email người viết) — đổi chế độ vẫn giữ
  const [keywordInput, setKeywordInput] = useState('')
  const [keyword, setKeyword] = useState('')
  const [openPage, setOpenPage] = useState(1)
  const [handledStatus, setHandledStatus] = useState<Exclude<ModerationReportStatus, 'OPEN'>>('RESOLVED')
  const [handledPage, setHandledPage] = useState(1)

  const [browseStatus, setBrowseStatus] = useState<'VISIBLE' | 'HIDDEN' | undefined>()
  const [targetType, setTargetType] = useState<CommentTargetType | undefined>()
  const [browsePage, setBrowsePage] = useState(1)

  const handleSearch = (v: string) => {
    setKeyword(v)
    setOpenPage(1)
    setHandledPage(1)
    setBrowsePage(1)
  }

  // Hộp thoại nhập ghi chú khi ẩn (kiểm duyệt chỉ ẩn, không xóa)
  const [pending, setPending] = useState<{ item: ModerationItem; action: 'hide' } | null>(null)
  const [note, setNote] = useState('')

  const openQueue = useModerationQueue({
    status: 'OPEN',
    keyword: keyword || undefined,
    page: openPage,
    size: PAGE_SIZE,
  })
  // Số báo cáo chờ xử lý trên nhãn chế độ: luôn là tổng (không theo từ khóa). Chưa tìm + trang 1 → trùng
  // query với openQueue nên không gọi thêm
  const openTotal = useModerationQueue({ status: 'OPEN', page: 1, size: PAGE_SIZE })
  const handledQueue = useModerationQueue({
    status: handledStatus,
    keyword: keyword || undefined,
    page: handledPage,
    size: PAGE_SIZE,
  })
  // Tra cứu gộp cả bình luận gốc lẫn trả lời (không lọc theo loại)
  const browse = useModerationBrowse({
    status: browseStatus,
    targetType,
    keyword: keyword || undefined,
    page: browsePage,
    size: PAGE_SIZE,
  })
  const moderate = useModerationAction()
  const busyKey =
    moderate.isPending && moderate.variables ? `${moderate.variables.kind}-${moderate.variables.id}` : null

  const runAction = (item: ModerationItem, action: ModerationAction, actionNote?: string) =>
    moderate.mutate(
      { kind: item.kind, id: item.id, action, note: actionNote },
      { onSuccess: () => setPending(null) },
    )

  const handleAction = async (item: ModerationItem, action: ModerationAction) => {
    if (action === 'hide') {
      setNote('')
      setPending({ item, action })
      return
    }
    if (action === 'dismiss') {
      const ok = await confirmDialog({
        title: 'Đánh dấu không vi phạm?',
        content: 'Các báo cáo đang mở của nội dung này sẽ được đóng, nội dung vẫn hiển thị bình thường.',
        okText: 'Không vi phạm',
      })
      if (!ok) return
    }
    runAction(item, action)
  }

  const handleOpen = async (item: ModerationItem) => {
    try {
      const link = await resolveCommentLink(item.commentId, item.kind === 'REPLY' ? item.id : null)
      if (link) navigate(link)
      else toast.error('Không mở được vị trí bình luận.')
    } catch (err) {
      toast.error(extractErrorMessage(err, 'Bình luận không còn hiển thị.'))
    }
  }

  const listProps = { busyKey, onAction: handleAction, onOpen: handleOpen }
  const openCount = openTotal.data?.totalElements ?? 0

  return (
    <div className="max-w-5xl mx-auto px-4 py-6 space-y-5">

      {/* Thanh bộ lọc: chế độ xem + ô tìm kiếm dùng chung (cố định vị trí) + bộ lọc riêng của từng chế độ */}
      <FilterBar>
        <Select<TabKey>
          value={tab}
          onChange={setTab}
          options={[
            {
              value: 'open',
              label: (
                <span className="inline-flex items-center gap-1.5">
                  Chờ xử lý
                  {openCount > 0 && (
                    <span
                      className="inline-flex items-center justify-center min-w-5 h-5 px-1.5 rounded-full bg-rose-500 text-white text-[11px] font-semibold leading-none tabular-nums"
                      aria-label={`${openCount} báo cáo chờ xử lý`}
                    >
                      {openCount > 99 ? '99+' : openCount}
                    </span>
                  )}
                </span>
              ),
            },
            { value: 'handled', label: 'Đã xử lý' },
            { value: 'browse', label: 'Tra cứu bình luận' },
          ]}
          className="md:w-48"
          aria-label="Chế độ xem"
        />
        <SearchInput
          placeholder="Nội dung, tên hoặc email người viết"
          value={keywordInput}
          onChange={setKeywordInput}
          onSearch={handleSearch}
          className="md:flex-1 md:min-w-60"
        />
        {tab === 'handled' && (
          <Select<Exclude<ModerationReportStatus, 'OPEN'>>
            value={handledStatus}
            onChange={(v) => {
              setHandledStatus(v)
              setHandledPage(1)
            }}
            options={[
              { label: 'Đã ẩn', value: 'RESOLVED' },
              { label: 'Không vi phạm', value: 'REJECTED' },
            ]}
            className="md:w-44"
            aria-label="Kết quả xử lý"
          />
        )}
        {tab === 'browse' && (
          <>
            <Select
              allowClear
              placeholder="Mọi trạng thái"
              value={browseStatus}
              onChange={(v?: 'VISIBLE' | 'HIDDEN') => {
                setBrowseStatus(v)
                setBrowsePage(1)
              }}
              options={[
                { value: 'VISIBLE', label: 'Đang hiển thị' },
                { value: 'HIDDEN', label: 'Đã ẩn' },
              ]}
              className="md:w-44"
              aria-label="Lọc theo trạng thái"
            />
            {/* Giáo viên chỉ kiểm duyệt bình luận bài học → không cần lọc loại nội dung */}
            {admin && (
              <Select
                allowClear
                placeholder="Mọi loại nội dung"
                value={targetType}
                onChange={(v?: CommentTargetType) => {
                  setTargetType(v)
                  setBrowsePage(1)
                }}
                options={(Object.keys(TARGET_TYPE_LABELS) as CommentTargetType[]).map((t) => ({
                  value: t,
                  label: TARGET_TYPE_LABELS[t],
                }))}
                className="md:w-44"
                aria-label="Lọc theo loại nội dung"
              />
            )}
          </>
        )}
      </FilterBar>

      {tab === 'open' ? (
        <ItemList
          {...listProps}
          data={openQueue.data}
          isLoading={openQueue.isLoading}
          isError={openQueue.isError}
          onRetry={() => void openQueue.refetch()}
          page={openPage}
          onPageChange={setOpenPage}
          showDismiss
          emptyTitle={keyword ? 'Không có báo cáo phù hợp' : 'Không có báo cáo nào đang chờ'}
          emptyDescription={
            keyword
              ? 'Thử đổi từ khóa tìm kiếm.'
              : 'Khi người dùng báo cáo bình luận vi phạm, chúng sẽ xuất hiện ở đây.'
          }
        />
      ) : tab === 'handled' ? (
        <ItemList
          {...listProps}
          data={handledQueue.data}
          isLoading={handledQueue.isLoading}
          isError={handledQueue.isError}
          onRetry={() => void handledQueue.refetch()}
          page={handledPage}
          onPageChange={setHandledPage}
          emptyTitle={keyword ? 'Không có báo cáo phù hợp' : 'Chưa có báo cáo nào đã xử lý'}
          emptyDescription={keyword ? 'Thử đổi từ khóa tìm kiếm.' : 'Lịch sử các báo cáo đã xử lý sẽ hiện ở đây.'}
        />
      ) : (
        <ItemList
          {...listProps}
          data={browse.data}
          isLoading={browse.isLoading}
          isError={browse.isError}
          onRetry={() => void browse.refetch()}
          page={browsePage}
          onPageChange={setBrowsePage}
          emptyTitle="Không có bình luận phù hợp"
          emptyDescription="Thử đổi từ khóa hoặc bộ lọc."
        />
      )}

      <Modal
        open={!!pending}
        title="Ẩn nội dung này?"
        okText="Ẩn"
        cancelText="Huỷ"
        confirmLoading={moderate.isPending}
        onOk={() => pending && runAction(pending.item, pending.action, note.trim() || undefined)}
        onCancel={() => setPending(null)}
        centered
        destroyOnHidden
      >
        <p className="text-sm text-slate-600 mb-3">
          Nội dung sẽ bị gỡ khỏi trang công khai, có thể khôi phục lại sau. Người viết sẽ nhận được thông báo.
        </p>
        <Input.TextArea
          value={note}
          onChange={(e) => setNote(e.target.value)}
          placeholder="Lý do gửi kèm thông báo cho người viết"
          maxLength={MAX_NOTE_LENGTH}
          showCount
          autoSize={{ minRows: 2, maxRows: 4 }}
        />
      </Modal>
    </div>
  )
}
