"""
Deterministic spatial PDF parser cho bảng đáp án chính thức JLPT (正答表 - Seitouhyou).

Hỗ trợ tổng quát mọi cấp độ JLPT N5, N4, N3, N2, N1 (suy ra từ `JLPT_STRUCTURE_SPEC`):
  - N5 / N4 / N3: 3 phần (VOCABULARY, GRAMMAR_READING, LISTENING)
  - N2 / N1:      2 phần (KNOWLEDGE_READING, LISTENING)

Hoạt động:
  - Dùng PyMuPDF `get_text("words")` lấy tọa độ (x, y) chính xác từng ô trên từng trang.
  - Tự động lọc số trang/footer ở mép trang, bỏ qua dòng furigana nhỏ (vd: れい, もんだい),
    nhận diện tiêu đề phần thi (`●言語知識...`, `●聴解`) và từng bảng `問題1..N`.
  - Hỗ trợ cả bố cục 1 cột, 2 cột song song (có kiểm tra rãnh dọc rõ ràng), nhãn `問題N` căn giữa `rowspan=2`,
    và bảng tiêu đề 2 tầng N1/N2 (`問題5 | 1 | 2 | 3` + `質問1 | 質問2`).
  - Fail-safe tuyệt đối: nếu phát hiện bất kỳ trang scan rỗng, phần thi hoặc `問題N` nào không ghép được
    trọn vẹn đáp án -> trả về `None` để caller fallback sang Gemini Vision (tuyệt đối không trả dữ liệu thiếu/lệch).
"""

from __future__ import annotations

import logging
import re
from typing import Any, Dict, List, Optional, Set, Tuple

logger = logging.getLogger("kanji_ai")

# Chuẩn hóa chữ số toàn giác, ngoặc, mọi biến thể gạch ngang Unicode và số khoanh tròn ①②③④
_FW_TRANS = str.maketrans(
    "０１２３４５６７８９（）・－―‐−–—ー：①②③④",
    "0123456789()・-------:1234",
)

_HEADER_ROW_LABELS = {"番号", "問題番号", "問", "no", "no.", "q", "q."}
_ANSWER_ROW_LABELS = {"正答", "解答", "答", "答え", "ans", "ans.", "answer"}
_KANA_ONLY_RE = re.compile(r"^[ぁ-んァ-ヶー・\s]+$")


def _norm(s: str) -> str:
    return (s or "").translate(_FW_TRANS).strip()


def _is_example_token(txt: str) -> bool:
    t = _norm(txt)
    return ("例" in t) or (t.lower() in ("rei", "ex", "example"))


def _strip_optional_row_label(
    cells: List[Tuple[float, str]],
    labels: Set[str],
) -> List[Tuple[float, str]]:
    if len(cells) >= 2 and _norm(cells[0][1]).lower() in labels:
        return cells[1:]
    return cells


def _detect_section_from_line(line_text: str) -> Optional[str]:
    """Nhận diện tiêu đề phần thi JLPT từ một dòng văn bản (tổng quát N5..N1)."""
    t = re.sub(r"\s+", "", _norm(line_text))
    if not t:
        return None
    has_bullet = "●" in t or "■" in t or "◆" in t or "【" in t
    if "聴解" in t and (has_bullet or len(t) <= 10):
        return "LISTENING"
    has_vocab = ("文字" in t) or ("語彙" in t)
    has_gram_or_read = ("文法" in t) or ("読解" in t)
    if has_vocab and has_gram_or_read:
        # N1 & N2 gộp chung: 言語知識（文字・語彙・文法）・読解
        return "KNOWLEDGE_READING"
    if has_vocab and ("言語知識" in t or has_bullet or len(t) <= 14):
        return "VOCABULARY"
    if has_gram_or_read and ("言語知識" in t or has_bullet or len(t) <= 16):
        return "GRAMMAR_READING"
    return None


def _parse_answer_digit(txt: str) -> Optional[int]:
    """Trả về đáp án 1..4 (hỗ trợ cả dạng '(3)' của câu ví dụ), hoặc None nếu không phải đáp án."""
    t = _norm(txt)
    m = re.fullmatch(r"\(?([1-4])\)?", t)
    return int(m.group(1)) if m else None


def _is_answer_row(cells: List[Tuple[float, str]]) -> bool:
    """Kiểm tra một hàng có phải hàng đáp án (chỉ gồm 1..4, hoặc '-' ở cột ví dụ) hay không."""
    cleaned = _strip_optional_row_label(cells, _ANSWER_ROW_LABELS)
    if not cleaned:
        return False
    digit_count = 0
    for _, txt in cleaned:
        t = _norm(txt)
        if _parse_answer_digit(t) is not None:
            digit_count += 1
        elif t in ("-", "x", "X", "×", "※"):
            # Cho phép ký hiệu gạch ngang/không tính điểm ở ô 例 (sẽ kiểm tra nghiêm ngặt khi ghép cột)
            continue
        else:
            return False
    return digit_count >= 1


def _is_question_header_cell(txt: str) -> bool:
    """Ô hợp lệ trên hàng tiêu đề số câu: '例', số nguyên 1..99, hoặc dạng '3-1' / '質問1'."""
    t = _norm(txt)
    if not t:
        return False
    if _is_example_token(t):
        return True
    if re.fullmatch(r"\d{1,2}", t):
        val = int(t)
        return 1 <= val <= 99
    if re.fullmatch(r"\d{1,2}[-_]\d{1,2}", t):
        return True
    if re.fullmatch(r"(?:質問|問)\d{1,2}", t):
        return True
    return False


def _is_subheader_row(cells: List[Tuple[float, str]]) -> bool:
    """Nhận diện hàng tiêu đề phụ 2 tầng (vd N1/N2 Mondai 5: '質問1 | 質問2')."""
    if not cells:
        return False
    return all(re.fullmatch(r"(?:質問|問)\d{1,2}", _norm(txt)) is not None for _, txt in cells)


def _is_question_header_row(cells: List[Tuple[float, str]]) -> bool:
    """
    Kiểm tra hàng tiêu đề số câu hỏi.
    Yêu cầu các số câu thuần túy (bỏ qua '例') phải tăng dần nghiêm ngặt để không bao giờ
    nhận nhầm hàng đáp án (vd '2 1 4 3' hay '3 3 1 2') thành hàng tiêu đề câu hỏi.
    """
    cleaned = _strip_optional_row_label(cells, _HEADER_ROW_LABELS)
    if not cleaned:
        return False
    if not all(_is_question_header_cell(txt) for _, txt in cleaned):
        return False

    numeric_vals: List[int] = []
    has_non_example = False
    for _, txt in cleaned:
        t = _norm(txt)
        if _is_example_token(t):
            continue
        has_non_example = True
        if re.fullmatch(r"\d{1,2}", t):
            numeric_vals.append(int(t))

    if not has_non_example:
        return False

    # Nếu có >= 2 số câu thuần túy trên hàng, chúng bắt buộc phải tăng dần nghiêm ngặt
    if len(numeric_vals) >= 2:
        for i in range(1, len(numeric_vals)):
            if numeric_vals[i] <= numeric_vals[i - 1]:
                return False

    return True


def _merge_parent_and_subheaders(
    parent_cells: List[Tuple[float, str]],
    sub_cells: List[Tuple[float, str]],
) -> List[Tuple[float, str]]:
    """
    Hợp nhất hàng tiêu đề chính (vd '1 | 2 | 3') với hàng tiêu đề phụ bên dưới (vd '質問1 | 質問2')
    theo trục X để tạo ra hàng tiêu đề phẳng ('1 | 2 | 3-1 | 3-2').
    """
    parent_clean = _strip_optional_row_label(parent_cells, _HEADER_ROW_LABELS)
    if not parent_clean or not sub_cells:
        return parent_clean

    # Gán mỗi ô sub-header cho ô parent gần nhất theo X
    children_by_parent: Dict[int, List[Tuple[float, str]]] = {}
    for sx, s_txt in sub_cells:
        best_p = min(range(len(parent_clean)), key=lambda pi: abs(parent_clean[pi][0] - sx))
        if abs(parent_clean[best_p][0] - sx) <= 60.0:
            children_by_parent.setdefault(best_p, []).append((sx, s_txt))

    if not children_by_parent:
        return parent_clean

    merged: List[Tuple[float, str]] = []
    for p_idx, (px, p_txt) in enumerate(parent_clean):
        p_norm = _norm(p_txt)
        kids = children_by_parent.get(p_idx)
        if kids:
            kids.sort(key=lambda item: item[0])
            for k_i, (kx, _) in enumerate(kids, start=1):
                merged.append((kx, f"{p_norm}-{k_i}"))
        else:
            merged.append((px, p_norm))
    merged.sort(key=lambda item: item[0])
    return merged


def _pair_header_and_answer_rows(
    header_cells: List[Tuple[float, str]],
    answer_cells: List[Tuple[float, str]],
) -> Optional[List[Tuple[str, int]]]:
    """
    Ghép từng ô tiêu đề câu hỏi (trên) với ô đáp án 1..4 (dưới) theo tọa độ x_center.
    Trả về `None` nếu phát hiện ô đáp án không khớp được cột tiêu đề (hoặc thiếu số đáp án hợp lệ)
    để tránh trả dữ liệu thiếu/lệch.
    """
    h_clean = _strip_optional_row_label(header_cells, _HEADER_ROW_LABELS)
    a_clean = _strip_optional_row_label(answer_cells, _ANSWER_ROW_LABELS)
    if not h_clean or not a_clean:
        return None

    pairs: List[Tuple[str, int]] = []
    # 1. Trường hợp phổ biến nhất: cùng số cột và căn thẳng hàng theo x_center
    if len(h_clean) == len(a_clean):
        xs_ok = all(abs(h_clean[i][0] - a_clean[i][0]) <= 28.0 for i in range(len(h_clean)))
        if xs_ok:
            for (_, h_txt), (_, a_txt) in zip(h_clean, a_clean):
                h_norm = _norm(h_txt)
                if _is_example_token(h_norm):
                    continue
                ans_val = _parse_answer_digit(a_txt)
                if ans_val is None:
                    return None
                pairs.append((h_norm, ans_val))
            return pairs if pairs else None

    # 2. Trường hợp tổng quát (kể cả cột gộp N1/N2): mỗi ô đáp án phải tìm được đúng 1 ô tiêu đề gần nhất
    used_counts: Dict[int, int] = {}
    for ax, a_txt in a_clean:
        best_idx = min(range(len(h_clean)), key=lambda hi: abs(h_clean[hi][0] - ax))
        if abs(h_clean[best_idx][0] - ax) > 45.0:
            # Có ô đáp án rơi ngoài mọi cột tiêu đề -> bố cục bất thường, từ chối ghép nửa vời
            return None
        h_norm = _norm(h_clean[best_idx][1])
        if _is_example_token(h_norm):
            continue
        ans_val = _parse_answer_digit(a_txt)
        if ans_val is None:
            return None
        used_counts[best_idx] = used_counts.get(best_idx, 0) + 1
        key = h_norm if used_counts[best_idx] == 1 else f"{h_norm}-{used_counts[best_idx]}"
        pairs.append((key, ans_val))

    # Đảm bảo không bỏ sót cột câu hỏi không phải 例 nào trong hàng tiêu đề
    non_example_headers = sum(1 for _, ht in h_clean if not _is_example_token(ht))
    if len(used_counts) < non_example_headers:
        return None

    return pairs if pairs else None


def _filter_furigana_and_margin_words(
    raw_words: List[Tuple[Any, ...]],
    page_h: float,
) -> List[Tuple[float, float, float, float, str]]:
    """
    Lọc bỏ số trang/footer ở mép ngoài cùng và các token furigana thuần Kana siêu nhỏ
    nằm sát trên tiêu đề (vd: 'れい' trên '例', 'もんだい' trên '問題') để không phá hàng tiêu đề.
    """
    if not raw_words:
        return []

    heights = [float(w[3]) - float(w[1]) for w in raw_words if (float(w[3]) - float(w[1])) > 0.5]
    median_h = sorted(heights)[len(heights) // 2] if heights else 10.0
    furigana_h_cutoff = min(7.0, median_h * 0.62)

    kept: List[Tuple[float, float, float, float, str]] = []
    for w in raw_words:
        x0, y0, x1, y1, txt = float(w[0]), float(w[1]), float(w[2]), float(w[3]), str(w[4])
        norm_t = _norm(txt)
        h = y1 - y0

        # Chỉ lọc mép trên/dưới rất sát biên nếu là số trang, tiêu đề chạy hoặc ký hiệu trang
        is_near_top = y0 < page_h * 0.025
        is_near_bottom = y1 > page_h * 0.965
        if is_near_top or is_near_bottom:
            if re.fullmatch(r"[-・]?\d{1,3}[-・]?|\d+/\d+|正答表|解答|N[1-5]", norm_t):
                continue

        # Bỏ các token furigana thuần Kana cỡ chữ nhỏ (vd: れい, もんだい)
        if h < furigana_h_cutoff and _KANA_ONLY_RE.match(norm_t):
            continue

        kept.append((x0, y0, x1, y1, txt))
    return kept


def _group_words_into_rows(
    words: List[Tuple[float, float, float, float, str]],
    y_tolerance: float = 4.5,
) -> List[Tuple[float, List[Tuple[float, str]]]]:
    """Gom danh sách word (x0, y0, x1, y1, text) thành các hàng ngang theo tọa độ y."""
    if not words:
        return []
    sorted_w = sorted(words, key=lambda w: (w[1], w[0]))
    rows: List[Tuple[float, List[Tuple[float, str]]]] = []
    cur_y = sorted_w[0][1]
    cur_items: List[Tuple[float, str]] = [((sorted_w[0][0] + sorted_w[0][2]) * 0.5, sorted_w[0][4])]

    for w in sorted_w[1:]:
        xc = (w[0] + w[2]) * 0.5
        if abs(w[1] - cur_y) <= y_tolerance:
            cur_items.append((xc, w[4]))
        else:
            cur_items.sort(key=lambda item: item[0])
            rows.append((cur_y, cur_items))
            cur_y = w[1]
            cur_items = [(xc, w[4])]

    cur_items.sort(key=lambda item: item[0])
    rows.append((cur_y, cur_items))
    return rows


def _split_page_into_columns(
    body_words: List[Tuple[float, float, float, float, str]],
    page_w: float,
) -> List[List[Tuple[float, float, float, float, str]]]:
    """
    Hỗ trợ bảng 正答表 dạng 2 cột song song (thường gặp ở N1/N2/N3 có nhiều Mondai trên 1 trang):
    chỉ tách 2 cột khi:
      1. Cả nửa trái và nửa phải đều có anchor (`●...` hoặc `問題N`) cách nhau >= 25% bề rộng trang.
      2. Khoảng tung độ Y của cột trái và cột phải thực sự chồng lấn (song song).
      3. Không có từ nào bị cắt ngang qua đường rãnh `split_x`, và mọi hàng có chữ ở cả 2 bên đều có
         khoảng trống rãnh dọc rõ ràng (>= 4% bề rộng trang), tránh cắt đôi bảng toàn chiều ngang.
    """
    if not body_words or page_w <= 0:
        return [body_words] if body_words else []

    mid_x = page_w * 0.46
    left_anchors = [
        w for w in body_words
        if w[0] < mid_x and (re.match(r"^問題\s*\d{0,2}$", _norm(w[4])) or "●" in w[4])
    ]
    right_anchors = [
        w for w in body_words
        if w[0] >= mid_x and (re.match(r"^問題\s*\d{0,2}$", _norm(w[4])) or "●" in w[4])
    ]
    if not left_anchors or not right_anchors:
        return [body_words]

    min_right_x = min(w[0] for w in right_anchors)
    max_left_anchor_x = max(w[0] for w in left_anchors)
    if (min_right_x - max_left_anchor_x) < page_w * 0.25:
        return [body_words]

    # Kiểm tra 2 cột thực sự chạy song song theo trục Y
    left_y_min, left_y_max = min(w[1] for w in left_anchors), max(w[3] for w in left_anchors)
    right_y_min, right_y_max = min(w[1] for w in right_anchors), max(w[3] for w in right_anchors)
    if min(left_y_max, right_y_max) < max(left_y_min, right_y_min) - 25.0:
        return [body_words]

    split_x = min_right_x - 8.0
    # Không được cắt xuyên qua bất kỳ word nào
    if any(w[0] < split_x - 2.0 and w[2] > split_x + 2.0 for w in body_words):
        return [body_words]

    # Kiểm tra không có hàng bảng toàn chiều ngang nào đi liền mạch qua split_x
    min_gutter = page_w * 0.04
    by_y: Dict[int, List[Tuple[float, float, float, float, str]]] = {}
    for w in body_words:
        by_y.setdefault(int(round(w[1] / 6.0)), []).append(w)
    for row_ws in by_y.values():
        l_ws = [w for w in row_ws if w[2] <= split_x + 2.0]
        r_ws = [w for w in row_ws if w[0] >= split_x - 2.0]
        if l_ws and r_ws:
            gap = min(w[0] for w in r_ws) - max(w[2] for w in l_ws)
            if gap < min_gutter:
                return [body_words]

    left_w = [w for w in body_words if w[0] < split_x]
    right_w = [w for w in body_words if w[0] >= split_x]
    if left_w and right_w:
        return [left_w, right_w]
    return [body_words]


def _extract_standalone_mondai_num(cells: List[Tuple[float, str]]) -> Optional[int]:
    """Trả về số Mondai N nếu dòng chỉ chứa nhãn '問題N' đứng độc lập (vd ô rowspan=2 căn giữa)."""
    if len(cells) == 1:
        m = re.fullmatch(r"問題\s*(\d{1,2})", _norm(cells[0][1]))
        return int(m.group(1)) if m else None
    if len(cells) == 2 and _norm(cells[0][1]) == "問題" and re.fullmatch(r"\d{1,2}", _norm(cells[1][1])):
        return int(_norm(cells[1][1]))
    return None


def parse_answer_sheet_pdf_text(
    pdf_bytes: bytes,
    jlpt_level: str = "N4",
) -> Optional[Dict[str, Any]]:
    """
    Thử bóc tách bảng đáp án 正答表 trực tiếp từ lớp text của file PDF bằng PyMuPDF.
    Trả về dict dạng `{"sections": {...}, "flat_answers": {...}}` (đã sẵn sàng đưa vào
    `GeminiExamParser.normalize_answer_sheet_data`), hoặc `None` nếu PDF là bản scan / không đủ tin cậy.
    """
    if not pdf_bytes or not pdf_bytes.startswith(b"%PDF"):
        return None

    try:
        import fitz
    except ImportError:
        return None

    from .jlpt_rules import JLPT_STRUCTURE_SPEC

    lvl = (jlpt_level or "N4").upper()
    uses_combined_kr = "KNOWLEDGE_READING" in JLPT_STRUCTURE_SPEC.get(lvl, {})

    doc = None
    try:
        doc = fitz.open(stream=pdf_bytes, filetype="pdf")
        if len(doc) == 0:
            return None

        sections_raw: Dict[str, Dict[str, Any]] = {}
        detected_sections: Set[str] = set()
        detected_mondais: Set[Tuple[str, int]] = set()
        parsed_mondais: Set[Tuple[str, int]] = set()

        current_section: Optional[str] = None
        current_mondai: Optional[int] = None
        total_pairs = 0
        total_words = 0

        for page in doc:
            page_w = float(page.rect.width)
            page_h = float(page.rect.height)
            raw_words = page.get_text("words") or []
            # Nếu bất kỳ trang nào không có lớp text (PDF scan hoặc PDF trộn text + ảnh scan) -> fallback Vision
            if not raw_words:
                return None
            total_words += len(raw_words)

            body_words = _filter_furigana_and_margin_words(raw_words, page_h)
            columns = _split_page_into_columns(body_words, page_w)

            for col_words in columns:
                rows = _group_words_into_rows(col_words)
                r_idx = 0
                while r_idx < len(rows):
                    row_y, cells = rows[r_idx]
                    joined = "".join(txt for _, txt in cells)

                    # 1. Tiêu đề phần thi (●言語知識..., ●聴解)
                    detected_sec = _detect_section_from_line(joined)
                    if detected_sec:
                        # Suy từ cấu trúc JLPT_STRUCTURE_SPEC (N1/N2 dùng chung KNOWLEDGE_READING)
                        if uses_combined_kr and detected_sec in ("VOCABULARY", "GRAMMAR_READING"):
                            detected_sec = "KNOWLEDGE_READING"
                        current_section = detected_sec
                        current_mondai = None
                        detected_sections.add(current_section)
                        sections_raw.setdefault(current_section, {})
                        r_idx += 1
                        continue

                    if current_section is None:
                        r_idx += 1
                        continue

                    # 2. Hỗ trợ trường hợp ô `問題N` có rowspan=2 nằm căn giữa giữa hàng tiêu đề và hàng đáp án:
                    #    [header_row] -> [問題N] -> [answer_row]
                    if (
                        _is_question_header_row(cells)
                        and r_idx + 2 < len(rows)
                        and _extract_standalone_mondai_num(rows[r_idx + 1][1]) is not None
                        and (rows[r_idx + 2][0] - row_y) <= 45.0
                        and _is_answer_row(rows[r_idx + 2][1])
                    ):
                        m_num = _extract_standalone_mondai_num(rows[r_idx + 1][1])
                        assert m_num is not None
                        current_mondai = m_num
                        detected_mondais.add((current_section, current_mondai))
                        paired = _pair_header_and_answer_rows(cells, rows[r_idx + 2][1])
                        if paired:
                            _store_pairs(sections_raw[current_section], current_section, current_mondai, paired)
                            parsed_mondais.add((current_section, current_mondai))
                            total_pairs += len(paired)
                            r_idx += 3
                            continue
                        return None

                    # 3. Dòng bắt đầu 1 Mondai mới: "問題1 1 2 3 ..." hoặc chỉ "問題1" đứng riêng
                    first_norm = _norm(cells[0][1])
                    m_match = re.fullmatch(r"問題\s*(\d{1,2})", first_norm)
                    if not m_match and len(cells) >= 2 and _norm(cells[0][1]) == "問題" and re.fullmatch(r"\d{1,2}", _norm(cells[1][1])):
                        m_match = re.fullmatch(r"問題(\d{1,2})", "問題" + _norm(cells[1][1]))
                        header_cells = cells[2:]
                    elif m_match:
                        header_cells = cells[1:]
                    else:
                        header_cells = []

                    if m_match:
                        current_mondai = int(m_match.group(1))
                        detected_mondais.add((current_section, current_mondai))

                        if header_cells and _is_question_header_row(header_cells):
                            # 3a. Bảng 2 tầng tiêu đề (vd N1/N2 Listening Mondai 5: [問題5 | 1 | 2 | 3] -> [質問1 | 質問2] -> [2 | 4 | 1 | 3])
                            if (
                                r_idx + 2 < len(rows)
                                and (rows[r_idx + 1][0] - row_y) <= 30.0
                                and _is_subheader_row(rows[r_idx + 1][1])
                                and (rows[r_idx + 2][0] - rows[r_idx + 1][0]) <= 45.0
                                and _is_answer_row(rows[r_idx + 2][1])
                            ):
                                merged_headers = _merge_parent_and_subheaders(header_cells, rows[r_idx + 1][1])
                                paired = _pair_header_and_answer_rows(merged_headers, rows[r_idx + 2][1])
                                if paired:
                                    _store_pairs(sections_raw[current_section], current_section, current_mondai, paired)
                                    parsed_mondais.add((current_section, current_mondai))
                                    total_pairs += len(paired)
                                    r_idx += 3
                                    continue
                                return None

                            # 3b. Bảng 1 tầng tiêu đề chuẩn: [問題N | 1 | 2 | ...] -> [đáp án]
                            if r_idx + 1 < len(rows):
                                next_y, next_cells = rows[r_idx + 1]
                                if (next_y - row_y) <= 45.0 and _is_answer_row(next_cells):
                                    paired = _pair_header_and_answer_rows(header_cells, next_cells)
                                    if paired:
                                        _store_pairs(sections_raw[current_section], current_section, current_mondai, paired)
                                        parsed_mondais.add((current_section, current_mondai))
                                        total_pairs += len(paired)
                                        r_idx += 2
                                        continue
                                    return None
                        r_idx += 1
                        continue

                    # 4. Dòng tiếp nối nhiều hàng trong cùng 1 Mondai (vd câu 11..16 ngay dưới câu 1..10)
                    if current_mondai is not None and _is_question_header_row(cells):
                        if (
                            r_idx + 2 < len(rows)
                            and (rows[r_idx + 1][0] - row_y) <= 30.0
                            and _is_subheader_row(rows[r_idx + 1][1])
                            and (rows[r_idx + 2][0] - rows[r_idx + 1][0]) <= 45.0
                            and _is_answer_row(rows[r_idx + 2][1])
                        ):
                            merged_headers = _merge_parent_and_subheaders(cells, rows[r_idx + 1][1])
                            paired = _pair_header_and_answer_rows(merged_headers, rows[r_idx + 2][1])
                            if paired:
                                _store_pairs(sections_raw[current_section], current_section, current_mondai, paired)
                                parsed_mondais.add((current_section, current_mondai))
                                total_pairs += len(paired)
                                r_idx += 3
                                continue
                            return None

                        if r_idx + 1 < len(rows):
                            next_y, next_cells = rows[r_idx + 1]
                            if (next_y - row_y) <= 45.0 and _is_answer_row(next_cells):
                                paired = _pair_header_and_answer_rows(cells, next_cells)
                                if paired:
                                    _store_pairs(sections_raw[current_section], current_section, current_mondai, paired)
                                    parsed_mondais.add((current_section, current_mondai))
                                    total_pairs += len(paired)
                                    r_idx += 2
                                    continue
                                return None

                    r_idx += 1

        # Kiểm tra độ tin cậy nghiêm ngặt: mọi section và mọi 問題N đã phát hiện đều phải ghép được đáp án
        if total_words < 20 or total_pairs < 5 or not detected_sections:
            return None
        if any(not sections_raw.get(sec) for sec in detected_sections):
            return None
        if detected_mondais and not detected_mondais.issubset(parsed_mondais):
            return None

        logger.info(
            f"⚡ [PDF-TEXT ANSWER] Đã bóc tách trực tiếp bảng đáp án 正答表 ({lvl}) từ text layer PDF: "
            f"sections={list(sections_raw.keys())}, total_answers={total_pairs} (0 Gemini API calls)"
        )
        return {
            "sections": sections_raw,
            "flat_answers": {},
        }
    except Exception as e:
        logger.debug(f"parse_answer_sheet_pdf_text fallback sang Vision: {e}")
        return None
    finally:
        if doc is not None:
            doc.close()


def _store_pairs(
    section_bucket: Dict[str, Any],
    section_key: str,
    mondai_num: int,
    paired: List[Tuple[str, int]],
) -> None:
    if section_key == "LISTENING":
        m_key = f"mondai_{mondai_num}"
        m_bucket = section_bucket.setdefault(m_key, {})
        for q_key, ans_val in paired:
            # Nếu key là dạng '3-1'/'3-2' (câu gộp N1/N2 M5) -> lưu theo thứ tự tuần tự trong mondai
            if re.fullmatch(r"\d+", q_key) and q_key not in m_bucket:
                m_bucket[q_key] = ans_val
            else:
                next_seq = str(len(m_bucket) + 1)
                m_bucket[next_seq] = ans_val
    else:
        for q_key, ans_val in paired:
            num_m = re.search(r"\d+", q_key)
            if num_m:
                section_bucket[str(int(num_m.group(0)))] = ans_val
