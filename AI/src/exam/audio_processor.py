"""
AudioProcessor — Xử lý file audio bài thi nghe JLPT.

Chiến lược kết hợp tối ưu:
  1. [Hybrid Cao cấp] Gemini Audio API + faster-whisper (Silero VAD):
     - Gemini Audio API: Trích xuất nội dung toàn diện (kịch bản transcript, giải thích chi tiết tiếng Việt,
       nội dung câu hỏi, danh sách lựa chọn A/B/C/D, đánh dấu đáp án đúng).
     - faster-whisper + Silero VAD (chạy CPU, vad_filter=True):
       + Dò tìm chuẩn xác các mốc câu hỏi ("1番", "2番", "3番"...)
       + Loại bỏ triệt để tạp âm, khoảng lặng, nhạc intro đề thi và câu ví dụ mẫu ("例" - Rei)
       + Tính toán mốc audio_start_time và audio_end_time chính xác từng giây.
       + Đồng bộ ghi đè mốc thời gian VAD vào danh sách câu hỏi Gemini.
  2. [Fallback độc lập] faster-whisper + Silero VAD:
     - Tự động tách câu hỏi và tạo câu hỏi nghe trực tiếp từ audio nếu không có GEMINI_API_KEY.
  3. [Fallback an toàn]:
     - Trả về cấu trúc câu hỏi cơ bản nếu cả 2 phương thức trên gặp sự cố.
"""

import os
import re
import logging
from typing import List, Dict, Any, Optional, Tuple

logger = logging.getLogger("kanji_ai")

# Bảng chuyển đổi chữ số Kanji / Kana sang số nguyên
KANJI_KANA_NUM_MAP = {
    "1": 1, "2": 2, "3": 3, "4": 4, "5": 5, "6": 6, "7": 7, "8": 8, "9": 9, "10": 10,
    "11": 11, "12": 12, "13": 13, "14": 14, "15": 15,
    "一": 1, "二": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9, "十": 10,
    "十一": 11, "十二": 12, "十三": 13, "十四": 14, "十五": 15,
    "いち": 1, "に": 2, "さん": 3, "よん": 4, "し": 4, "ご": 5, "ろく": 6, "なな": 7, "しち": 7,
    "はち": 8, "きゅう": 9, "く": 9, "じゅう": 10, "じゅういち": 11, "じゅうに": 12
}

FULLWIDTH_DIGITS_TRANS = str.maketrans("０１２３４５６７８９", "0123456789")

_NUM = r'(?:[0-9]{1,2}|十[一二三四五]|[一二三四五六七八九十]|じゅう|きゅう|いち|さん|よん|ろく|なな|しち|はち|に|し|ご|く)'
_ANN = re.compile(rf'^(?:[\s。、．.]|(?:答えはこのように書きます|回答用紙|では|それでは)?[、\s]*(?:始めます|はじめます)?[、\s]*)*(?:第\s*)?({_NUM})\s*(?:番|ばん|問)(?!\s*(?:です|だ|で|いい|よい|良い|から|を|に|は|が|の|も|線|階|分|時|人|本|枚|個|日|年|月|回|つ|目))')
_MID_ANN = re.compile(
    rf'(?<=[。、！？!?\s,，])(?:第\s*)?({_NUM})\s*(?:番|ばん|問)(?=[。、！？!?\s,，]|$)'
    r'(?![\s、,，]*(?:です|だ|で|いい|よい|良い|から|を|に|は|が|の|も|と|か|線|階|分|時|人|本|枚|個|日|年|月|回|つ|目|号|番))'
)
_MID_MONDAI = re.compile(
    r'(?<=[。、！？!?\s,，])(?:問題|もんだい|モンダイ)\s*([0-9０-９1-5一二三四五]|いち|に|さん|よん|し|ご)(?=[ではだ\s。、]|$)'
)
_LEAD_IN_ONLY_RE = re.compile(
    r'^(?:[\s。、．.,，]|では|それでは|じゃあ|それじゃ|次は|つぎは|始めます|はじめます|答えはこのように書きます|回答用紙)+$'
)
_EXAMPLE_PREFIX_RE = re.compile(r'(?:一番いいものは|いちばんいいものは|答えは|こたえは|問題|もんだい|モンダイ)[、\s]*$')


class AudioProcessor:
    """
    Xử lý âm thanh nghe JLPT:
    - Gemini Audio API trích xuất đề thi & transcript
    - faster-whisper + Silero VAD căn chỉnh mốc giây chính xác
    """

    def __init__(self, device: str = "cpu"):
        self.device = device
        self._whisper_model = None
        self._gemini_available = self._check_gemini_available()
        self._faster_whisper_available = self._check_faster_whisper_available()
        # Backward-compatibility alias
        self._split_by_question_markers = self._extract_cues_from_segments

        if self._gemini_available and self._faster_whisper_available:
            logger.info("🎧 AudioProcessor: Kích hoạt chế độ HYBRID (Gemini Multimodal + faster-whisper Silero VAD)")
        elif self._gemini_available:
            logger.info("🎧 AudioProcessor: Sử dụng Gemini Audio API")
        elif self._faster_whisper_available:
            logger.info("🎧 AudioProcessor: Sử dụng faster-whisper + Silero VAD")
        else:
            logger.warning(
                "⚠️ AudioProcessor: Chưa cấu hình GEMINI_API_KEY và chưa cài faster-whisper."
            )

    def _check_gemini_available(self) -> bool:
        """Kiểm tra xem Gemini API có sẵn sàng không."""
        api_key = os.environ.get("GEMINI_API_KEY", "")
        if not api_key:
            return False
        try:
            from google import genai
            return True
        except ImportError:
            return False

    def _check_faster_whisper_available(self) -> bool:
        """Kiểm tra thư viện faster-whisper có sẵn sàng không."""
        try:
            from faster_whisper import WhisperModel
            return True
        except ImportError:
            return False

    def _get_whisper_model(self):
        """Khởi tạo faster-whisper (chạy CPU, int8 nhẹ và nhanh) theo cơ chế lazy-load."""
        if self._whisper_model is None:
            from faster_whisper import WhisperModel
            logger.info("⏳ Đang nạp model faster-whisper (base, device: cpu, compute_type: int8)...")
            self._whisper_model = WhisperModel("base", device="cpu", compute_type="int8")
            logger.info("✅ faster-whisper model đã sẵn sàng!")
        return self._whisper_model

    @staticmethod
    def find_jlpt_ping_near(
        audio_file_path: str,
        approx_sec: float,
        search_window: Tuple[float, float] = (-12.0, 8.0)
    ) -> float:
        """
        Tìm kiếm chính xác tiếng chuông báo đề JLPT (chime ~660 Hz - note E5)
        trong khoảng thời gian [approx_sec + search_window[0], approx_sec + search_window[1]].
        Trả về mốc thời gian onset (bắt đầu) của tiếng chuông (giây).
        Nếu không phát hiện được tiếng chuông, trả về approx_sec ban đầu.
        """
        win_start = max(0.0, approx_sec + search_window[0])
        win_end = approx_sec + search_window[1]

        try:
            import av
            from scipy.signal import stft
            import numpy as np

            in_c = av.open(audio_file_path)
            in_s = in_c.streams.audio[0]
            sr = 16000
            resampler = av.AudioResampler(format="s16", layout="mono", rate=sr)

            start_pts = int(win_start / in_s.time_base)
            end_pts = int(win_end / in_s.time_base)
            in_c.seek(start_pts, stream=in_s)

            samples = []
            for frame in in_c.decode(in_s):
                if frame.pts is not None and frame.pts < start_pts:
                    continue
                if frame.pts is not None and frame.pts > end_pts:
                    break
                for rf in resampler.resample(frame):
                    samples.append(rf.to_ndarray().flatten())
            in_c.close()

            if not samples:
                return approx_sec

            audio_data = np.concatenate(samples).astype(np.float32) / 32768.0
            if len(audio_data) < 1024:
                return approx_sec

            # Phân tích phổ STFT
            f, t, Zxx = stft(audio_data, fs=sr, nperseg=1024, noverlap=512)
            magnitude = np.abs(Zxx)

            # Tần số chuông JLPT (645 Hz - 675 Hz)
            target_freq_mask = (f >= 645) & (f <= 675)
            target_energy = np.mean(magnitude[target_freq_mask, :], axis=0)

            # Tần số nền lân cận (500-600 Hz và 720-820 Hz)
            bg_mask = ((f >= 500) & (f <= 600)) | ((f >= 720) & (f <= 820))
            bg_energy = np.mean(magnitude[bg_mask, :], axis=0)

            # Tỉ số tương phản chuông so với nền
            score = target_energy / (bg_energy + 1e-4)

            candidates = []
            for i in range(len(score)):
                if score[i] > 15.0 and target_energy[i] > 0.02:
                    candidates.append((win_start + t[i], score[i]))

            if not candidates:
                return approx_sec

            # Chọn điểm onset trước đỉnh cực đại của tiếng ping
            best_t, _ = max(candidates, key=lambda x: x[1])
            onset_t = best_t
            for ct, _ in candidates:
                if abs(ct - best_t) <= 0.4 and ct < onset_t:
                    onset_t = ct
            return onset_t
        except Exception as e:
            logger.debug(f"Không thể định vị ping tại {approx_sec}s: {e}")
            return approx_sec

    def snap_questions_to_pings(
        self,
        questions: List[Dict[str, Any]],
        audio_file_path: str,
        head_pad: float = 0.5,
        max_len_warn: float = 240.0,
    ) -> List[Dict[str, Any]]:
        """
        Hàm hỗ trợ phát hiện vị trí tiếng chuông JLPT (chime ~660 Hz) để lưu metadata.
        LƯU Ý: Tuyệt đối KHÔNG dùng tiếng ping làm mốc cắt câu hỏi vì trong cấu trúc đề JLPT,
        tiếng ping kêu SAU khi MC đọc câu hỏi mở đầu. Cắt theo ping sẽ làm mất '1番', '男の人と女の人が...'.
        Hàm này chỉ ghi nhận ping_time cho mục đích phân tích, không ghi đè audio_start_time.
        """
        if not questions or not os.path.exists(audio_file_path):
            return questions

        for q in questions:
            approx_start = float(q.get("audio_start_time", 0))
            ping_onset = self.find_jlpt_ping_near(audio_file_path, approx_start, search_window=(-5.0, 15.0))
            if ping_onset != approx_start:
                q["chime_ping_time"] = round(ping_onset, 2)

        return questions

    def process_listening_audio(
        self,
        audio_file_path: str,
        jlpt_level: str = "N3",
        expected_counts_by_mondai: Optional[Dict[str, int]] = None,
    ) -> List[Dict[str, Any]]:
        """
        Phân tích file audio nghe JLPT và trả về danh sách câu hỏi với mốc thời gian chuẩn xác 100%:
        - Sử dụng State Machine trên Whisper segments để cắt chính xác:
          * Bắt đầu mỗi Mondai: in_example = True (bỏ qua giải thích và câu ví dụ '例')
          * Thoát ví dụ khi gặp 'では 始めます' (Dewa, hajimemasu) -> in_example = False
          * audio_start_time: thời điểm MC xướng '1番', '2番'... lùi 0.5s
          * audio_end_time: thời điểm bắt đầu của câu tiếp theo trừ 0.5s (giữ trọn câu hỏi đầu, 10-15s đọc đề Mondai 2, hội thoại, câu hỏi lặp lại và suy nghĩ)
          * Câu cuối Mondai: kết thúc khi MC chuyển sang Mondai tiếp theo hoặc kết thúc bài thi.
        - Tuyệt đối KHÔNG dùng tiếng chuông ping (ping STFT) làm mốc cắt.
        - Kết hợp ngữ nghĩa (options, explanation) từ Gemini nếu khả dụng.
        """
        whisper_questions: List[Dict[str, Any]] = []
        gemini_questions: List[Dict[str, Any]] = []

        # BƯỚC 1: Phân tách chuẩn xác bằng Faster-Whisper State Machine
        if self._faster_whisper_available:
            try:
                logger.info("🎙️ [Bước 1] Khởi chạy Faster-Whisper State Machine để phân tách mốc audio chuẩn xác...")
                whisper_questions = self.detect_question_timestamps_vad(audio_file_path, jlpt_level=jlpt_level)
                logger.info(f"✅ Faster-Whisper State Machine trích xuất được {len(whisper_questions)} câu hỏi")
            except Exception as e:
                logger.error(f"❌ Faster-whisper State Machine gặp lỗi: {e}", exc_info=True)

        # BƯỚC 2: Trích xuất nội dung ngữ nghĩa bằng Gemini Audio API (nếu có)
        if self._gemini_available:
            try:
                # Khi Faster-Whisper đã tách sẵn câu hỏi, giới hạn trần 180s cho Bước 2 Gemini Audio
                # để tránh kẹt 10-15 phút qua toàn bộ pool khi Google nghẽn 503/504 rồi chuyển nhanh sang WHISPER-REFINE.
                audio_budget_sec = 180.0 if whisper_questions else 300.0
                logger.info(
                    f"✨ [Bước 2] Gửi audio sang Gemini Audio API để bóc tách câu hỏi, transcript và lời giải "
                    f"(trần chờ {int(audio_budget_sec)}s)..."
                )
                gemini_questions = self._process_with_gemini(
                    audio_file_path, jlpt_level, max_total_seconds=audio_budget_sec
                )
                logger.info(f"✅ Gemini Audio trích xuất được {len(gemini_questions)} câu hỏi")
            except Exception as e:
                logger.error(f"❌ Gemini Audio gặp lỗi: {e}", exc_info=True)

            # Lọc sạch câu ví dụ mẫu ('例' / 'れい' / '練習') từ Gemini
            if gemini_questions:
                clean_gq = []
                for gq in gemini_questions:
                    txt = (str(gq.get("question_text", "")) + " " + str(gq.get("transcript_jp", "")) + " " + str(gq.get("explanation_vi", ""))).lower()
                    is_example = any(k in txt for k in ["一番いいものは", "いちばんいいものは", "練習しましょう", "では練習", "例題"]) or (gq.get("question_text", "").strip() in ["例", "れい", "例（れい）"])
                    if is_example:
                        logger.info(f"🗑️ Loại bỏ câu ví dụ mẫu khỏi Gemini: {txt[:60]}...")
                        continue
                    clean_gq.append(gq)
                gemini_questions = clean_gq

        # BƯỚC 3: Đồng bộ hoá kết quả
        # Nếu có cả Whisper State Machine và Gemini: Ghép mốc thời gian chuẩn xác của Whisper vào câu hỏi của Gemini
        if whisper_questions and gemini_questions:
            logger.info("🔗 Đồng bộ hóa: Áp dụng mốc thời gian chuẩn từ Whisper State Machine vào dữ liệu Gemini...")
            aligned = self._align_gemini_with_vad_timestamps(
                gemini_questions,
                whisper_questions,
                expected_counts_by_mondai=expected_counts_by_mondai,
            )
            if self._gemini_available:
                unrefined = [
                    q for q in aligned
                    if str(q.get("question_text", "")).strip().startswith("Câu hỏi nghe số ")
                    and (q.get("transcript_jp") or "").strip()
                ]
                if unrefined:
                    try:
                        logger.info(
                            f"📝 [Partial Fallback] Còn {len(unrefined)}/{len(aligned)} câu chỉ có Whisper thô "
                            f"— dùng Gemini Text hiệu đính transcript & sinh lời giải..."
                        )
                        self._refine_whisper_with_gemini_text(unrefined, jlpt_level)
                    except Exception as e:
                        logger.warning(f"⚠️ Không thể hiệu đính bù bằng Gemini Text: {e}")
            return aligned

        if whisper_questions:
            if self._gemini_available:
                try:
                    logger.info("📝 [Fallback] Gemini Audio không khả dụng — dùng Gemini Text hiệu đính transcript & tạo lời giải cho Whisper...")
                    whisper_questions = self._refine_whisper_with_gemini_text(whisper_questions, jlpt_level)
                except Exception as e:
                    logger.warning(f"⚠️ Không thể hiệu đính Whisper bằng Gemini Text: {e}")
            current_mondai = None
            mondai_q_num = 1
            for q in whisper_questions:
                q.pop("_seg_bounds", None)
                q.pop("_seg_texts", None)
                m_code = q.get("mondai_code", "")
                if current_mondai is None or current_mondai != m_code:
                    current_mondai = m_code
                    mondai_q_num = 1
                q["question_number"] = mondai_q_num
                mondai_q_num += 1
            return whisper_questions

        if gemini_questions:
            current_mondai = None
            mondai_q_num = 1
            for q in gemini_questions:
                m_code = q.get("mondai_code", "")
                if current_mondai is None or current_mondai != m_code:
                    current_mondai = m_code
                    mondai_q_num = 1
                q["question_number"] = mondai_q_num
                mondai_q_num += 1
            return gemini_questions

        logger.warning("⚠️ Không có phương thức xử lý audio nào thành công. Dùng fallback mẫu.")
        return self._fallback_vad_silence_slicer(audio_file_path)

    # ================================================================
    # GEMINI AUDIO PROCESSING
    # ================================================================
    def _process_with_gemini(
        self,
        audio_file_path: str,
        jlpt_level: str = "N3",
        max_total_seconds: Optional[float] = None,
    ) -> List[Dict[str, Any]]:
        """Xử lý audio bằng Gemini Audio API."""
        try:
            from .gemini_parser import get_gemini_parser
        except ImportError:
            from gemini_parser import get_gemini_parser

        parser = get_gemini_parser()
        result = parser.parse_audio(audio_file_path, jlpt_level, max_total_seconds=max_total_seconds)
        return result.get("questions", [])

    def _refine_whisper_with_gemini_text(
        self,
        whisper_questions: List[Dict[str, Any]],
        jlpt_level: str = "N3",
    ) -> List[Dict[str, Any]]:
        """Hiệu đính chính tả/Kanji của Whisper transcript và trích xuất câu hỏi + lời giải bằng Gemini Text."""
        try:
            from .gemini_parser import get_gemini_parser
        except ImportError:
            from gemini_parser import get_gemini_parser

        parser = get_gemini_parser()
        return parser.refine_whisper_listening_questions(whisper_questions, jlpt_level=jlpt_level)

    # ================================================================
    # AUDIO SLICING HELPER (PyAV)
    # ================================================================
    def slice_audio_file(
        self,
        src_path: str,
        dst_path: str,
        start_sec: float,
        end_sec: float,
    ) -> bool:
        """Cắt một đoạn audio từ start_sec đến end_sec và xuất ra file MP3 độc lập bằng PyAV."""
        try:
            import av
            os.makedirs(os.path.dirname(os.path.abspath(dst_path)), exist_ok=True)
            in_c = av.open(src_path)
            in_s = in_c.streams.audio[0]
            out_c = av.open(dst_path, mode="w", format="mp3")
            out_s = out_c.add_stream("libmp3lame", rate=in_s.rate or 44100)

            start_pts = int(start_sec / in_s.time_base)
            end_pts = int(end_sec / in_s.time_base)
            in_c.seek(start_pts, stream=in_s)

            for frame in in_c.decode(in_s):
                if frame.pts is not None and frame.pts < start_pts:
                    continue
                if frame.pts is not None and frame.pts > end_pts:
                    break
                for packet in out_s.encode(frame):
                    out_c.mux(packet)

            for packet in out_s.encode(None):
                out_c.mux(packet)

            out_c.close()
            in_c.close()
            return True
        except Exception as e:
            logger.error(f"Lỗi khi cắt audio segment {src_path} ({start_sec}s - {end_sec}s): {e}")
            return False

    # ================================================================
    # FASTER-WHISPER + SILERO VAD TIMESTAMP EXTRACTION
    # ================================================================
    def detect_question_timestamps_vad(
        self,
        audio_file_path: str,
        jlpt_level: str = "N3",
    ) -> List[Dict[str, Any]]:
        """
        Dùng faster-whisper + Silero VAD để quét toàn bộ audio:
        - Tự động chia tách file theo chunk 5 phút để tránh quá tải bộ nhớ ONNX Silero VAD / MKL CTranslate2
        - Quét các đoạn thoại để tìm mốc xuất hiện các câu hỏi (1番, 2番, 3番...)
        - Nhận diện đúng tiếng chuông/ping mở đầu câu hỏi và lọc sạch ví dụ ('例' - Rei)
        - Trả về danh sách câu với audio_start_time và audio_end_time chính xác
        """
        model = self._get_whisper_model()
        all_segments: List[Dict[str, Any]] = []
        segments_gen, info = model.transcribe(
            audio_file_path,
            language="ja",
            vad_filter=True,
            vad_parameters=dict(min_silence_duration_ms=600, speech_pad_ms=250),
        )
        for seg in segments_gen:
            all_segments.append({
                "start": round(seg.start, 2),
                "end": round(seg.end, 2),
                "text": seg.text,
            })
        total_duration = info.duration

        logger.info(f"🎙️ Faster-whisper trích xuất được {len(all_segments)} segments thoại (Độ dài: {int(total_duration)}s)")
        return self._extract_cues_from_segments(all_segments, total_duration=total_duration, jlpt_level=jlpt_level)

    def _match_question_announcement(self, text: str) -> Optional[int]:
        """
        Khớp thông báo xướng số câu hỏi từ MC đề thi ("1番", "2番"...).
        Nhận diện cả kana (いち, に, さん...), kanji, chữ số và bỏ qua dấu câu đầu dòng.
        """
        t = text.strip().translate(FULLWIDTH_DIGITS_TRANS)
        m = _ANN.search(t)
        if not m:
            return None
        val_str = m.group(1)
        if val_str.isdigit():
            return int(val_str)
        return KANJI_KANA_NUM_MAP.get(val_str)

    def _patch_missing_cues(
        self,
        cues: List[Dict[str, Any]],
        segments: List[Any],
    ) -> List[Dict[str, Any]]:
        """
        Vá các mốc câu hỏi bị nhảy cóc (missing_before) trong cùng một Mondai:
        Dùng chỉ số segment thay vì end_t bị nhiễm và cắt lại transcript của câu trước.
        """
        import statistics
        segs = [
            {
                "start": float(s["start"]) if isinstance(s, dict) else s.start,
                "end": float(s["end"]) if isinstance(s, dict) else s.end,
                "text": s["text"] if isinstance(s, dict) else s.text
            }
            for s in segments
        ]
        gap = lambda j: segs[j]["start"] - segs[j-1]["end"] if j else segs[0]["start"]
        refs = [
            gap(c["seg_index"])
            for c in cues
            if c.get("seg_index") and c["detected_q_num"] > 1 and gap(c["seg_index"]) >= 6
        ]
        ref = statistics.median(refs) if refs else None
        out = list(cues)
        for i, cue in enumerate(cues):
            miss = [q for q in cue.get("missing_before", []) if q > 1]
            if not miss:
                continue
            prev = cues[i-1] if i and cues[i-1]["mondai_number"] == cue["mondai_number"] else None
            if prev is None or ref is None:
                cue["needs_review"] = True
                continue
            cand = [
                j for j in range(prev["seg_index"] + 1, cue["seg_index"])
                if abs(gap(j) - ref) <= max(2.5, ref * 0.2)
            ]
            if len(cand) != len(miss):
                cue["needs_review"] = True
                continue
            bounds = cand + [cue["seg_index"]]
            prev["segment_texts"] = [segs[j]["text"] for j in range(prev["seg_index"], cand[0])]
            prev["segment_bounds"] = [(segs[j]["start"], segs[j]["end"]) for j in range(prev["seg_index"], cand[0])]
            prev["end_t"] = segs[cand[0] - 1]["end"]
            for q, a, b in zip(miss, cand, bounds[1:]):
                out.append({
                    "detected_q_num": q,
                    "mondai_number": cue["mondai_number"],
                    "cue_time": segs[a]["start"],
                    "start_t": segs[a]["start"],
                    "end_t": segs[b-1]["end"],
                    "seg_index": a,
                    "first_text": segs[a]["text"],
                    "segment_texts": [segs[j]["text"] for j in range(a, b)],
                    "segment_bounds": [(segs[j]["start"], segs[j]["end"]) for j in range(a, b)],
                    "missing_before": [],
                    "inferred": True,
                    "needs_review": True
                })
            cue["missing_before"] = []
        out.sort(key=lambda x: x["start_t"])

        # Bước 2: Phát hiện & tách câu CUỐI Mondai bị nuốt (khi Whisper bỏ sót mốc xướng số của câu cuối)
        # Tổng quát cho N5-N1: so sánh độ dài câu cuối với trung vị các câu trước trong cùng Mondai
        by_mondai: Dict[int, List[Dict[str, Any]]] = {}
        for c in out:
            by_mondai.setdefault(c["mondai_number"], []).append(c)

        tail_added: List[Dict[str, Any]] = []
        for m_num, m_cues in by_mondai.items():
            if len(m_cues) < 2:
                continue
            ref_durs = [
                m_cues[k + 1]["start_t"] - m_cues[k]["start_t"]
                for k in range(len(m_cues) - 1)
                if m_cues[k + 1]["start_t"] > m_cues[k]["start_t"]
            ]
            if not ref_durs:
                continue
            med_dur = statistics.median(ref_durs)
            last_cue = m_cues[-1]
            nb = last_cue.get("next_boundary_t")
            last_end = nb if (nb is not None and nb > last_cue["start_t"]) else last_cue["end_t"]
            last_span = last_end - last_cue["start_t"]
            if last_span <= max(med_dur * 1.50, 30.0):
                continue

            # Xác định vùng segment thuộc last_cue
            start_si = last_cue.get("seg_index")
            if start_si is None:
                continue
            next_m_start = None
            for other in out:
                if other["start_t"] > last_cue["start_t"]:
                    next_m_start = other["seg_index"]
                    break
            end_si = next_m_start if next_m_start is not None else len(segs)

            win_lo = last_cue["start_t"] + last_span * 0.30
            win_hi = last_cue["start_t"] + last_span * 0.75
            m_gaps = [
                gap(c["seg_index"])
                for c in m_cues[1:]
                if c.get("seg_index") and gap(c["seg_index"]) >= 4.0
            ]
            min_gap = max(4.0, (statistics.median(m_gaps) * 0.55) if m_gaps else 6.0)

            best_j = None
            best_gap = 0.0
            for j in range(start_si + 1, end_si):
                if nb is not None and segs[j]["start"] >= nb - 0.5:
                    break
                if win_lo <= segs[j]["start"] <= win_hi:
                    g = gap(j)
                    if g >= min_gap and g > best_gap:
                        best_gap = g
                        best_j = j

            if best_j is not None:
                valid_end_j = end_si
                if nb is not None:
                    while valid_end_j > best_j and segs[valid_end_j - 1]["start"] >= nb - 0.5:
                        valid_end_j -= 1
                if valid_end_j <= best_j:
                    continue

                orig_nb = last_cue.pop("next_boundary_t", None)
                last_cue["segment_texts"] = [segs[j]["text"] for j in range(start_si, best_j)]
                last_cue["segment_bounds"] = [(segs[j]["start"], segs[j]["end"]) for j in range(start_si, best_j)]
                last_cue["end_t"] = segs[best_j - 1]["end"]

                new_tail = {
                    "detected_q_num": last_cue["detected_q_num"] + 1,
                    "mondai_number": m_num,
                    "cue_time": segs[best_j]["start"],
                    "start_t": segs[best_j]["start"],
                    "end_t": segs[valid_end_j - 1]["end"],
                    "seg_index": best_j,
                    "first_text": segs[best_j]["text"],
                    "segment_texts": [segs[j]["text"] for j in range(best_j, valid_end_j)],
                    "segment_bounds": [(segs[j]["start"], segs[j]["end"]) for j in range(best_j, valid_end_j)],
                    "missing_before": [],
                    "inferred": True,
                    "needs_review": True,
                }
                if orig_nb is not None:
                    new_tail["next_boundary_t"] = orig_nb
                tail_added.append(new_tail)
                logger.info(
                    f"✂️ [VAD TAIL-PATCH] Tách câu cuối bị nuốt Mondai {m_num} Câu {new_tail['detected_q_num']} "
                    f"tại {segs[best_j]['start']:.1f}s (khoảng lặng {best_gap:.1f}s, med={med_dur:.0f}s, span={last_span:.0f}s)"
                )

        if tail_added:
            out.extend(tail_added)
            out.sort(key=lambda x: x["start_t"])
        return out

    def _flag_suspicious_cues(self, cues: List[Dict[str, Any]], segments: List[Any]) -> None:
        """
        Gắn cờ needs_review khi trong một câu có quãng im lặng cỡ “quãng chờ trả lời”
        của chính mondai đó (dấu hiệu câu đã nuốt câu khác, ví dụ mất mốc câu cuối mondai).
        """
        import statistics
        segs = [(float(x["start"]) if isinstance(x, dict) else x.start,
                 float(x["end"]) if isinstance(x, dict) else x.end) for x in segments]
        gap = lambda j: segs[j][0] - segs[j-1][1] if j else 0.0
        by_m: Dict[int, List[float]] = {}
        for c in cues:
            si = c.get("seg_index")
            if si and c["detected_q_num"] > 1 and not c.get("inferred") and gap(si) >= 6:
                by_m.setdefault(c["mondai_number"], []).append(gap(si))
        ref = {m: statistics.median(v) for m, v in by_m.items()}
        for i, c in enumerate(cues):
            r = ref.get(c["mondai_number"])
            si = c.get("seg_index")
            if r is None or si is None:
                continue
            end_idx = cues[i+1]["seg_index"] if i + 1 < len(cues) else len(segs)
            tol = max(2.5, r * 0.2)
            nb = c.get("next_boundary_t")
            for j in range(si + 1, end_idx):
                if nb is not None and segs[j][0] >= nb - 1e-6:
                    continue
                if abs(gap(j) - r) <= tol:
                    c["needs_review"] = True
                    break

    @staticmethod
    def _split_mid_segment_announcements(segments: List[Any]) -> List[Dict[str, Any]]:
        """
        Tách các segment bị Whisper gộp dính mốc xướng câu ('四番。', '2番。'...) hoặc mốc chuyển Mondai
        ('問題2'...) vào giữa câu trước (ví dụ: '三、ただいま、四番。郵便局で...').
        Tổng quát cho mọi cấp độ JLPT N5-N1 và nội suy mốc thời gian theo tỉ lệ ký tự.
        """
        out: List[Dict[str, Any]] = []
        for seg in segments:
            raw_text = (seg.get("text") if isinstance(seg, dict) else getattr(seg, "text", "")) or ""
            start_t = float(seg.get("start") if isinstance(seg, dict) else getattr(seg, "start", 0.0))
            end_t = float(seg.get("end") if isinstance(seg, dict) else getattr(seg, "end", 0.0))

            cur_text = raw_text.strip()
            cur_start = start_t
            cur_end = end_t

            # Lặp để tách nếu 1 segment chứa nhiều hơn 1 mốc chuyển câu/Mondai
            for _ in range(5):
                if not cur_text:
                    break
                norm = cur_text.translate(FULLWIDTH_DIGITS_TRANS)
                split_pos: Optional[int] = None

                # Tìm mốc sớm nhất hợp lệ ở giữa segment (ưu tiên cả mốc Mondai và mốc câu hỏi)
                candidates: List[int] = []
                for m in _MID_MONDAI.finditer(norm):
                    if m.start() > 0:
                        candidates.append(m.start())
                for m in _MID_ANN.finditer(norm):
                    if m.start() > 0:
                        # Với "一番" (dễ trùng từ "nhất" trong hội thoại như "この中で、一番、高い..."),
                        # chỉ cho phép tách giữa segment nếu ngay trước đó là dấu kết thúc câu (。！？!?)
                        if m.group(1) == "一" and norm[m.start() - 1] not in "。！？!?":
                            continue
                        candidates.append(m.start())
                candidates.sort()

                for pos in candidates:
                    prefix = norm[:pos].strip()
                    if not prefix or _LEAD_IN_ONLY_RE.match(prefix):
                        continue
                    if _EXAMPLE_PREFIX_RE.search(prefix):
                        continue
                    split_pos = pos
                    break

                if split_pos is None:
                    out.append({"start": round(cur_start, 2), "end": round(cur_end, 2), "text": cur_text})
                    cur_text = ""
                    break

                left_text = cur_text[:split_pos].strip()
                right_text = cur_text[split_pos:].strip()
                dur = max(0.0, cur_end - cur_start)
                ratio = split_pos / max(1, len(cur_text))
                mid_t = round(cur_start + dur * ratio, 2)

                if left_text:
                    out.append({"start": round(cur_start, 2), "end": mid_t, "text": left_text})
                logger.info(
                    f"✂️ [MID-SEG SPLIT] Tách mốc chuyển câu giữa segment tại {mid_t}s: "
                    f"'{left_text[-20:]}' || '{right_text[:30]}'"
                )
                cur_text = right_text
                cur_start = mid_t

            if cur_text:
                out.append({"start": round(cur_start, 2), "end": round(cur_end, 2), "text": cur_text})
        return out

    def _extract_cues_from_segments(
        self,
        segments: List[Any],
        total_duration: float = 0.0,
        jlpt_level: str = "N3",
        head_pad: float = 1.2,
        tail_pad: float = 1.0,
        max_len_warn: float = 240.0,
    ) -> List[Dict[str, Any]]:
        """
        Phân tích danh sách các segments thoại để định vị mốc từng câu hỏi JLPT theo State Machine chuẩn.
        """
        segments = self._split_mid_segment_announcements(segments)
        detected_cues: List[Dict[str, Any]] = []
        current_mondai = 1
        last_n = 0
        in_example = True
        saw_example = False
        example_concluded = False
        closed = False
        mondai_markers: List[Tuple[int, float]] = [(1, 0.0)]

        MONDAI_REGEX = re.compile(
            r'(?:それでは|では|じゃあ|それじゃ)?[、\s]*(?:問題|もんだい|モンダイ)\s*([0-9０-９1-5一二三四五]|いち|に|さん|よん|し|ご)(?:[ではだ\s。、]|$)'
        )
        CLOSING_REGEX = re.compile(r'(?:これで|以上で).*?(?:聴解|テスト|試験).*?(?:終わり|おわり|終了)')
        BREAK_REGEX = re.compile(
            r'^(?:では|それでは)?[、\s]*(?:ここで|しばらく)[、\s]*(?:ちょっと|少し)?[、\s]*(?:休みましょう|やすみましょう|休憩しましょう)[。．.\s]*$'
        )
        EXIT_EXAMPLE_REGEX = re.compile(
            r'(?:始めます|はじめます|始めましょう|はじめましょう|いきましょう|行きます|いきます)'
            r'|(?:ですから|ですから[、\s]*)[^。]*?(?:答えは|こたえは)'
            r'|(?:答えは|こたえは)\s*[0-9０-９1-4一二三四いちにさんよん]'
            r'|(?:一番|いちばん)いいものは'
        )
        EXAMPLE_MARKER_REGEX = re.compile(r'^(?:例|れい|練習|れんしゅう)(?:[0-9０-９]|\s*です|\s*だ|\s*（|\s*\()?')

        for seg_idx, seg in enumerate(segments):
            if closed:
                break

            text = (seg.get("text") if isinstance(seg, dict) else getattr(seg, "text", "")) or ""
            text = text.strip()
            norm_text = text.translate(FULLWIDTH_DIGITS_TRANS)
            start_t = float(seg.get("start") if isinstance(seg, dict) else getattr(seg, "start", 0.0))
            end_t = float(seg.get("end") if isinstance(seg, dict) else getattr(seg, "end", 0.0))

            # 1. Phát hiện kết thúc đề thi (CLOSING) - không ghi đè ranh giới đã đặt
            if CLOSING_REGEX.search(norm_text):
                if detected_cues:
                    detected_cues[-1].setdefault("next_boundary_t", start_t)
                closed = True
                logger.info(f"🏁 Phát hiện câu chào kết thúc bài thi nghe tại {start_t}s ('{text}')")
                continue

            # 1b. Phát hiện đoạn nghỉ giữa giờ chuẩn JLPT (N4/N3/N2/N1: "ここでちょっと休みましょう")
            if BREAK_REGEX.search(norm_text):
                if detected_cues:
                    detected_cues[-1].setdefault("next_boundary_t", start_t)
                logger.info(f"⏸️ Phát hiện đoạn nghỉ giữa giờ tại {start_t}s ('{text}')")
                continue

            # 2. Phát hiện chuyển Mondai (MONDAI regex)
            m_match = MONDAI_REGEX.search(norm_text)
            if m_match:
                val = m_match.group(1)
                new_mondai = KANJI_KANA_NUM_MAP.get(val, current_mondai)
                if new_mondai != current_mondai or not detected_cues:
                    if detected_cues:
                        # Ranh giới kết thúc cho câu cuối của Mondai trước (không ghi đè nếu đã dừng trước nhạc nghỉ)
                        detected_cues[-1].setdefault("next_boundary_t", start_t)
                    current_mondai = new_mondai
                    mondai_markers.append((current_mondai, start_t))
                    last_n = 0
                    in_example = True  # Bật cờ in_example = True cho Mondai mới
                    saw_example = False
                    example_concluded = False
                    logger.info(f"🔄 Bắt đầu Mondai {current_mondai} tại {start_t}s ('{text}'). in_example = True.")
                continue

            # 3. Trạng thái in_example: Bỏ qua giải thích và câu ví dụ mẫu
            if in_example:
                if EXAMPLE_MARKER_REGEX.search(norm_text):
                    saw_example = True
                    logger.info(f"ℹ️ Phát hiện bắt đầu câu ví dụ mẫu Mondai {current_mondai} tại {start_t}s ('{text}')")
                    continue

                # Khi MC nói 'では 始めます' / '始めます' / '始めましょう' -> Chắc chắn đã kết thúc câu ví dụ và chuẩn bị câu 1
                if re.search(r'(?:始めます|はじめます|始めましょう|はじめましょう)', norm_text):
                    in_example = False
                    example_concluded = True
                    logger.info(f"🟢 MC xướng '始めます' - Thoát hoàn toàn câu ví dụ Mondai {current_mondai} tại {start_t}s ('{text}')")
                elif EXIT_EXAMPLE_REGEX.search(norm_text):
                    example_concluded = True
                    logger.info(f"🟢 Phát hiện kết thúc câu ví dụ Mondai {current_mondai} tại {start_t}s ('{text}')")

                matched_num = self._match_question_announcement(norm_text)
                if in_example:
                    if saw_example:
                        # Nếu có câu ví dụ: chỉ cho phép thoát khi ví dụ đã kết thúc và nghe thấy xướng câu hỏi
                        if example_concluded and matched_num is not None:
                            in_example = False
                            logger.info(f"⚡ Đã thoát ví dụ Mondai {current_mondai} khi MC xướng câu {matched_num} tại {start_t}s ('{text}')")
                        else:
                            continue
                    else:
                        # Mondai không có ví dụ mẫu (hoặc MC vào thẳng câu 1..3 sau lời dẫn)
                        if matched_num is not None and matched_num <= 3:
                            in_example = False
                            logger.info(f"⚡ MC vào thẳng câu {matched_num} Mondai {current_mondai} tại {start_t}s ('{text}') -> in_example = False")
                        else:
                            continue

            # 4. Nhận diện các câu hỏi thật
            matched_num = self._match_question_announcement(norm_text)
            if matched_num is not None:
                restart = False
                if matched_num == 1 and last_n >= 2 and detected_cues:
                    detected_cues[-1].setdefault("next_boundary_t", start_t)
                    current_mondai += 1
                    mondai_markers.append((current_mondai, start_t))
                    last_n = 0
                    restart = True
                    for c in detected_cues:
                        if c["mondai_number"] == current_mondai - 1:
                            c["needs_review"] = True

                # Nhận mốc tuần tự: last_n < matched_num <= last_n + 3
                if last_n < matched_num <= last_n + 3:
                    missing = list(range(last_n + 1, matched_num)) if matched_num > last_n + 1 else []
                    new_cue = {
                        "detected_q_num": matched_num,
                        "mondai_number": current_mondai,
                        "cue_time": start_t,
                        "start_t": start_t,
                        "end_t": end_t,
                        "first_text": text,
                        "segment_texts": [text],
                        "segment_bounds": [(start_t, end_t)],
                        "missing_before": missing,
                        "inferred": False,
                        "needs_review": bool(missing) or restart,
                        "seg_index": seg_idx,
                    }
                    detected_cues.append(new_cue)
                    last_n = matched_num
                    logger.info(f"🎯 Nhận diện câu {matched_num} Mondai {current_mondai} tại {start_t}s ('{text}')")
                    continue

            # Nối segment vào câu hỏi hiện tại
            if detected_cues and detected_cues[-1]["mondai_number"] == current_mondai:
                detected_cues[-1]["segment_texts"].append(text)
                detected_cues[-1].setdefault("segment_bounds", []).append((start_t, end_t))
                detected_cues[-1]["end_t"] = end_t

        if not detected_cues:
            logger.warning("⚠️ Không tìm thấy mốc câu hỏi cụ thể nào trong segments audio.")
            return []

        # Kiểm tra mondai có tiêu đề nhưng không có câu nào
        detected_mondais = {c["mondai_number"] for c in detected_cues}
        for m_num, m_time in mondai_markers:
            if m_num not in detected_mondais:
                logger.warning(f"⚠️ Mondai {m_num} có tiêu đề nhưng không tìm thấy câu hỏi nào! Gán cờ needs_review.")
                for c in detected_cues:
                    c["needs_review"] = True

        # Vá mốc thiếu dựa trên khoảng lặng tương đồng
        detected_cues = self._patch_missing_cues(detected_cues, segments)
        self._flag_suspicious_cues(detected_cues, segments)

        num_cues = len(detected_cues)
        # Bước A: Gán audio_start_time cho tất cả các câu: mốc segment xướng câu trừ 0.5s
        for cue in detected_cues:
            cue["audio_start"] = round(max(0.0, cue["start_t"] - head_pad), 2)

        # Bước B: Gán audio_end_time theo State Machine tuần tự chuẩn xác:
        # audio_end_time của câu N chính là audio_start_time của câu N+1 trừ đi 0.5s
        results = []
        for idx in range(num_cues):
            cue = detected_cues[idx]
            audio_start = cue["audio_start"]

            if idx + 1 < num_cues and detected_cues[idx + 1]["mondai_number"] == cue["mondai_number"]:
                # Trong cùng một Mondai: audio_end của câu N = audio_start của câu N+1 - 0.6s
                # (Vì audio_start đã lùi 1.2s trước cue nên khoảng cách tới tiếng xướng câu sau là 1.8s, tuyệt đối không bị dính)
                next_start = detected_cues[idx + 1]["audio_start"]
                audio_end = round(max(audio_start + 5.0, next_start - 0.6), 2)
            else:
                # Riêng câu cuối cùng của Mondai:
                # Kết thúc khi MC thông báo sang Mondai tiếp theo, hoặc câu chào kết thúc
                boundary_t = cue.get("next_boundary_t")
                if boundary_t is not None:
                    audio_end = round(max(audio_start + 10.0, boundary_t - 0.8), 2)
                elif idx + 1 < num_cues:
                    # Chuyển sang Mondai tiếp theo
                    audio_end = round(max(audio_start + 10.0, detected_cues[idx + 1]["audio_start"] - 0.8), 2)
                else:
                    # Câu cuối cùng của đề thi
                    if total_duration > 0.0:
                        audio_end = round(max(audio_start + 10.0, total_duration - 0.5), 2)
                    else:
                        audio_end = round(cue["end_t"] + 5.0, 2)

            needs_review = cue.get("needs_review", False)
            if audio_end - audio_start > max_len_warn:
                needs_review = True

            full_transcript = " ".join(cue["segment_texts"]).strip()
            m_code = self._map_mondai_code(cue["mondai_number"], jlpt_level=jlpt_level)
            num_opts = 3 if m_code in ["UTTERANCE_EXPRESSIONS", "QUICK_RESPONSE"] else 4
            opts = [
                {"option_key": k, "option_text": f"選択肢 {k}", "is_correct": False}
                for k in range(1, num_opts + 1)
            ]

            results.append({
                "question_number": idx + 1,
                "raw_question_number": cue.get("detected_q_num") or (idx + 1),
                "mondai_code": m_code,
                "question_text": f"Câu hỏi nghe số {idx + 1}",
                "audio_start_time": audio_start,
                "audio_end_time": audio_end,
                "transcript_jp": full_transcript,
                "explanation_vi": "Nghe đoạn hội thoại và chọn đáp án chính xác.",
                "options": opts,
                "needs_review": needs_review,
                "inferred": cue.get("inferred", False),
                "_seg_bounds": list(cue.get("segment_bounds") or []),
                "_seg_texts": list(cue.get("segment_texts") or []),
            })

        return results

    def _map_mondai_code(self, mondai_num: int, jlpt_level: str = "N3") -> str:
        """Chuyển đổi số Mondai sang mã hệ thống chuẩn xác theo từng cấp độ JLPT (N1-N5)."""
        lvl = (jlpt_level or "N3").upper()
        if lvl in ["N4", "N5"]:
            # N4, N5 có 4 Mondai: 1. Nhiệm vụ, 2. Điểm chính, 3. Phát ngôn (Tranh), 4. Phản xạ nhanh
            mapping = {
                1: "TASK_BASED",
                2: "KEY_POINT",
                3: "UTTERANCE_EXPRESSIONS",
                4: "QUICK_RESPONSE",
            }
            return mapping.get(mondai_num, "TASK_BASED")
        elif lvl in ["N1", "N2"]:
            # N1, N2 có 5 Mondai: 1. Nhiệm vụ, 2. Điểm chính, 3. Khái quát, 4. Phản xạ nhanh, 5. Tổng hợp
            mapping = {
                1: "TASK_BASED",
                2: "KEY_POINT",
                3: "GENERAL_OUTLINE",
                4: "QUICK_RESPONSE",
                5: "INTEGRATED_LISTENING",
            }
            return mapping.get(mondai_num, "TASK_BASED")
        else:  # N3
            # N3 có 5 Mondai: 1. Nhiệm vụ, 2. Điểm chính, 3. Khái quát, 4. Phát ngôn, 5. Phản xạ nhanh
            mapping = {
                1: "TASK_BASED",
                2: "KEY_POINT",
                3: "GENERAL_OUTLINE",
                4: "UTTERANCE_EXPRESSIONS",
                5: "QUICK_RESPONSE",
            }
            return mapping.get(mondai_num, "TASK_BASED")

    @staticmethod
    def _transcript_similarity(text_a: str, text_b: str) -> float:
        """Tính độ tương đồng bigram tiếng Nhật (0..1) giữa 2 transcript (bỏ khung câu dẫn lặp lại của MC)."""
        def _clean(t: str) -> str:
            t = re.sub(r'(?:男の人|女の人|男の学生|女の学生|男の先生|女の先生|先生|学生|店員|係の人|男|女)\s*[:：]', '', t or '')
            # Loại bỏ các cụm câu dẫn boilerplate lặp lại giống nhau ở mọi câu cùng Mondai
            t = re.sub(
                r'(?:男の(?:人|学生|留学生|先生)|女の(?:人|学生|留学生|先生)|先生|学生|係の人)と'
                r'(?:男の(?:人|学生|留学生|先生)|女の(?:人|学生|留学生|先生)|先生|学生|係の人)が話しています'
                r'|話しています|何と言いますか|なんと言いますか|質問を聞いてください',
                '',
                t,
            )
            # Giữ Kanji, Hiragana, Katakana, chữ số
            return re.sub(r'[^\u3040-\u30ff\u4e00-\u9faf0-9０-９]', '', t).translate(FULLWIDTH_DIGITS_TRANS)

        ca, cb = _clean(text_a), _clean(text_b)
        if len(ca) < 4 or len(cb) < 4:
            return 0.0
        ba = {ca[i : i + 2] for i in range(len(ca) - 1)}
        bb = {cb[i : i + 2] for i in range(len(cb) - 1)}
        if not ba or not bb:
            return 0.0
        inter = len(ba & bb)
        return (2.0 * inter) / (len(ba) + len(bb))

    def _align_gemini_with_vad_timestamps(
        self,
        gemini_questions: List[Dict[str, Any]],
        vad_questions: List[Dict[str, Any]],
        expected_counts_by_mondai: Optional[Dict[str, int]] = None,
    ) -> List[Dict[str, Any]]:
        """
        Đồng bộ mốc thời gian VAD (chính xác từng giây) vào danh sách câu hỏi Gemini.
        - Loại bỏ câu ví dụ mẫu ('例') kể cả khi Gemini không ghi chữ '例' (nhờ đối chiếu nội dung với VAD).
        - Ghép câu theo độ tương đồng nội dung transcript để tuyệt đối không lệch text ↔ audio.
        """
        # 1. Loại bỏ các câu ví dụ mẫu rõ ràng theo từ khóa
        clean_gq = []
        for gq in gemini_questions:
            txt = (str(gq.get("question_text", "")) + " " + str(gq.get("transcript_jp", "")) + " " + str(gq.get("explanation_vi", ""))).lower()
            is_example = any(k in txt for k in ["一番いいものは", "いちばんいいものは", "練習しましょう", "では練習", "例題"]) or (gq.get("question_text", "").strip() in ["例", "れい", "例（れい）"])
            if is_example:
                logger.info(f"🗑️ Loại bỏ câu ví dụ mẫu khỏi Gemini: {txt[:60]}...")
                continue
            clean_gq.append(gq)
        gemini_questions = clean_gq

        num_gemini = len(gemini_questions)
        num_vad = len(vad_questions)
        logger.info(f"🔄 Đồng bộ timestamp theo từng Mondai: Gemini ({num_gemini} câu) ↔ VAD ({num_vad} câu)")

        gq_by_mondai: Dict[str, List[Dict[str, Any]]] = {}
        for q in gemini_questions:
            gq_by_mondai.setdefault(q.get("mondai_code", "TASK_BASED"), []).append(q)

        vq_by_mondai: Dict[str, List[Dict[str, Any]]] = {}
        for q in vad_questions:
            vq_by_mondai.setdefault(q.get("mondai_code", "TASK_BASED"), []).append(q)

        all_mondais = []
        for m in vq_by_mondai.keys():
            if m not in all_mondais:
                all_mondais.append(m)
        for m in gq_by_mondai.keys():
            if m not in all_mondais:
                all_mondais.append(m)

        import statistics
        aligned_results: List[Dict[str, Any]] = []
        for m_code in all_mondais:
            g_list = list(gq_by_mondai.get(m_code, []))
            v_list = list(vq_by_mondai.get(m_code, []))

            if not g_list and v_list:
                for vq in v_list:
                    vq_copy = dict(vq)
                    vq_copy.pop("_seg_bounds", None)
                    vq_copy.pop("_seg_texts", None)
                    vq_copy["needs_review"] = True
                    aligned_results.append(vq_copy)
                continue

            # Lọc câu ví dụ '例' ẩn ở đầu Mondai của Gemini bằng đối chiếu nội dung với câu 1 VAD
            v0_qnum = 1
            if v_list:
                try:
                    v0_qnum = int(v_list[0].get("detected_q_num") or v_list[0].get("raw_question_number") or 1)
                except (ValueError, TypeError):
                    v0_qnum = 1
            if len(g_list) >= 2 and v_list and v0_qnum == 1:
                v0_txt = f"{v_list[0].get('question_text', '')} {v_list[0].get('transcript_jp', '')}"
                g0_txt = f"{g_list[0].get('question_text', '')} {g_list[0].get('transcript_jp', '')}"
                g1_txt = f"{g_list[1].get('question_text', '')} {g_list[1].get('transcript_jp', '')}"
                s0 = self._transcript_similarity(g0_txt, v0_txt)
                s1 = self._transcript_similarity(g1_txt, v0_txt)
                if s0 < 0.25 and s1 >= 0.35 and s1 > s0 + 0.15:
                    logger.info(
                        f"🗑️ [CONTENT-FILTER] Loại bỏ câu ví dụ mẫu '例' bị Gemini lọt vào đầu {m_code} "
                        f"(sim0={s0:.2f} vs sim1={s1:.2f}: '{g_list[0].get('question_text', '')[:40]}')"
                    )
                    g_list = g_list[1:]

            # Nếu có v_list: ghép từng câu VAD với câu Gemini khớp nội dung nhất (tránh lệch toàn Mondai)
            if v_list:
                used_g: set[int] = set()
                mondai_aligned: List[Dict[str, Any]] = []

                for v_idx, vq in enumerate(v_list):
                    q_num = vq.get("detected_q_num") or vq.get("raw_question_number") or (v_idx + 1)
                    try:
                        q_num = int(q_num)
                    except (ValueError, TypeError):
                        q_num = v_idx + 1

                    v_txt = f"{vq.get('question_text', '')} {vq.get('transcript_jp', '')}"
                    best_gi = None
                    best_sim = 0.0
                    for gi, gq in enumerate(g_list):
                        if gi in used_g:
                            continue
                        g_txt = f"{gq.get('question_text', '')} {gq.get('transcript_jp', '')}"
                        sim = self._transcript_similarity(g_txt, v_txt)
                        if sim > best_sim:
                            best_sim = sim
                            best_gi = gi

                    if best_gi is not None and best_sim >= 0.35:
                        used_g.add(best_gi)
                        gq = g_list[best_gi]
                        res_q = dict(gq)
                        res_q["raw_question_number"] = q_num
                        res_q["audio_start_time"] = vq["audio_start_time"]
                        res_q["audio_end_time"] = vq["audio_end_time"]
                        if vq.get("_seg_bounds"):
                            res_q["_seg_bounds"] = vq["_seg_bounds"]
                        if vq.get("_seg_texts"):
                            res_q["_seg_texts"] = vq["_seg_texts"]
                        if vq.get("needs_review"):
                            res_q["needs_review"] = True
                        if vq.get("inferred"):
                            res_q["inferred"] = True
                        if len(res_q.get("transcript_jp", "")) < 10 and vq.get("transcript_jp"):
                            res_q["transcript_jp"] = vq["transcript_jp"]
                    else:
                        # Không có câu Gemini nào khớp nội dung -> giữ nguyên câu VAD để Gemini Text hiệu đính đúng audio
                        res_q = dict(vq)
                        res_q["raw_question_number"] = q_num
                        res_q["needs_review"] = True

                    mondai_aligned.append(res_q)

                # Chỉ xét các câu Gemini thừa ở ĐUÔI (sau max_used) để tách câu cuối VAD nếu bị nuốt,
                # tuyệt đối không kéo câu chưa khớp ở đầu/giữa (như câu ví dụ '例') gắn vào đuôi thành câu thừa!
                exp_cnt = (expected_counts_by_mondai or {}).get(m_code)
                max_used = max(used_g, default=-1)
                remaining_g = [g_list[gi] for gi in range(max_used + 1, len(g_list))]
                if remaining_g and mondai_aligned:
                    for extra_g in remaining_g:
                        prev_q = mondai_aligned[-1]
                        if prev_q.get("audio_start_time") is None or prev_q.get("audio_end_time") is None:
                            continue
                        try:
                            prev_raw_for_rem = int(prev_q.get("raw_question_number") or 0)
                        except (ValueError, TypeError):
                            prev_raw_for_rem = 0
                        if exp_cnt and prev_raw_for_rem >= exp_cnt:
                            break
                        p_st = float(prev_q["audio_start_time"])
                        p_et = float(prev_q["audio_end_time"])
                        p_dur = p_et - p_st
                        other_durs = [
                            float(q["audio_end_time"]) - float(q["audio_start_time"])
                            for q in mondai_aligned[:-1]
                            if q.get("audio_start_time") is not None and q.get("audio_end_time") is not None
                        ]
                        ref_med = statistics.median(other_durs) if other_durs else 60.0
                        floor_dur = 25.0 if other_durs else 85.0
                        if p_dur <= max(ref_med * 1.45, floor_dur):
                            continue
                        bounds = prev_q.get("_seg_bounds") or []
                        win_lo = p_st + p_dur * 0.30
                        win_hi = p_st + p_dur * 0.75
                        best_gap = 0.0
                        best_split_t: Optional[float] = None
                        best_bi = -1
                        for bi in range(1, len(bounds)):
                            g_len = float(bounds[bi][0]) - float(bounds[bi - 1][1])
                            if win_lo <= float(bounds[bi][0]) <= win_hi and g_len > best_gap:
                                best_gap = g_len
                                best_split_t = float(bounds[bi][0])
                                best_bi = bi
                        new_q = dict(extra_g)
                        new_q["raw_question_number"] = int(prev_q.get("raw_question_number") or len(mondai_aligned)) + 1
                        new_q["needs_review"] = True
                        if best_split_t is not None and best_gap >= 3.5:
                            prev_q["audio_end_time"] = round(max(p_st + 5.0, best_split_t - 1.8), 2)
                            new_q["audio_start_time"] = round(max(p_st + 5.0, best_split_t - 1.2), 2)
                            new_q["audio_end_time"] = round(p_et, 2)
                            if best_bi > 0:
                                new_q["_seg_bounds"] = bounds[best_bi:]
                                prev_q["_seg_bounds"] = bounds[:best_bi]
                                seg_texts = prev_q.get("_seg_texts") or []
                                if len(seg_texts) == len(bounds):
                                    new_q["_seg_texts"] = seg_texts[best_bi:]
                                    prev_q["_seg_texts"] = seg_texts[:best_bi]
                        else:
                            mid_t = round(p_st + p_dur * 0.5, 2)
                            prev_q["audio_end_time"] = round(mid_t - 0.6, 2)
                            new_q["audio_start_time"] = mid_t
                            new_q["audio_end_time"] = round(p_et, 2)
                        mondai_aligned.append(new_q)

                # Lớp bảo vệ bổ sung (N5-N1): Nếu PDF/正答表 cho biết Mondai này có expected_count câu
                # nhưng cả Whisper lẫn Gemini đều bị thiếu ở đuôi (khiến đoạn cuối kéo dài bất thường, nuốt 2 câu),
                # tự động tách tại khoảng lặng nội bộ lớn nhất và đặt transcript Gemini về đúng nửa khớp audio.
                exp_cnt = (expected_counts_by_mondai or {}).get(m_code)
                while exp_cnt and len(mondai_aligned) < exp_cnt and mondai_aligned:
                    prev_q = mondai_aligned[-1]
                    if prev_q.get("audio_start_time") is None or prev_q.get("audio_end_time") is None:
                        break
                    # Nếu câu cuối đã có số thứ tự >= exp_cnt (tức câu bị thiếu nằm ở giữa Mondai chứ không phải ở đuôi),
                    # không tách câu cuối để tránh sinh số câu vượt quá exp_cnt.
                    try:
                        prev_raw_num = int(prev_q.get("raw_question_number") or 0)
                    except (ValueError, TypeError):
                        prev_raw_num = 0
                    if prev_raw_num >= exp_cnt:
                        break

                    p_st = float(prev_q["audio_start_time"])
                    p_et = float(prev_q["audio_end_time"])
                    p_dur = p_et - p_st
                    other_durs = [
                        float(q["audio_end_time"]) - float(q["audio_start_time"])
                        for q in mondai_aligned[:-1]
                        if q.get("audio_start_time") is not None and q.get("audio_end_time") is not None
                    ]
                    default_med = 28.0 if m_code == "QUICK_RESPONSE" else (38.0 if m_code == "UTTERANCE_EXPRESSIONS" else 60.0)
                    ref_med = statistics.median(other_durs) if other_durs else default_med
                    if m_code == "QUICK_RESPONSE":
                        floor_dur = 45.0
                    elif m_code == "UTTERANCE_EXPRESSIONS":
                        floor_dur = 75.0
                    elif m_code == "INTEGRATED_LISTENING":
                        floor_dur = 180.0
                    else:
                        floor_dur = 105.0
                    if p_dur <= max(ref_med * 1.55, floor_dur):
                        break

                    bounds = prev_q.get("_seg_bounds") or []
                    seg_texts = prev_q.get("_seg_texts") or []
                    win_lo = p_st + p_dur * 0.30
                    win_hi = p_st + p_dur * 0.75
                    best_gap = -1.0
                    best_split_t = None
                    best_bi = -1
                    for bi in range(1, len(bounds)):
                        g_len = float(bounds[bi][0]) - float(bounds[bi - 1][1])
                        if win_lo <= float(bounds[bi][0]) <= win_hi and g_len > best_gap:
                            best_gap = g_len
                            best_split_t = float(bounds[bi][0])
                            best_bi = bi

                    # Nếu không tìm thấy khoảng lặng >= 1.5s trong [30%, 75%], chọn ranh giới segment gần (p_st + ref_med)
                    # hoặc chia đôi theo tỷ lệ nếu segment quá thưa (đoạn đã dài > 1.55x median và PDF/正答表 xác nhận thiếu câu).
                    used_gap_split = best_split_t is not None and best_gap >= 1.5
                    if not used_gap_split:
                        target_t = p_st + min(ref_med, p_dur * 0.5)
                        closest_dist = float("inf")
                        for bi in range(1, len(bounds)):
                            st_b = float(bounds[bi][0])
                            if win_lo <= st_b <= win_hi:
                                dist = abs(st_b - target_t)
                                if dist < closest_dist:
                                    closest_dist = dist
                                    best_split_t = st_b
                                    best_bi = bi
                        if best_split_t is None:
                            best_split_t = round(p_st + p_dur * 0.5, 2)
                            best_bi = next(
                                (bi for bi, b in enumerate(bounds) if float(b[0]) >= best_split_t),
                                -1,
                            )

                    next_raw_num = (prev_raw_num if prev_raw_num > 0 else len(mondai_aligned)) + 1
                    has_seg_split = best_bi > 0 and len(seg_texts) == len(bounds)
                    first_txt = " ".join(seg_texts[:best_bi]).strip() if has_seg_split else ""
                    second_txt = " ".join(seg_texts[best_bi:]).strip() if has_seg_split else ""
                    num_opts = 3 if m_code in ("UTTERANCE_EXPRESSIONS", "QUICK_RESPONSE") else 4
                    blank_opts = [
                        {"option_key": k, "option_text": f"選択肢 {k}", "is_correct": False}
                        for k in range(1, num_opts + 1)
                    ]

                    tail_start = round(max(p_st + 5.0, best_split_t - (1.2 if used_gap_split else 0.0)), 2)
                    prev_end = round(max(p_st + 5.0, best_split_t - (1.8 if used_gap_split else 0.6)), 2)
                    tail_q: Dict[str, Any] = {
                        "question_number": len(mondai_aligned) + 1,
                        "raw_question_number": next_raw_num,
                        "mondai_code": m_code,
                        "question_text": f"Câu hỏi nghe số {next_raw_num}",
                        "audio_start_time": tail_start,
                        "audio_end_time": round(p_et, 2),
                        "transcript_jp": second_txt,
                        "explanation_vi": "Nghe đoạn hội thoại và chọn đáp án chính xác.",
                        "options": blank_opts,
                        "needs_review": True,
                        "inferred": True,
                        "_seg_bounds": bounds[best_bi:] if best_bi > 0 else [],
                        "_seg_texts": seg_texts[best_bi:] if has_seg_split else [],
                    }
                    prev_q["audio_end_time"] = prev_end
                    if best_bi > 0:
                        prev_q["_seg_bounds"] = bounds[:best_bi]
                    if has_seg_split:
                        prev_q["_seg_texts"] = seg_texts[:best_bi]

                    # Kiểm tra xem transcript Gemini đang gắn trên prev_q thực chất khớp nửa sau (tail_q) hay nửa đầu (prev_q)
                    prev_is_gemini = not str(prev_q.get("question_text", "")).strip().startswith("Câu hỏi nghe số ")
                    if prev_is_gemini and first_txt and second_txt:
                        prev_g_txt = f"{prev_q.get('question_text', '')} {prev_q.get('transcript_jp', '')}"
                        sim_first = self._transcript_similarity(prev_g_txt, first_txt)
                        sim_second = self._transcript_similarity(prev_g_txt, second_txt)
                        if sim_second >= 0.35 and sim_second > sim_first + 0.15:
                            tail_q["question_text"] = prev_q.get("question_text", tail_q["question_text"])
                            tail_q["transcript_jp"] = prev_q.get("transcript_jp", second_txt)
                            tail_q["explanation_vi"] = prev_q.get("explanation_vi", tail_q["explanation_vi"])
                            if prev_q.get("options"):
                                tail_q["options"] = prev_q["options"]
                            prev_q["question_text"] = f"Câu hỏi nghe số {prev_q.get('raw_question_number') or len(mondai_aligned)}"
                            prev_q["transcript_jp"] = first_txt
                            prev_q["explanation_vi"] = "Nghe đoạn hội thoại và chọn đáp án chính xác."
                            prev_q["options"] = [
                                {"option_key": k, "option_text": f"選択肢 {k}", "is_correct": False}
                                for k in range(1, num_opts + 1)
                            ]

                    prev_q["needs_review"] = True
                    mondai_aligned.append(tail_q)
                    logger.info(
                        f"✂️ [TAIL-SPLIT-EXPECTED] Tách câu cuối bị gộp của {m_code} tại {best_split_t:.2f}s "
                        f"(gap={best_gap:.2f}s, {len(mondai_aligned)}/{exp_cnt} câu)"
                    )

                for mq in mondai_aligned:
                    mq.pop("_seg_bounds", None)
                    mq.pop("_seg_texts", None)
                    st_val = mq.get("audio_start_time")
                    et_val = mq.get("audio_end_time")
                    if st_val is not None and et_val is not None:
                        try:
                            st_f = round(float(st_val), 2)
                            et_f = round(float(et_val), 2)
                            if et_f <= st_f:
                                et_f = round(st_f + 45.0, 2)
                            elif et_f - st_f > 240.0:
                                mq["needs_review"] = True
                            mq["audio_start_time"] = st_f
                            mq["audio_end_time"] = et_f
                        except (ValueError, TypeError):
                            mq["audio_start_time"] = None
                            mq["audio_end_time"] = None
                aligned_results.extend(mondai_aligned)
            else:
                # Chỉ có Gemini (không có VAD cho Mondai này)
                for gi, gq in enumerate(g_list, start=1):
                    res_q = dict(gq)
                    res_q["raw_question_number"] = res_q.get("raw_question_number") or gi
                    res_q["needs_review"] = True
                    aligned_results.append(res_q)

        # Đánh lại số thứ tự câu hỏi: với Listening, mỗi Mondai mới bắt đầu lại từ 1
        current_mondai = None
        mondai_q_num = 1
        for q in aligned_results:
            m_code = q.get("mondai_code", "")
            if current_mondai is None or current_mondai != m_code:
                current_mondai = m_code
                mondai_q_num = 1
            q["question_number"] = mondai_q_num
            mondai_q_num += 1

        return aligned_results

    def _fallback_vad_silence_slicer(self, audio_file_path: str) -> List[Dict[str, Any]]:
        """Fallback an toàn khi cả Whisper và Gemini đều không trích xuất được câu hỏi."""
        logger.error(f"❌ Không thể trích xuất câu hỏi từ file audio: {audio_file_path}")
        return []
