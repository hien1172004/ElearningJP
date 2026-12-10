package com.jp.elearningjp.service.speaking;

import com.jp.elearningjp.dto.request.speaking.TranslateRequest;
import com.jp.elearningjp.dto.response.speaking.TranslateResponse;

public interface TranslationService {

    TranslateResponse translate(TranslateRequest request);

    String translateJapaneseToVietnamese(String textJa);

    /**
     * Dịch tự động nhanh Nhật → Việt (dùng Google Translate, KHÔNG tốn token Gemini).
     * Trả về null nếu không dịch được.
     */
    String translateAutoJaToVi(String textJa);
}
