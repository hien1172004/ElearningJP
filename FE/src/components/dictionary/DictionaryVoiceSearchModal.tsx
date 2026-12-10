import React, { useEffect, useState } from 'react'
import { createPortal } from 'react-dom'
import { Mic, MicOff, RotateCcw, Search, X } from 'lucide-react'
import { useBodyScrollLock } from '@/hooks/useBodyScrollLock'
import { useSpeechRecognition } from '@/hooks/useSpeechRecognition'

interface DictionaryVoiceSearchModalProps {
  isOpen: boolean
  onClose: () => void
  onSelectKeyword: (keyword: string) => void
}

export const DictionaryVoiceSearchModal: React.FC<DictionaryVoiceSearchModalProps> = ({
  isOpen,
  onClose,
  onSelectKeyword,
}) => {
  useBodyScrollLock(isOpen)

  const [editableText, setEditableText] = useState('')

  const {
    isListening,
    transcript,
    interimTranscript,
    error,
    isSupported,
    startListening,
    stopListening,
    cancelListening,
    resetTranscript,
  } = useSpeechRecognition({
    lang: 'ja-JP',
    continuous: false,
    interimResults: true,
    silenceTimeoutMs: 1400,
    onResult: (spoken) => {
      const cleaned = spoken.replace(/[。、.,!?！？\s]+$/g, '').trim()
      if (cleaned) {
        setEditableText(cleaned)
      }
    },
  })

  // Đồng bộ chữ nhận diện được vào ô sửa
  useEffect(() => {
    const cleaned = transcript.replace(/[。、.,!?！？\s]+$/g, '').trim()
    if (cleaned) {
      setEditableText(cleaned)
    }
  }, [transcript])

  // Tự động bật micro khi mở popup, tự hủy thu âm khi đóng popup
  useEffect(() => {
    if (!isOpen) {
      cancelListening()
      setEditableText('')
      return
    }
    setEditableText('')
    resetTranscript()
    if (isSupported) {
      startListening()
    }
    return () => {
      cancelListening()
    }
  }, [isOpen, isSupported, startListening, cancelListening, resetTranscript])

  // Bấm Escape để đóng popup
  useEffect(() => {
    if (!isOpen) return
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        cancelListening()
        onClose()
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [isOpen, cancelListening, onClose])

  const handleClose = () => {
    cancelListening()
    onClose()
  }

  const handleToggleMic = () => {
    if (!isSupported) return
    if (isListening) {
      stopListening()
    } else {
      setEditableText('')
      resetTranscript()
      startListening()
    }
  }

  const handleSearch = () => {
    const cleaned = (editableText || interimTranscript).replace(/[。、.,!?！？\s]+$/g, '').trim()
    if (!cleaned) return
    cancelListening()
    onSelectKeyword(cleaned)
    onClose()
  }

  if (!isOpen) return null

  const liveDisplay = interimTranscript || editableText

  return createPortal(
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/50 backdrop-blur-xs p-4"
      onClick={handleClose}
      role="dialog"
      aria-modal="true"
      aria-labelledby="voice-search-modal-title"
    >
      <div
        className="w-full max-w-sm rounded-2xl border border-suna bg-surface shadow-2xl overflow-hidden"
        onClick={(e) => e.stopPropagation()}
      >
        {/* Header */}
        <div className="flex items-center justify-between px-4 py-3 border-b border-suna bg-kinari/60">
          <div className="flex items-center gap-2">
            <span className="w-2 h-2 rounded-full bg-ai" />
            <h2 id="voice-search-modal-title" className="text-sm font-bold text-sumi">
              Tìm kiếm bằng giọng nói (Tiếng Nhật)
            </h2>
          </div>
          <button
            type="button"
            onClick={handleClose}
            className="w-7 h-7 rounded-lg text-nibi hover:text-sumi hover:bg-suna/50 transition flex items-center justify-center cursor-pointer"
            aria-label="Đóng"
          >
            <X className="w-4 h-4" />
          </button>
        </div>

        {/* Body */}
        <div className="p-5 flex flex-col items-center text-center space-y-4">
          {!isSupported ? (
            <div className="rounded-lg border border-red-200 bg-red-50 px-3.5 py-3 text-xs text-red-700 w-full">
              Trình duyệt này chưa hỗ trợ nhận diện giọng nói. Vui lòng dùng Chrome hoặc Edge.
            </div>
          ) : (
            <>
              {/* Nút Micro trung tâm kèm hiệu ứng vòng sóng khi đang thu */}
              <div className="relative flex items-center justify-center pt-1">
                {isListening && (
                  <span
                    className="absolute w-20 h-20 rounded-full bg-red-500/20 animate-ping"
                    aria-hidden="true"
                  />
                )}
                <button
                  type="button"
                  onClick={handleToggleMic}
                  className={`relative z-10 w-16 h-16 rounded-full flex items-center justify-center shadow-md transition cursor-pointer ${
                    isListening
                      ? 'bg-red-500 text-white hover:bg-red-600'
                      : 'bg-ai text-white hover:bg-ai/90'
                  }`}
                  title={isListening ? 'Bấm để dừng nghe' : 'Bấm để nói lại'}
                  aria-label={isListening ? 'Dừng thu âm' : 'Bắt đầu thu âm'}
                >
                  {isListening ? <MicOff className="w-7 h-7" /> : <Mic className="w-7 h-7" />}
                </button>
              </div>

              {/* Trạng thái & kết quả nghe realtime */}
              <div className="w-full space-y-1">
                <p className="text-xs font-medium text-nibi">
                  {isListening
                    ? 'Đang nghe... Hãy nói từ hoặc câu tiếng Nhật'
                    : liveDisplay
                      ? 'Đã nhận diện — bạn có thể sửa lại rồi bấm Tra từ'
                      : 'Bấm vào biểu tượng Micro để bắt đầu nói'}
                </p>
                {isListening && interimTranscript && (
                  <p className="text-lg font-semibold text-sumi break-words pt-1">
                    {interimTranscript}
                  </p>
                )}
              </div>

              {error && (
                <div className="rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-xs text-red-700 w-full">
                  {error}
                </div>
              )}

              {/* Ô sửa từ khóa + nút Tra từ */}
              <div className="w-full flex gap-2 pt-1">
                <input
                  type="text"
                  value={isListening && interimTranscript ? interimTranscript : editableText}
                  onChange={(e) => setEditableText(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !e.nativeEvent.isComposing && e.keyCode !== 229) {
                      handleSearch()
                    }
                  }}
                  placeholder="Ví dụ: としょかん, 日本語..."
                  className="flex-1 min-w-0 h-10 px-3 rounded-lg border border-suna bg-surface text-sm text-sumi focus:outline-none focus:border-ai"
                />
                <button
                  type="button"
                  onClick={handleSearch}
                  disabled={!liveDisplay.trim()}
                  className="inline-flex items-center gap-1.5 h-10 px-3.5 rounded-lg bg-ai hover:bg-ai/90 text-white text-xs font-semibold transition cursor-pointer disabled:opacity-50 shrink-0"
                >
                  <Search className="w-3.5 h-3.5" />
                  Tra từ
                </button>
              </div>

              {/* Nút nói lại khi đã dừng */}
              {!isListening && liveDisplay && (
                <button
                  type="button"
                  onClick={handleToggleMic}
                  className="inline-flex items-center gap-1 text-xs font-medium text-nibi hover:text-ai transition cursor-pointer"
                >
                  <RotateCcw className="w-3.5 h-3.5" />
                  Nói lại
                </button>
              )}
            </>
          )}
        </div>
      </div>
    </div>,
    document.body
  )
}
