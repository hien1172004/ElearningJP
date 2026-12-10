import React, { useCallback, useEffect, useRef, useState } from 'react'
import { useLocation } from 'react-router-dom'
import { createPortal } from 'react-dom'
import { toast } from 'sonner'
import { Plus, Volume2, Copy, Check, ChevronRight, Loader2 } from 'lucide-react'
import { dictionaryService } from '@/services/dictionary.service'
import { AddWordToNotebookModal, type AddWordTargetData } from '@/components/notebook/AddWordToNotebookModal'
import { DictionaryWordDetailModal } from './DictionaryWordDetailModal'
import { useAuthStore, useAuthModalStore } from '@/stores'
import { useRecordLookup } from '@/hooks/useRecordLookup'
import { playSmartAudio } from '@/utils/speech'
import type { QuickLookupItem } from '@/types/dictionary.types'

/** Chỉ kích hoạt khi chuỗi bôi đen có ít nhất 1 ký tự tiếng Nhật (Hiragana / Katakana / Kanji kể cả Ext B). */
const HAS_JAPANESE_RE = /[\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Han}]/u
/** Loại bỏ dấu câu / ngoặc ở hai đầu chuỗi bôi đen. */
const TRIM_PUNCT_RE =
  /^[\s「」『』()（）【】[\]、。・！？,.!?"'…]+|[\s「」『』()（）【】[\]、。・！？,.!?"'…]+$/g

const MAX_SELECTION_LENGTH = 15
const POPOVER_WIDTH = 328
const MAX_CACHE_ENTRIES = 200

/** Cache kết quả theo từ khóa trong phiên (có giới hạn) để bôi đen lại cùng từ không gọi lại mạng. */
const lookupCache = new Map<string, QuickLookupItem[]>()

const setCacheEntry = (key: string, value: QuickLookupItem[]) => {
  if (lookupCache.size >= MAX_CACHE_ENTRIES) {
    const oldestKey = lookupCache.keys().next().value
    if (oldestKey !== undefined) lookupCache.delete(oldestKey)
  }
  lookupCache.set(key, value)
}

interface PopoverPosition {
  left: number
  top: number
  placeAbove: boolean
}

const isRouteDisabled = (pathname: string): boolean => {
  if (pathname.startsWith('/admin') || pathname.startsWith('/teacher')) return true
  if (pathname.includes('/taking/')) return true
  if (pathname.includes('/notebooks/') && pathname.includes('/review')) return true
  if (pathname === '/srs') return true
  return false
}

const isEditableOrExcludedTarget = (node: Node | null): boolean => {
  const el = node instanceof HTMLElement ? node : node?.parentElement
  if (!el) return false
  if (el.isContentEditable) return true
  if (el.closest('input, textarea, select')) return true
  if (el.closest('[data-quick-lookup-popover="true"]')) return true
  if (el.closest('.ant-modal-wrap, .ant-drawer, [role="dialog"], [aria-modal="true"]')) return true
  return false
}

export const QuickLookupPopover: React.FC = () => {
  const location = useLocation()
  const isAuthenticated = useAuthStore((s) => s.isAuthenticated)
  const openLogin = useAuthModalStore((s) => s.openLogin)
  const recordLookup = useRecordLookup()

  const [open, setOpen] = useState(false)
  const [queryText, setQueryText] = useState('')
  const [position, setPosition] = useState<PopoverPosition>({ left: 0, top: 0, placeAbove: false })
  const [loading, setLoading] = useState(false)
  const [results, setResults] = useState<QuickLookupItem[]>([])
  const [activeIndex, setActiveIndex] = useState(0)
  const [copied, setCopied] = useState(false)

  // Modal lưu vào sổ tay
  const [saveModalOpen, setSaveModalOpen] = useState(false)
  const [saveWordData, setSaveWordData] = useState<AddWordTargetData | null>(null)

  // Modal xem chi tiết từ điển (giống cửa sổ "Chi tiết từ ...")
  const [detailModal, setDetailModal] = useState<{
    open: boolean
    word: string
    vocabId?: number
    defaultTab: 'vocab' | 'kanji' | 'grammar'
  }>({ open: false, word: '', defaultTab: 'vocab' })

  const popoverRef = useRef<HTMLDivElement | null>(null)
  const requestIdRef = useRef(0)
  const debounceTimerRef = useRef<number | null>(null)
  const copyTimerRef = useRef<number | null>(null)

  const disabled = isRouteDisabled(location.pathname)

  const closePopover = useCallback(() => {
    requestIdRef.current += 1
    setOpen(false)
    setLoading(false)
    setCopied(false)
  }, [])

  // Hủy request đang chạy & timer khi unmount
  useEffect(() => {
    return () => {
      requestIdRef.current += 1
      if (debounceTimerRef.current !== null) window.clearTimeout(debounceTimerRef.current)
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current)
    }
  }, [])

  // Đóng popup khi đổi trang
  useEffect(() => {
    closePopover()
  }, [location.pathname, closePopover])

  const triggerLookup = useCallback(
    async (text: string, rect: DOMRect) => {
      const reqId = ++requestIdRef.current
      const vw = window.innerWidth
      const vh = window.innerHeight
      const width = Math.min(POPOVER_WIDTH, vw - 24)
      const centerX = rect.left + rect.width / 2
      const left = Math.max(12, Math.min(centerX - width / 2, vw - width - 12))
      const spaceBelow = vh - rect.bottom
      const placeAbove = spaceBelow < 230 && rect.top > 230
      const top = placeAbove ? Math.max(12, rect.top - 10) : Math.min(vh - 12, rect.bottom + 10)

      setQueryText(text)
      setPosition({ left, top, placeAbove })
      setActiveIndex(0)
      setCopied(false)
      setOpen(true)

      const cached = lookupCache.get(text)
      if (cached) {
        setResults(cached)
        setLoading(false)
        return
      }

      setLoading(true)
      setResults([])

      try {
        const res = await dictionaryService.quickLookup(text)
        if (reqId !== requestIdRef.current) return
        const items = Array.isArray(res?.data) ? res.data : []
        setCacheEntry(text, items)
        setResults(items)

        // Ghi nhận thống kê tra cứu nếu tìm thấy trong từ điển (bỏ qua bản dịch tự động)
        if (items.length > 0) {
          const first = items[0]
          if (first.id != null) {
            recordLookup({ targetType: 'VOCAB', targetId: first.id })
          } else if (first.word && first.partOfSpeech !== 'AUTO_TRANSLATE') {
            recordLookup({ targetType: 'KANJI', sourceRef: first.word })
          }
        }
      } catch {
        if (reqId !== requestIdRef.current) return
        setResults([])
      } finally {
        if (reqId === requestIdRef.current) {
          setLoading(false)
        }
      }
    },
    [recordLookup],
  )

  useEffect(() => {
    if (disabled) return

    const handleSelectionEnd = (e: MouseEvent | TouchEvent) => {
      // Nếu đang bấm bên trong popup thì bỏ qua
      if (popoverRef.current && e.target instanceof Node && popoverRef.current.contains(e.target)) {
        return
      }

      if (debounceTimerRef.current !== null) {
        window.clearTimeout(debounceTimerRef.current)
      }

      debounceTimerRef.current = window.setTimeout(() => {
        const selection = window.getSelection()
        if (!selection || selection.isCollapsed || selection.rangeCount === 0) {
          return
        }
        if (isEditableOrExcludedTarget(selection.anchorNode) || isEditableOrExcludedTarget(selection.focusNode)) {
          return
        }

        const raw = selection.toString()
        if (!raw || raw.includes('\n')) return

        const clean = raw.trim().replace(TRIM_PUNCT_RE, '').trim()
        if (!clean || clean.length > MAX_SELECTION_LENGTH || !HAS_JAPANESE_RE.test(clean)) {
          return
        }

        const range = selection.getRangeAt(0)
        const rect = range.getBoundingClientRect()
        if (rect.width === 0 && rect.height === 0) return

        void triggerLookup(clean, rect)
      }, 90)
    }

    const handleMouseDown = (e: MouseEvent) => {
      if (popoverRef.current && e.target instanceof Node && popoverRef.current.contains(e.target)) {
        return
      }
      closePopover()
    }

    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        closePopover()
      }
    }

    const handleScroll = (e: Event) => {
      if (popoverRef.current && e.target instanceof Node && popoverRef.current.contains(e.target)) {
        return
      }
      closePopover()
    }

    document.addEventListener('mouseup', handleSelectionEnd)
    document.addEventListener('touchend', handleSelectionEnd)
    document.addEventListener('mousedown', handleMouseDown)
    document.addEventListener('keydown', handleKeyDown)
    window.addEventListener('scroll', handleScroll, true)

    return () => {
      if (debounceTimerRef.current !== null) {
        window.clearTimeout(debounceTimerRef.current)
      }
      document.removeEventListener('mouseup', handleSelectionEnd)
      document.removeEventListener('touchend', handleSelectionEnd)
      document.removeEventListener('mousedown', handleMouseDown)
      document.removeEventListener('keydown', handleKeyDown)
      window.removeEventListener('scroll', handleScroll, true)
    }
  }, [disabled, triggerLookup, closePopover])

  const activeItem = results[activeIndex] ?? results[0] ?? null
  const isAutoTranslate = activeItem?.partOfSpeech === 'AUTO_TRANSLATE'
  const isKanjiFallback = activeItem != null && activeItem.id == null && !isAutoTranslate

  const handleCopy = async () => {
    const textToCopy = activeItem?.word || queryText
    if (!textToCopy) return
    try {
      await navigator.clipboard.writeText(textToCopy)
      setCopied(true)
      toast.success(`Đã sao chép "${textToCopy}"`)
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current)
      copyTimerRef.current = window.setTimeout(() => setCopied(false), 1500)
    } catch {
      toast.error('Không thể sao chép vào clipboard')
    }
  }

  const handleSpeak = () => {
    const textToSpeak = activeItem?.word || queryText
    if (!textToSpeak) return
    playSmartAudio({
      text: textToSpeak,
      audioUrl: activeItem?.audioUrl,
    })
  }

  const handleSaveToNotebook = () => {
    const wordToSave = activeItem?.word || queryText
    if (!wordToSave) return
    if (!isAuthenticated) {
      closePopover()
      openLogin()
      return
    }
    setSaveWordData({
      word: wordToSave,
      reading: activeItem?.hiragana || undefined,
      sinoVietnamese: activeItem?.hanViet || undefined,
      meaning: activeItem?.meaningVi || undefined,
      partOfSpeech: isAutoTranslate ? undefined : activeItem?.partOfSpeech || undefined,
      audioUrl: activeItem?.audioUrl || undefined,
      jlptLevel: activeItem?.jlptLevel || undefined,
      itemType: isKanjiFallback ? 'KANJI' : 'VOCAB',
      vocabularyId: activeItem?.id ?? undefined,
    })
    closePopover()
    setSaveModalOpen(true)
  }

  const handleOpenDetail = () => {
    const targetWord = activeItem?.word || queryText
    if (!targetWord) return
    setDetailModal({
      open: true,
      word: targetWord,
      vocabId: !isKanjiFallback && activeItem?.id != null ? activeItem.id : undefined,
      defaultTab: isKanjiFallback ? 'kanji' : 'vocab',
    })
    closePopover()
  }

  // Tách danh sách nghĩa gọn (tối đa 3 dòng) từ meaningVi
  const meaningLines = activeItem?.meaningVi
    ? activeItem.meaningVi
        .split(/[;；\n]+/)
        .map((s) => s.trim())
        .filter(Boolean)
        .slice(0, 3)
    : []

  const popoverNode =
    open && typeof document !== 'undefined'
      ? createPortal(
          <div
            ref={popoverRef}
            data-quick-lookup-popover="true"
            role="dialog"
            aria-label="Tra cứu nhanh từ điển"
            style={{
              position: 'fixed',
              left: `${position.left}px`,
              top: `${position.top}px`,
              width: `${Math.min(POPOVER_WIDTH, window.innerWidth - 24)}px`,
              transform: position.placeAbove ? 'translateY(-100%)' : undefined,
              zIndex: 1100,
            }}
            className="rounded-xl border border-suna bg-surface text-sumi shadow-xl shadow-sumi/15 overflow-hidden animate-in fade-in zoom-in-95 duration-150"
          >
            {/* Header */}
            <div className="flex items-start justify-between gap-2 px-3.5 pt-3 pb-2 border-b border-suna">
              <div className="min-w-0 flex-1">
                <div className="flex items-baseline gap-2 flex-wrap">
                  <span className="text-lg font-bold text-ai leading-snug break-all">
                    {activeItem?.word || queryText}
                  </span>
                  {activeItem?.jlptLevel && (
                    <span className="text-[10px] font-semibold px-1.5 py-0.5 rounded bg-ai/10 text-ai">
                      {activeItem.jlptLevel}
                    </span>
                  )}
                </div>
                {(activeItem?.hiragana || activeItem?.hanViet) && (
                  <div className="flex items-center gap-2 mt-0.5 text-xs text-sumi/65 flex-wrap">
                    {activeItem.hiragana && activeItem.hiragana !== activeItem.word && (
                      <span>{activeItem.hiragana}</span>
                    )}
                    {activeItem.hanViet && (
                      <span className="uppercase font-medium text-sumi/55">
                        [{activeItem.hanViet}]
                      </span>
                    )}
                  </div>
                )}
              </div>

              {/* Action buttons: +, Audio, Copy */}
              <div className="flex items-center gap-1 shrink-0">
                <button
                  type="button"
                  onClick={handleSaveToNotebook}
                  disabled={loading}
                  title="Thêm vào sổ tay từ vựng"
                  aria-label="Thêm vào sổ tay từ vựng"
                  className="w-7 h-7 rounded-lg border border-suna bg-surface flex items-center justify-center text-sumi/80 hover:text-ai hover:border-ai/40 hover:bg-kamenozoki/60 disabled:opacity-40 transition-colors"
                >
                  <Plus className="w-4 h-4" />
                </button>
                <button
                  type="button"
                  onClick={handleSpeak}
                  title="Nghe phát âm"
                  aria-label="Nghe phát âm"
                  className="w-7 h-7 rounded-lg border border-suna bg-surface flex items-center justify-center text-sumi/80 hover:text-ai hover:border-ai/40 hover:bg-kamenozoki/60 transition-colors"
                >
                  <Volume2 className="w-3.5 h-3.5" />
                </button>
                <button
                  type="button"
                  onClick={() => void handleCopy()}
                  title="Sao chép từ"
                  aria-label="Sao chép từ"
                  className="w-7 h-7 rounded-lg border border-suna bg-surface flex items-center justify-center text-sumi/80 hover:text-ai hover:border-ai/40 hover:bg-kamenozoki/60 transition-colors"
                >
                  {copied ? <Check className="w-3.5 h-3.5 text-emerald-600" /> : <Copy className="w-3.5 h-3.5" />}
                </button>
              </div>
            </div>

            {/* Nếu có nhiều mục khớp (vd từ đồng âm / nhiều cách viết), cho phép chuyển nhanh */}
            {!loading && results.length > 1 && (
              <div className="flex items-center gap-1 px-3.5 pt-2 overflow-x-auto bg-surface">
                {results.slice(0, 4).map((item, idx) => (
                  <button
                    key={`${item.id ?? 'k'}-${item.word}-${idx}`}
                    type="button"
                    onClick={() => setActiveIndex(idx)}
                    className={`px-2 py-0.5 rounded-md text-xs font-medium shrink-0 transition-colors ${
                      idx === activeIndex
                        ? 'bg-ai text-white'
                        : 'bg-suna/60 text-sumi/80 hover:bg-suna'
                    }`}
                  >
                    {item.word}
                  </button>
                ))}
              </div>
            )}

            {/* Body */}
            <div className="px-3.5 py-2.5 min-h-[54px] max-h-[160px] overflow-y-auto bg-surface">
              {loading ? (
                <div className="flex items-center gap-2 text-xs text-sumi/60 py-2">
                  <Loader2 className="w-4 h-4 animate-spin text-ai" />
                  <span>Đang tra từ điển...</span>
                </div>
              ) : activeItem ? (
                isAutoTranslate ? (
                  <p className="text-[13.5px] leading-relaxed text-sumi">{activeItem.meaningVi}</p>
                ) : (
                  <div className="space-y-1">
                    {activeItem.partOfSpeech && (
                      <div className="text-[11px] font-medium text-nibi">
                        {activeItem.partOfSpeech}
                      </div>
                    )}
                    {meaningLines.length > 0 ? (
                      <ol className="space-y-1 text-[13px] leading-snug text-sumi">
                        {meaningLines.map((line, i) => (
                          <li key={i} className="flex gap-1.5">
                            <span className="text-nibi font-medium shrink-0">{i + 1}.</span>
                            <span>{line}</span>
                          </li>
                        ))}
                      </ol>
                    ) : (
                      <p className="text-xs text-nibi">Chưa có giải nghĩa chi tiết.</p>
                    )}
                  </div>
                )
              ) : (
                <p className="text-xs text-sumi/60 py-1">
                  Không tìm thấy từ <span className="font-semibold text-sumi">“{queryText}”</span> trong từ điển.
                </p>
              )}
            </div>

            {/* Footer */}
            <div className="flex items-center justify-between gap-2 px-3.5 py-2 bg-kinari border-t border-suna">
              <span className="text-[11px] italic text-nibi">
                {isAutoTranslate ? 'Bản dịch tự động' : 'Từ điển ElearningJP'}
              </span>

              <button
                type="button"
                onClick={handleOpenDetail}
                className="inline-flex items-center gap-0.5 text-xs font-semibold text-ai hover:text-ai/80 px-2.5 py-1 rounded-lg bg-surface border border-suna hover:border-ai/40 transition-colors"
              >
                <span>Chi tiết</span>
                <ChevronRight className="w-3.5 h-3.5" />
              </button>
            </div>
          </div>,
          document.body,
        )
      : null

  return (
    <>
      {popoverNode}
      <AddWordToNotebookModal
        open={saveModalOpen}
        wordData={saveWordData}
        onClose={() => {
          setSaveModalOpen(false)
          setSaveWordData(null)
        }}
      />
      <DictionaryWordDetailModal
        open={detailModal.open}
        word={detailModal.word}
        vocabId={detailModal.vocabId}
        defaultTab={detailModal.defaultTab}
        onClose={() => setDetailModal((prev) => ({ ...prev, open: false }))}
      />
    </>
  )
}
