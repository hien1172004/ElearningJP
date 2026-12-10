import React, { useCallback, useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import axios, { AxiosError } from 'axios'
import {
  Camera,
  ImagePlus,
  Loader2,
  RotateCcw,
  ScanText,
  Search,
  Sparkles,
  Upload,
  X,
} from 'lucide-react'
import { useBodyScrollLock } from '@/hooks/useBodyScrollLock'
import { aiService, type ImageOcrResponse } from '@/services/ai.service'

const MAX_IMAGE_BYTES = 5 * 1024 * 1024 // 5 MB

interface DictionaryImageOcrModalProps {
  isOpen: boolean
  onClose: () => void
  onSelectKeyword: (keyword: string) => void
}

export const DictionaryImageOcrModal: React.FC<DictionaryImageOcrModalProps> = ({
  isOpen,
  onClose,
  onSelectKeyword,
}) => {
  useBodyScrollLock(isOpen)

  const fileInputRef = useRef<HTMLInputElement | null>(null)
  const cameraInputRef = useRef<HTMLInputElement | null>(null)
  const keywordInputRef = useRef<HTMLInputElement | null>(null)
  const previewUrlRef = useRef<string | null>(null)
  const abortControllerRef = useRef<AbortController | null>(null)
  const requestIdRef = useRef(0)

  const [previewUrl, setPreviewUrl] = useState<string | null>(null)
  const [isDragging, setIsDragging] = useState(false)
  const [isProcessing, setIsProcessing] = useState(false)
  const [result, setResult] = useState<ImageOcrResponse | null>(null)
  const [editableText, setEditableText] = useState('')
  const [errorMessage, setErrorMessage] = useState<string | null>(null)

  const cancelInFlight = useCallback(() => {
    requestIdRef.current += 1
    if (abortControllerRef.current) {
      abortControllerRef.current.abort()
      abortControllerRef.current = null
    }
  }, [])

  const clearPreviewUrl = useCallback(() => {
    if (previewUrlRef.current) {
      URL.revokeObjectURL(previewUrlRef.current)
      previewUrlRef.current = null
    }
  }, [])

  const resetState = useCallback(() => {
    cancelInFlight()
    clearPreviewUrl()
    setPreviewUrl(null)
    setIsDragging(false)
    setIsProcessing(false)
    setResult(null)
    setEditableText('')
    setErrorMessage(null)
    if (fileInputRef.current) fileInputRef.current.value = ''
    if (cameraInputRef.current) cameraInputRef.current.value = ''
  }, [cancelInFlight, clearPreviewUrl])

  useEffect(() => {
    if (isOpen) {
      resetState()
    }
    return () => {
      cancelInFlight()
      clearPreviewUrl()
    }
  }, [isOpen, resetState, cancelInFlight, clearPreviewUrl])

  const processFile = useCallback(
    async (file: File) => {
      if (!file.type.startsWith('image/')) {
        setErrorMessage('Vui lòng chọn tệp hình ảnh hợp lệ (PNG, JPG, WEBP).')
        return
      }
      if (file.size > MAX_IMAGE_BYTES) {
        setErrorMessage('Ảnh vượt quá giới hạn 5MB. Vui lòng chọn ảnh nhỏ hơn.')
        return
      }

      cancelInFlight()
      const currentRequestId = requestIdRef.current
      const controller = new AbortController()
      abortControllerRef.current = controller

      clearPreviewUrl()
      const objectUrl = URL.createObjectURL(file)
      previewUrlRef.current = objectUrl
      setPreviewUrl(objectUrl)
      setErrorMessage(null)
      setResult(null)
      setEditableText('')
      setIsProcessing(true)

      try {
        const res = await aiService.ocrImage(file, controller.signal)
        if (requestIdRef.current !== currentRequestId) return
        setResult(res)
        const initialText = (res.candidates?.[0] || res.full_text || '').replace(/\n+/g, ' ').trim()
        setEditableText(initialText)
        if (!res.full_text && (!res.candidates || res.candidates.length === 0)) {
          setErrorMessage('Không tìm thấy chữ tiếng Nhật rõ nét trong ảnh. Hãy thử ảnh rõ hoặc cắt sát chữ hơn.')
        }
      } catch (err) {
        if (requestIdRef.current !== currentRequestId || axios.isCancel(err)) return
        const axiosErr = err as AxiosError<{ detail?: string }>
        const detail = axiosErr.response?.data?.detail
        setErrorMessage(
          detail || 'Không thể kết nối dịch vụ AI nhận diện ảnh. Vui lòng thử lại sau.'
        )
      } finally {
        if (requestIdRef.current === currentRequestId) {
          setIsProcessing(false)
        }
      }
    },
    [cancelInFlight, clearPreviewUrl]
  )

  // Hỗ trợ dán ảnh chụp màn hình bằng Ctrl + V khi modal đang mở
  useEffect(() => {
    if (!isOpen) return
    const handlePaste = (event: ClipboardEvent) => {
      const items = event.clipboardData?.items
      if (!items) return
      for (const item of items) {
        if (item.type.startsWith('image/')) {
          const blob = item.getAsFile()
          if (blob) {
            event.preventDefault()
            void processFile(blob)
            break
          }
        }
      }
    }
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose()
    }
    window.addEventListener('paste', handlePaste)
    window.addEventListener('keydown', handleKeyDown)
    return () => {
      window.removeEventListener('paste', handlePaste)
      window.removeEventListener('keydown', handleKeyDown)
    }
  }, [isOpen, onClose, processFile])

  const handleFileChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0]
    if (file) {
      void processFile(file)
    }
  }

  const handleDrop = (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault()
    setIsDragging(false)
    const file = e.dataTransfer.files?.[0]
    if (file) {
      void processFile(file)
    }
  }

  const handlePickChip = (kw: string) => {
    setEditableText(kw)
    setTimeout(() => {
      keywordInputRef.current?.focus()
    }, 0)
  }

  const handleSearchKeyword = (kw: string) => {
    const cleaned = kw.trim()
    if (!cleaned) return
    onSelectKeyword(cleaned)
    onClose()
  }

  if (!isOpen) return null

  return createPortal(
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/55 backdrop-blur-xs p-4"
      onClick={onClose}
      role="dialog"
      aria-modal="true"
      aria-labelledby="image-ocr-modal-title"
    >
      <div
        className="w-full max-w-xl rounded-2xl border border-suna bg-surface shadow-2xl overflow-hidden flex flex-col max-h-[90vh]"
        onClick={(e) => e.stopPropagation()}
      >
        {/* Header */}
        <div className="flex items-center justify-between px-5 py-4 border-b border-suna bg-kinari/60">
          <div className="flex items-center gap-2.5">
            <div className="w-9 h-9 rounded-lg bg-ai/10 text-ai flex items-center justify-center">
              <ScanText className="w-5 h-5" />
            </div>
            <div>
              <h2 id="image-ocr-modal-title" className="text-base font-bold text-sumi">
                Tìm kiếm bằng hình ảnh (OCR)
              </h2>
              <p className="text-xs text-nibi">
                Tải ảnh, chụp bằng camera hoặc dán ảnh chụp màn hình (Ctrl + V)
              </p>
            </div>
          </div>
          <button
            type="button"
            onClick={onClose}
            className="w-8 h-8 rounded-lg text-nibi hover:text-sumi hover:bg-suna/50 transition flex items-center justify-center cursor-pointer"
            aria-label="Đóng"
          >
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Body */}
        <div className="p-5 overflow-y-auto space-y-4">
          {/* Hidden file inputs */}
          <input
            ref={fileInputRef}
            type="file"
            accept="image/*"
            className="hidden"
            onChange={handleFileChange}
          />
          <input
            ref={cameraInputRef}
            type="file"
            accept="image/*"
            capture="environment"
            className="hidden"
            onChange={handleFileChange}
          />

          {/* Dropzone / Preview */}
          {!previewUrl ? (
            <div
              onDragOver={(e) => {
                e.preventDefault()
                setIsDragging(true)
              }}
              onDragLeave={() => setIsDragging(false)}
              onDrop={handleDrop}
              onClick={() => fileInputRef.current?.click()}
              className={`rounded-xl border-2 border-dashed p-7 text-center transition cursor-pointer ${
                isDragging
                  ? 'border-ai bg-kamenozoki/60'
                  : 'border-suna hover:border-ai/60 hover:bg-kinari/50'
              }`}
            >
              <div className="mx-auto w-12 h-12 rounded-full bg-ai/10 text-ai flex items-center justify-center mb-3">
                <ImagePlus className="w-6 h-6" />
              </div>
              <p className="text-sm font-semibold text-sumi mb-1">
                Kéo thả ảnh vào đây, bấm chọn ảnh hoặc nhấn Ctrl + V
              </p>
              <p className="text-xs text-nibi mb-4">
                Hỗ trợ PNG, JPG, WEBP (tối đa 5MB) • Nhận diện tiếng Nhật hoàn toàn offline
              </p>
              <div
                className="flex flex-wrap items-center justify-center gap-2"
                onClick={(e) => e.stopPropagation()}
              >
                <button
                  type="button"
                  onClick={() => fileInputRef.current?.click()}
                  className="inline-flex items-center gap-1.5 px-3.5 py-2 rounded-lg bg-ai text-white text-xs font-semibold hover:bg-ai/90 transition cursor-pointer"
                >
                  <Upload className="w-3.5 h-3.5" />
                  Chọn ảnh từ máy
                </button>
                <button
                  type="button"
                  onClick={() => cameraInputRef.current?.click()}
                  className="inline-flex items-center gap-1.5 px-3.5 py-2 rounded-lg border border-suna bg-surface text-sumi text-xs font-semibold hover:border-ai/60 hover:text-ai transition cursor-pointer"
                >
                  <Camera className="w-3.5 h-3.5" />
                  Chụp ảnh
                </button>
              </div>
            </div>
          ) : (
            <div className="space-y-3">
              <div className="relative rounded-xl border border-suna bg-kinari/40 overflow-hidden flex items-center justify-center max-h-60">
                <img
                  src={previewUrl}
                  alt="Ảnh cần nhận diện"
                  className="max-h-60 w-auto object-contain"
                />
                {isProcessing && (
                  <div className="absolute inset-0 bg-black/45 backdrop-blur-[1px] flex flex-col items-center justify-center text-white gap-2">
                    <Loader2 className="w-7 h-7 animate-spin" />
                    <span className="text-xs font-medium">
                      Đang nhận diện chữ tiếng Nhật...
                    </span>
                  </div>
                )}
              </div>

              <div className="flex items-center justify-between gap-2">
                <span className="text-xs text-nibi">
                  Mẹo: bạn vẫn có thể nhấn <kbd className="px-1.5 py-0.5 rounded bg-kinari border border-suna text-[11px]">Ctrl + V</kbd> để dán ảnh khác
                </span>
                <button
                  type="button"
                  onClick={resetState}
                  className="inline-flex items-center gap-1 text-xs font-medium text-nibi hover:text-ai transition cursor-pointer"
                >
                  <RotateCcw className="w-3.5 h-3.5" />
                  Chọn ảnh khác
                </button>
              </div>
            </div>
          )}

          {/* Error banner (scale red đã tự đảo màu trong .dark của index.css) */}
          {errorMessage && (
            <div className="rounded-lg border border-red-200 bg-red-50 px-3.5 py-2.5 text-xs text-red-700">
              {errorMessage}
            </div>
          )}

          {/* Recognized candidates */}
          {result && result.candidates.length > 0 && (
            <div className="space-y-2">
              <div className="flex items-center justify-between gap-2 text-xs">
                <span className="inline-flex items-center gap-1.5 font-semibold text-sumi">
                  <Sparkles className="w-3.5 h-3.5 text-ai" />
                  Chọn từ để sửa hoặc tra:
                </span>
                <span className="text-[11px] text-nibi">
                  Bấm 1 lần để sửa • Bấm đúp để tra ngay
                </span>
              </div>
              <div className="flex flex-wrap gap-1.5">
                {result.candidates.map((item) => {
                  const isSelected = editableText.trim() === item
                  return (
                    <button
                      key={item}
                      type="button"
                      onClick={() => handlePickChip(item)}
                      onDoubleClick={() => handleSearchKeyword(item)}
                      className={`px-2.5 py-1.5 rounded-lg border text-sm font-medium transition cursor-pointer ${
                        isSelected
                          ? 'bg-ai text-white border-ai'
                          : 'border-suna bg-kinari/60 text-sumi hover:border-ai hover:text-ai'
                      }`}
                    >
                      {item}
                    </button>
                  )
                })}
              </div>
            </div>
          )}
        </div>

        {/* Sticky footer: luôn thấy ô sửa từ khóa & nút Tra từ này dù ảnh/chip dài */}
        {result && (result.full_text || editableText) && (
          <div className="px-5 py-3.5 border-t border-suna bg-kinari/40 space-y-1.5 shrink-0">
            <label
              htmlFor="ocr-editable-keyword"
              className="block text-xs font-semibold text-nibi"
            >
              Từ khóa tìm kiếm (có thể sửa bớt hoặc gõ thêm trước khi tra):
            </label>
            <div className="flex gap-2">
              <input
                ref={keywordInputRef}
                id="ocr-editable-keyword"
                type="text"
                value={editableText}
                onChange={(e) => setEditableText(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' && !e.nativeEvent.isComposing && e.keyCode !== 229) {
                    handleSearchKeyword(editableText)
                  }
                }}
                placeholder="Bấm chọn chip ở trên hoặc nhập từ tiếng Nhật..."
                className="flex-1 h-10 px-3 rounded-lg border border-suna bg-surface text-sm text-sumi focus:outline-none focus:border-ai"
              />
              <button
                type="button"
                onClick={() => handleSearchKeyword(editableText)}
                disabled={!editableText.trim()}
                className="inline-flex items-center gap-1.5 h-10 px-4 rounded-lg bg-ai hover:bg-ai/90 text-white text-xs font-semibold transition cursor-pointer disabled:opacity-50 shrink-0"
              >
                <Search className="w-3.5 h-3.5" />
                Tra từ này
              </button>
            </div>
          </div>
        )}
      </div>
    </div>,
    document.body
  )
}
