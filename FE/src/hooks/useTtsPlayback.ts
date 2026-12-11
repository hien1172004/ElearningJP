import { useCallback, useEffect, useRef } from 'react'
import { speakingService } from '@/services/speaking.service'
import { getBestJapaneseVoice, stopSpeaking } from '@/utils/speech'

const speakWithBrowser = (text: string, rate: number): Promise<void> =>
  new Promise((resolve) => {
    if (!('speechSynthesis' in window)) {
      resolve()
      return
    }
    try {
      window.speechSynthesis.cancel()
      const utterance = new SpeechSynthesisUtterance(text)
      utterance.lang = 'ja-JP'
      utterance.rate = rate
      const bestVoice = getBestJapaneseVoice()
      if (bestVoice) utterance.voice = bestVoice
      utterance.onend = () => resolve()
      utterance.onerror = () => resolve()
      window.speechSynthesis.speak(utterance)
    } catch {
      resolve()
    }
  })

/**
 * Phát TTS tiếng Nhật có thể dừng giữa chừng.
 * Mỗi lần dừng sinh một "lượt" mới; mọi việc của lượt cũ (kể cả đang chờ server tạo audio
 * hoặc đang ở giữa danh sách phát) tự bỏ qua, không đọc tiếp.
 */
export function useTtsPlayback(rate = 0.95) {
  const audioRef = useRef<HTMLAudioElement | null>(null)
  const runRef = useRef(0)

  /** Dừng mọi âm thanh đang phát, trả về số lượt mới. */
  const stopPlayback = useCallback((): number => {
    runRef.current += 1
    audioRef.current?.pause()
    audioRef.current = null
    stopSpeaking()
    if ('speechSynthesis' in window) window.speechSynthesis.cancel()
    return runRef.current
  }, [])

  const isCurrentRun = useCallback((run: number) => run === runRef.current, [])

  // Rời trang thì dừng đọc
  useEffect(() => () => void stopPlayback(), [stopPlayback])

  /** Đọc một đoạn: thử audio từ backend trước, lỗi thì dùng giọng của trình duyệt. */
  const speak = async (text: string, run: number): Promise<void> => {
    try {
      const tts = await speakingService.generateTts(text, 'ja')
      if (!isCurrentRun(run)) return
      if (tts?.audioUrl) {
        const baseUrl = (import.meta.env.VITE_API_BASE_URL || 'http://localhost:8080/api/v1').replace(/\/+$/, '')
        const cleanPath = tts.audioUrl.startsWith('/api/v1')
          ? tts.audioUrl.substring('/api/v1'.length)
          : tts.audioUrl
        const audioUrl = tts.audioUrl.startsWith('http') ? tts.audioUrl : `${baseUrl}${cleanPath}`

        await new Promise<void>((resolve, reject) => {
          const audio = new Audio(audioUrl)
          audioRef.current = audio
          audio.onended = () => resolve()
          // Bị dừng giữa chừng cũng phải kết thúc promise, không để treo
          audio.onpause = () => resolve()
          audio.onerror = (e) => reject(e)
          audio.play().catch(reject)
        })
        return
      }
    } catch (err) {
      console.warn('Backend audio lỗi, chuyển sang Web Speech:', err)
    }

    if (!isCurrentRun(run)) return
    await speakWithBrowser(text, rate)
  }

  /**
   * Đọc lần lượt cả danh sách. `onActive` nhận vị trí đang đọc (null khi nghỉ giữa hai câu).
   * Trả về false nếu bị dừng giữa chừng.
   */
  const playSequence = async (
    run: number,
    texts: string[],
    gapMs: number,
    onActive?: (index: number | null) => void,
  ): Promise<boolean> => {
    for (let i = 0; i < texts.length; i++) {
      if (!texts[i]) continue
      if (!isCurrentRun(run)) return false
      onActive?.(i)
      await speak(texts[i], run)
      if (!isCurrentRun(run)) return false
      onActive?.(null)
      await new Promise((res) => setTimeout(res, gapMs))
    }
    return isCurrentRun(run)
  }

  return { stopPlayback, isCurrentRun, speak, playSequence }
}
