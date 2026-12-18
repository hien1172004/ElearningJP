import React, { useState } from 'react'
import { Button as AntdButton, Modal, Tag, Tooltip } from 'antd'
import { AlertTriangle, History, RefreshCw, Trash2 } from 'lucide-react'
import { confirmDialog } from '@/components/common/ConfirmModal'
import { EmptyState, LoadingState } from '@/components/common'
import {
  useArchivedLessonDraft,
  useLessonDraftActions,
  useLessonReviewRequestChanges,
  useLessonReviewRequestContent,
} from '@/hooks'
import type { useCourseEditSession } from '@/hooks'
import type {
  LessonContentChanges,
  LessonDraftSnapshot,
  LessonFieldChange,
  LessonItemDiff,
  LessonReviewState,
  LessonSection,
  LessonSectionDiff,
} from '@/types'
import { cn } from '@/utils/cn'

interface LessonDraftPanelProps {
  lessonId: number
  state?: LessonReviewState | null
  admin: boolean
  /**
   * Phiên sửa khóa học của trang ({@code useCourseEditSession}) — bỏ nháp / cập nhật bản mới cần giữ khóa sửa phía mình.
   * "Cập nhật bản mới" khi chưa giữ khóa → tự bắt đầu sửa rồi cập nhật luôn.
   */
  session: ReturnType<typeof useCourseEditSession>
  /** Lý do không bắt đầu sửa được (giống nút "Sửa khóa học") — chặn tự bắt đầu sửa khi cập nhật bản mới. */
  startBlockedReason?: string | null
}

const SECTION_LABEL: Record<string, string> = { KANJI: 'Chữ Hán', VOCABULARY: 'Từ vựng', GRAMMAR: 'Ngữ pháp' }

/**
 * Nháp của phía mình (V65 — giáo viên và quản trị viên sửa 2 bản nháp riêng):
 * - Nháp đã cũ (phía kia vừa đưa bài lên bản học viên) → báo + "Cập nhật bản mới" (nháp hiện tại giữ lại chỉ đọc).
 * - "Bỏ nháp": nháp quay về đúng bản học viên đang học.
 * - "Xem nháp cũ": nội dung nháp được giữ lại ở lần cập nhật bản mới gần nhất, để chép lại phần còn thiếu.
 */
export const LessonDraftPanel: React.FC<LessonDraftPanelProps> = ({ lessonId, state, admin, session, startBlockedReason }) => {
  const { discard, rebase } = useLessonDraftActions(lessonId)
  const [archiveOpen, setArchiveOpen] = useState(false)
  if (!state) return null

  const editing = session.mine
  // Nháp giáo viên đã gửi duyệt → chỉ đọc (nháp ADMIN không bị ảnh hưởng)
  const submitted = !admin && state.reviewStatus === 'PENDING_REVIEW'
  const submittedReason = 'Bài đã gửi duyệt — rút yêu cầu hoặc chờ quản trị viên quyết định trước'
  const blocked = submitted
    ? submittedReason
    : !editing
      ? 'Bấm "Sửa khóa học" để bắt đầu sửa trước'
      : undefined
  // Cập nhật bản mới: chưa trong phiên sửa thì tự bắt đầu sửa — chỉ chặn khi không bắt đầu sửa được
  const rebaseBlocked = submitted
    ? submittedReason
    : editing
      ? undefined
      : startBlockedReason ?? undefined
  const canDiscard = state.hasUnpublishedChanges && state.inPublishedVersion
  if (!state.outdated && !canDiscard && !state.hasArchivedDraft) return null

  const handleRebase = async () => {
    const ok = await confirmDialog({
      title: 'Cập nhật bản mới?',
      content:
        'Nháp hiện tại được giữ lại ở chế độ chỉ đọc ("Xem nháp cũ"); nháp mới lấy đúng bản học viên đang học. ' +
        'Bạn tự chép lại phần còn thiếu từ nháp cũ. Nháp cũ trước đó (nếu có) sẽ bị thay.' +
        (editing ? '' : ' Thao tác này sẽ bắt đầu phiên sửa khóa học của bạn (bấm "Xong" khi sửa xong).'),
      okText: 'Cập nhật bản mới',
      cancelText: 'Hủy',
    })
    if (!ok) return
    if (!session.mine) {
      try {
        await session.start.mutateAsync()
      } catch {
        return // start đã báo lỗi
      }
    }
    rebase.mutate()
  }

  const handleDiscard = async () => {
    const ok = await confirmDialog({
      title: 'Bỏ nháp của bài này?',
      content: `Mọi thay đổi chưa đưa lên bản học viên của ${admin ? 'quản trị viên' : 'giáo viên'} trong bài bị xóa, `
        + 'bài quay về đúng bản học viên đang học. Không khôi phục được.',
      okText: 'Bỏ nháp',
      cancelText: 'Hủy',
      danger: true,
    })
    if (ok) discard.mutate()
  }

  return (
    <div className="space-y-2">
      {state.outdated && (
        <div role="alert" className="rounded-lg border border-orange-200 bg-orange-50/70 px-3 py-2 text-sm text-orange-800 flex flex-wrap items-center gap-2">
          <AlertTriangle className="w-4 h-4 shrink-0" />
          <p className="flex-1 min-w-60">
            <strong>Bản học viên đang học đã thay đổi</strong> sau khi bản nháp này được tạo
            ({admin ? 'giáo viên vừa được duyệt bài' : 'quản trị viên vừa lưu bài'}). Cần cập nhật bản mới trước khi{' '}
            {admin ? 'lưu bài' : 'gửi duyệt'}.
          </p>
          <Tooltip title={rebaseBlocked}>
            <AntdButton
              size="small"
              type="primary"
              icon={<RefreshCw className="w-3.5 h-3.5" />}
              disabled={!!rebaseBlocked}
              loading={rebase.isPending || session.start.isPending}
              onClick={handleRebase}
            >
              Cập nhật bản mới
            </AntdButton>
          </Tooltip>
        </div>
      )}
      {(canDiscard || state.hasArchivedDraft) && (
        <div className="flex flex-wrap items-center justify-end gap-2">
          {state.hasArchivedDraft && (
            <AntdButton size="small" icon={<History className="w-3.5 h-3.5" />} onClick={() => setArchiveOpen(true)}>
              Xem nháp cũ
            </AntdButton>
          )}
          {canDiscard && (
            <Tooltip title={blocked}>
              <AntdButton
                size="small"
                danger
                icon={<Trash2 className="w-3.5 h-3.5" />}
                disabled={!!blocked}
                loading={discard.isPending}
                onClick={handleDiscard}
              >
                Bỏ nháp
              </AntdButton>
            </Tooltip>
          )}
        </div>
      )}
      <ArchivedDraftModal lessonId={lessonId} open={archiveOpen} onClose={() => setArchiveOpen(false)} />
    </div>
  )
}

/** Nội dung nháp cũ chỉ đọc — liệt kê theo nhóm để chép lại. */
const ArchivedDraftModal: React.FC<{ lessonId: number; open: boolean; onClose: () => void }> = ({ lessonId, open, onClose }) => {
  const { data, isLoading, isError } = useArchivedLessonDraft(lessonId, open)
  return (
    <Modal open={open} onCancel={onClose} footer={null} width={720} title="Nháp cũ (chỉ đọc)" destroyOnHidden>
      {isLoading ? (
        <LoadingState message="Đang tải nháp cũ..." />
      ) : isError || !data ? (
        <EmptyState title="Không tải được nháp cũ" />
      ) : (
        <LessonSnapshotContent
          draft={data}
          hint="Mở song song trang soạn bài để chép lại phần cần giữ. Nháp cũ không sửa được và bị thay ở lần cập nhật bản mới kế tiếp."
        />
      )}
    </Modal>
  )
}

/**
 * ADMIN xem bản giáo viên đã gửi duyệt (chỉ đọc) — đúng nội dung sẽ lên bản học viên khi duyệt. ADMIN không đọc được
 * nháp đang soạn của giáo viên (V65/V66). Mục thêm / sửa / bỏ so với bản học viên lúc gửi được tô màu.
 */
export const SubmittedLessonModal: React.FC<{
  requestId?: number | null
  title?: string
  open: boolean
  onClose: () => void
}> = ({ requestId, title, open, onClose }) => {
  const { data, isLoading, isError } = useLessonReviewRequestContent(requestId, open)
  const changes = useLessonReviewRequestChanges(requestId, open)
  return (
    <Modal open={open} onCancel={onClose} footer={null} width={720} destroyOnHidden
      title={title ? `Bản giáo viên gửi duyệt — ${title}` : 'Bản giáo viên gửi duyệt'}>
      {isLoading || changes.isLoading ? (
        <LoadingState message="Đang tải bản đã gửi..." />
      ) : isError || !data ? (
        <EmptyState title="Không tải được bản đã gửi" />
      ) : (
        <LessonSnapshotContent
          draft={data}
          changes={changes.data ?? null}
          changesError={changes.isError}
          hint="Duyệt sẽ đưa đúng nội dung này lên bản học viên đang học."
        />
      )}
    </Modal>
  )
}

/** Kiểu hiển thị theo trạng thái thay đổi (nền mờ để dùng được ở cả giao diện sáng / tối). */
const DIFF_STYLE: Record<'ADDED' | 'MODIFIED' | 'REMOVED', { text: string; tag: string; row: string }> = {
  ADDED: { text: 'Mới', tag: 'green', row: 'bg-emerald-500/10 border-l-2 border-emerald-500' },
  MODIFIED: { text: 'Đã sửa', tag: 'gold', row: 'bg-amber-500/10 border-l-2 border-amber-500' },
  REMOVED: { text: 'Đã bỏ', tag: 'red', row: 'bg-red-500/10 border-l-2 border-red-400' },
}

/** Tên trường (theo DTO BE) → nhãn tiếng Việt. Trường lạ hiển thị nguyên tên. */
const FIELD_LABEL: Record<string, string> = {
  title: 'Tiêu đề',
  description: 'Mô tả',
  note: 'Ghi chú',
  imageUrl: 'Ảnh',
  jlptLevel: 'Cấp JLPT',
  romaji: 'Romaji',
  hanViet: 'Hán Việt',
  meaningVi: 'Nghĩa',
  meaningEn: 'Nghĩa tiếng Anh',
  // Từ vựng
  word: 'Từ',
  hiragana: 'Hiragana',
  partOfSpeech: 'Từ loại',
  customHiragana: 'Cách đọc riêng của bài',
  customRomaji: 'Romaji riêng của bài',
  customAudioUrl: 'Âm thanh riêng của bài',
  customMeaning: 'Nghĩa riêng của bài',
  examples: 'Ví dụ',
  // Chữ Hán
  character: 'Chữ',
  strokeCount: 'Số nét',
  onyomi: 'Âm On',
  kunyomi: 'Âm Kun',
  radicals: 'Bộ thủ',
  relatedVocabulary: 'Từ liên quan',
  // Ngữ pháp
  structure: 'Cấu trúc',
  usageNotes: 'Cách dùng',
  customStructure: 'Cấu trúc riêng của bài',
  // Quiz
  questionText: 'Câu hỏi',
  questionType: 'Dạng câu hỏi',
  explanation: 'Giải thích',
  options: 'Đáp án',
  matchingData: 'Dữ liệu nối cặp',
  correctTextAnswer: 'Đáp án đúng',
  passingScorePercent: 'Điểm đạt (%)',
  // Luyện nói
  minTurns: 'Số lượt tối thiểu',
  topicId: 'Chủ đề',
  userRole: 'Vai người học',
  aiRole: 'Vai AI',
  tasks: 'Nhiệm vụ',
  sampleDialogue: 'Hội thoại mẫu',
  vocabulary: 'Từ vựng',
  grammar: 'Ngữ pháp',
  tips: 'Gợi ý',
}

const formatTime = (iso?: string | null) => (iso ? new Date(iso).toLocaleString('vi-VN') : '')

/** Mục chưa bỏ, tra theo id (mục REMOVED không có ở bản gửi nên hiển thị riêng). */
const diffById = (items?: LessonItemDiff[] | null) =>
  new Map((items ?? []).filter((i) => i.id != null && i.status !== 'REMOVED').map((i) => [i.id as number, i]))

const removedOf = (items?: LessonItemDiff[] | null) => (items ?? []).filter((i) => i.status === 'REMOVED')

const FieldChanges: React.FC<{ fields: LessonFieldChange[] }> = ({ fields }) =>
  fields.length === 0 ? null : (
    <ul className="mt-1 space-y-0.5 text-xs text-gray-600 no-underline">
      {fields.map((f) => (
        <li key={f.field} className="break-words">
          <span className="font-medium text-gray-700">{FIELD_LABEL[f.field] ?? f.field}:</span>{' '}
          {f.structural ? (
            <span className="italic">có thay đổi</span>
          ) : (
            <>
              <del className="text-red-600">{f.oldValue ?? '(trống)'}</del>
              {' → '}
              <span className="text-emerald-700 font-medium">{f.newValue ?? '(trống)'}</span>
            </>
          )}
        </li>
      ))}
    </ul>
  )

/** Một dòng nội dung; có diff thì tô màu + nhãn trạng thái, mục sửa kèm từng trường cũ → mới. */
const DiffRow: React.FC<{ text: string; diff?: LessonItemDiff | null }> = ({ text, diff }) => {
  const style = diff && diff.status !== 'UNCHANGED' ? DIFF_STYLE[diff.status] : null
  if (!style) return <li>{text}</li>
  return (
    <li className={cn('rounded-r px-1.5 py-0.5', style.row)}>
      <span className={cn(diff?.status === 'REMOVED' && 'line-through text-gray-500')}>{text}</span>
      <Tag color={style.tag} className="rounded-md !ml-2 !mr-0 align-middle text-[11px] leading-4">{style.text}</Tag>
      {diff?.status === 'MODIFIED' && <FieldChanges fields={diff.fields} />}
    </li>
  )
}

const RemovedRows: React.FC<{ items: LessonItemDiff[] }> = ({ items }) => (
  <>
    {items.map((d, i) => (
      <DiffRow key={`removed-${d.id ?? i}`} text={d.label ?? `Mục #${d.id ?? i + 1}`} diff={d} />
    ))}
  </>
)

const StatusTag: React.FC<{ status?: LessonSectionDiff['status'] | null; reordered?: boolean }> = ({ status, reordered }) => (
  <>
    {status && status !== 'UNCHANGED' && (
      <Tag color={DIFF_STYLE[status].tag} className="rounded-md !m-0">{status === 'MODIFIED' ? 'Có sửa' : DIFF_STYLE[status].text}</Tag>
    )}
    {reordered && <Tag className="rounded-md !m-0">Đổi thứ tự</Tag>}
  </>
)

/** Tóm tắt cấu trúc bài: "3 phần · 12 từ vựng · Quiz 5 câu · 2 hội thoại" (bỏ mục bằng 0). */
const lessonStructureSummary = (draft: LessonDraftSnapshot): string => {
  const sections = draft.sections ?? []
  const count = (pick: (s: LessonSection) => unknown[] | undefined) =>
    sections.reduce((sum, s) => sum + (pick(s)?.length ?? 0), 0)
  const questions = draft.quiz?.questions?.length ?? 0
  const parts = [
    sections.length > 0 && `${sections.length} phần`,
    count((s) => s.kanjiItems) > 0 && `${count((s) => s.kanjiItems)} chữ Hán`,
    count((s) => s.vocabularyItems) > 0 && `${count((s) => s.vocabularyItems)} từ vựng`,
    count((s) => s.grammarItems) > 0 && `${count((s) => s.grammarItems)} ngữ pháp`,
    questions > 0 && `Quiz ${questions} câu`,
    (draft.speaking?.length ?? 0) > 0 && `${draft.speaking?.length} hội thoại`,
  ]
  return parts.filter(Boolean).join(' · ')
}

/** Đầu modal: so với phiên bản nào, chú giải màu, tên bài đổi. Bài mới: banner xanh + tóm tắt cấu trúc thay cho tô từng dòng. */
const ChangesSummary: React.FC<{ changes: LessonContentChanges; draft: LessonDraftSnapshot }> = ({ changes, draft }) => {
  if (changes.newLesson) {
    const structure = lessonStructureSummary(draft)
    return (
      <div className="rounded-lg border border-emerald-200 bg-emerald-50 px-3 py-2 space-y-1 text-xs text-emerald-800">
        <p className="flex flex-wrap items-center gap-2">
          <Tag color="green" className="rounded-md !m-0">Bài mới</Tag>
          Chưa có ở bản học viên lúc gửi — toàn bộ nội dung là mới.
        </p>
        {structure && <p className="font-medium">{structure}</p>}
      </div>
    )
  }
  return (
    <div className="rounded-lg border border-gray-200 px-3 py-2 space-y-1.5 text-xs text-gray-600">
      <p>
        {`So với phiên bản ${changes.baseVersionNo ?? '?'} học viên đang học lúc gửi`
          + (changes.basePublishedAt ? ` (duyệt lúc ${formatTime(changes.basePublishedAt)})` : '')
          + (changes.hasChanges ? '.' : ': không có thay đổi.')}
      </p>
      {changes.hasChanges && (
        <div className="flex flex-wrap items-center gap-1.5">
          {(['ADDED', 'MODIFIED', 'REMOVED'] as const).map((s) => (
            <span key={s} className={cn('rounded-r px-1.5', DIFF_STYLE[s].row)}>{DIFF_STYLE[s].text}</span>
          ))}
        </div>
      )}
      {changes.lessonFields.length > 0 && <FieldChanges fields={changes.lessonFields} />}
    </div>
  )
}

const LessonSnapshotContent: React.FC<{
  draft: LessonDraftSnapshot
  hint: string
  /** Có thì tô màu mục thêm / sửa / bỏ; bài mới không tô từng dòng (đầu modal đã báo toàn bộ là mới). */
  changes?: LessonContentChanges | null
  changesError?: boolean
}> = ({ draft, hint, changes, changesError }) => {
  const sections = draft.sections ?? []
  const questions = draft.quiz?.questions ?? []
  const speaking = draft.speaking ?? []
  const diff = changes && !changes.newLesson ? changes : null
  const sectionDiffs = new Map((diff?.sections ?? []).map((s) => [s.sectionId, s]))
  const removedSections = (diff?.sections ?? []).filter((s) => s.status === 'REMOVED')
  const questionDiffs = diffById(diff?.quiz?.questions)
  const removedQuestions = removedOf(diff?.quiz?.questions)
  const speakingDiffs = diffById(diff?.speaking)
  const removedSpeaking = removedOf(diff?.speaking)

  if (sections.length === 0 && questions.length === 0 && speaking.length === 0
    && removedSections.length === 0 && removedQuestions.length === 0 && removedSpeaking.length === 0) {
    return <EmptyState title="Không có nội dung" />
  }
  return (
    <div className="space-y-4 max-h-[60vh] overflow-y-auto pr-1">
      <p className="text-xs text-gray-500">{hint}</p>
      {changes && <ChangesSummary changes={changes} draft={draft} />}
      {changesError && <p className="text-xs text-orange-700">Không tải được phần so sánh thay đổi — đang hiện toàn bộ nội dung.</p>}
      {sections.map((s, i) => (
        <SectionBlock key={s.id ?? i} section={s} diff={sectionDiffs.get(s.id)} />
      ))}
      {removedSections.map((s) => (
        <div key={`removed-section-${s.sectionId}`} className="space-y-1">
          <p className="text-sm font-semibold text-gray-500 flex items-center gap-2">
            <Tag className="rounded-md !m-0">{SECTION_LABEL[s.sectionType] ?? s.sectionType}</Tag>
            <span className="line-through">{s.title}</span>
            <StatusTag status={s.status} />
          </p>
          <ul className="list-disc pl-5 text-sm text-gray-700 space-y-0.5">
            <RemovedRows items={s.items} />
          </ul>
        </div>
      ))}
      {(questions.length > 0 || removedQuestions.length > 0) && (
        <div className="space-y-1">
          <p className="text-sm font-semibold text-gray-800 flex flex-wrap items-center gap-2">
            Quiz{draft.quiz?.title ? ` — ${draft.quiz.title}` : ''}
            <StatusTag status={diff?.quiz?.status} reordered={diff?.quiz?.reordered} />
          </p>
          {diff?.quiz && <FieldChanges fields={diff.quiz.fields} />}
          <ol className="list-decimal pl-5 text-sm text-gray-700 space-y-0.5">
            {questions.map((q, i) => (
              <DiffRow key={q.id ?? i} text={q.questionText ?? ''} diff={q.id != null ? questionDiffs.get(q.id) : null} />
            ))}
            <RemovedRows items={removedQuestions} />
          </ol>
        </div>
      )}
      {(speaking.length > 0 || removedSpeaking.length > 0) && (
        <div className="space-y-1">
          <p className="text-sm font-semibold text-gray-800">Hội thoại</p>
          <ul className="list-disc pl-5 text-sm text-gray-700 space-y-0.5">
            {speaking.map((sp, i) => (
              <DiffRow
                key={sp.scenarioId ?? i}
                text={sp.title || `Kịch bản #${sp.scenarioId}`}
                diff={sp.scenarioId != null ? speakingDiffs.get(sp.scenarioId) : null}
              />
            ))}
            <RemovedRows items={removedSpeaking} />
          </ul>
        </div>
      )}
    </div>
  )
}

const SectionBlock: React.FC<{ section: LessonSection; diff?: LessonSectionDiff | null }> = ({ section, diff }) => {
  const rows: { id: number; text: string }[] = [
    ...(section.kanjiItems ?? []).map((k) => ({ id: k.id, text: [k.character, k.meaningVi].filter(Boolean).join(' — ') })),
    // Nghĩa học viên thấy (nghĩa riêng của bài nếu có) — khớp nhãn mục bị bỏ do BE tạo
    ...(section.vocabularyItems ?? []).map((v) => ({
      id: v.id,
      text: [v.word, v.displayMeaning ?? v.meaningVi].filter(Boolean).join(' — '),
    })),
    ...(section.grammarItems ?? []).map((g) => ({
      id: g.id,
      text: [g.title, g.displayMeaning ?? g.meaningVi].filter(Boolean).join(' — '),
    })),
  ]
  const itemDiffs = diffById(diff?.items)
  const removed = removedOf(diff?.items)
  return (
    <div className="space-y-1">
      <p className="text-sm font-semibold text-gray-800 flex flex-wrap items-center gap-2">
        <Tag className="rounded-md !m-0">{SECTION_LABEL[section.sectionType] ?? section.sectionType}</Tag>
        {section.title}
        <StatusTag status={diff?.status} reordered={diff?.reordered} />
      </p>
      {diff && <FieldChanges fields={diff.fields} />}
      {rows.length === 0 && removed.length === 0 ? (
        <p className="text-xs text-gray-400">Chưa có mục nào</p>
      ) : (
        <ul className="list-disc pl-5 text-sm text-gray-700 space-y-0.5">
          {rows.map((r, i) => (
            <DiffRow key={r.id ?? i} text={r.text} diff={itemDiffs.get(r.id)} />
          ))}
          <RemovedRows items={removed} />
        </ul>
      )}
    </div>
  )
}
