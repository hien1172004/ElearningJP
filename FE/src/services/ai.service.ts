import axios from 'axios'
import { storage } from '@/utils/storage'
import { refreshAccessToken } from '@/utils/tokenRefresh'

export const AI_API_URL = import.meta.env.VITE_AI_API_URL || 'http://localhost:8000'

/**
 * fetch tới AI kèm access token của BE (AI tự verify JWT cho API tốn Gemini/CPU).
 * 401 (token hết hạn) → cấp lại token 1 lần rồi gửi lại, giống interceptor của axiosClient.
 */
export async function aiFetch(path: string, init: RequestInit = {}): Promise<Response> {
  const send = (token: string | null) =>
    fetch(`${AI_API_URL}${path}`, {
      ...init,
      headers: { ...(init.headers as Record<string, string>), ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    })
  const res = await send(storage.getAccessToken())
  if (res.status !== 401) return res
  const newToken = await refreshAccessToken().catch(() => null)
  return newToken ? send(newToken) : res
}

export interface PredictionItem {
  char: string
  unicode_hex?: string
  confidence: number
  percentage: number
}

export interface PredictionResponse {
  success: boolean
  top_char: string | null
  predictions: PredictionItem[]
  message?: string
}

export interface OcrLineItem {
  text: string
  confidence: number
}

export interface ImageOcrResponse {
  success: boolean
  full_text: string
  lines: OcrLineItem[]
  candidates: string[]
  message?: string
}

export interface StrokePoint {
  x: number
  y: number
  t?: number
}

export interface ReferenceStroke {
  stroke_number: number
  svg_path_data?: string
  sample_points?: number[][]
}

export interface StrokeAssessmentRequest {
  character: string
  user_strokes: StrokePoint[][]
  canvas_width?: number
  canvas_height?: number
  reference_strokes?: ReferenceStroke[]
  /** 'air' = viết bằng tay qua camera → AI dùng ngưỡng chấm nới. Mặc định 'mouse' */
  input_mode?: 'mouse' | 'air'
}

export interface StrokeEvaluationDetail {
  stroke_number: number
  user_stroke_index: number
  order_correct: boolean
  direction_score: number
  is_direction_correct: boolean
  is_reversed: boolean
  shape_score?: number
  feedback: string
}

export interface StrokeAssessmentResponse {
  success: boolean
  character: string
  total_strokes_expected: number
  total_strokes_received: number
  is_stroke_count_correct: boolean
  is_all_correct: boolean
  overall_score: number
  feedback: string
  stroke_details: StrokeEvaluationDetail[]
}

export const aiService = {
  /**
   * Gửi ảnh nét vẽ dạng Blob qua FormData sang AI Server
   */
  async predictBlob(blob: Blob, topK = 10): Promise<PredictionResponse> {
    const formData = new FormData()
    formData.append('file', blob, 'canvas.png')

    const response = await axios.post<PredictionResponse>(
      `${AI_API_URL}/api/v1/predict?top_k=${topK}`,
      formData,
      {
        headers: {
          'Content-Type': 'multipart/form-data',
        },
        timeout: 5000,
      }
    )
    return response.data
  },

  /**
   * Gửi ảnh nét vẽ dạng chuỗi Base64 DataURL sang AI Server
   */
  async predictBase64(base64DataUrl: string, topK = 10): Promise<PredictionResponse> {
    const response = await axios.post<PredictionResponse>(
      `${AI_API_URL}/api/v1/predict-base64`,
      {
        image: base64DataUrl,
        top_k: topK,
      },
      {
        headers: {
          'Content-Type': 'application/json',
        },
        timeout: 5000,
      }
    )
    return response.data
  },

  /**
   * Đánh giá thứ tự nét và chiều nét viết Kanji/Kana
   */
  async evaluateStrokes(request: StrokeAssessmentRequest): Promise<StrokeAssessmentResponse> {
    const response = await axios.post<StrokeAssessmentResponse>(
      `${AI_API_URL}/api/v1/evaluate-strokes`,
      request,
      {
        headers: {
          'Content-Type': 'application/json',
        },
        timeout: 5000,
      }
    )
    return response.data
  },

  /**
   * Lấy thông tin nét vẽ chuẩn (KanjiVG) của một ký tự bất kỳ trong 2,353 chữ
   */
  async getKanjiStrokes(character: string): Promise<{
    character: string
    char_type: string
    stroke_count: number
    han_viet?: string
    meaning_vi?: string
    meaning_en?: string
    jlpt_level?: string
    strokes: ReferenceStroke[]
  }> {
    const response = await axios.get(
      `${AI_API_URL}/api/v1/kanji-strokes/${encodeURIComponent(character)}`,
      { timeout: 4000 }
    )
    return response.data
  },

  /**
   * Lấy danh sách các ký tự theo cấp độ JLPT hoặc Kana
   */
  async getKanjiList(level?: string, limit = 200): Promise<{
    total: number
    items: Array<{
      character: string
      char_type: string
      stroke_count: number
      han_viet?: string
      meaning_vi?: string
      jlpt_level?: string
    }>
  }> {
    const params = new URLSearchParams()
    if (level) params.append('level', level)
    params.append('limit', limit.toString())

    const response = await axios.get(
      `${AI_API_URL}/api/v1/kanji-list?${params.toString()}`,
      { timeout: 4000 }
    )
    return response.data
  },

  /**
   * Nhận diện chữ tiếng Nhật từ ảnh chụp / ảnh tải lên (RapidOCR offline)
   */
  async ocrImage(file: File | Blob, signal?: AbortSignal): Promise<ImageOcrResponse> {
    const formData = new FormData()
    const filename = file instanceof File && file.name ? file.name : 'ocr-image.png'
    formData.append('file', file, filename)

    const response = await axios.post<ImageOcrResponse>(
      `${AI_API_URL}/api/v1/ocr/image`,
      formData,
      {
        headers: { 'Content-Type': 'multipart/form-data' },
        timeout: 20000,
        signal,
      }
    )
    return response.data
  },

  /**
   * Kiểm tra tình trạng hoạt động của AI Service
   */
  async checkHealth(): Promise<boolean> {
    try {
      const res = await axios.get(`${AI_API_URL}/health`, { timeout: 2000 })
      return res.status === 200
    } catch {
      return false
    }
  },
}
