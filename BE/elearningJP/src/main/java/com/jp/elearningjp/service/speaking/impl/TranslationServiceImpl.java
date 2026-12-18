package com.jp.elearningjp.service.speaking.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jp.elearningjp.dto.request.speaking.TranslateRequest;
import com.jp.elearningjp.dto.response.speaking.TranslateResponse;
import com.jp.elearningjp.entity.speaking.AiMessage;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.repository.speaking.AiMessageRepository;
import com.jp.elearningjp.service.speaking.TranslationService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

@Service
@RequiredArgsConstructor
@Slf4j
public class TranslationServiceImpl implements TranslationService {

    private final AiMessageRepository messageRepository;
    private final ObjectMapper objectMapper;

    @Value("${gemini.api-key:}")
    private String geminiApiKey;

    @Value("${gemini.model:gemini-3.1-flash-lite}")
    private String geminiModel;

    private record PreferredSelection(String model, long expiresAtMs) {}

    private static final long COOLDOWN_MS = 120_000L;
    private static final long PREFERRED_TTL_MS = 300_000L;
    private static final List<String> DEFAULT_TRANSLATION_MODELS = List.of(
            "gemini-3.1-flash-lite",
            "gemini-3-flash-preview",
            "gemini-3.1-flash-lite-preview",
            "gemini-3.5-flash-lite",
            "gemini-flash-lite-latest"
    );

    private RestClient restClient;

    private final Map<String, String> translationCache = new ConcurrentHashMap<>();
    private final Set<String> deadModels = ConcurrentHashMap.newKeySet();
    private final Set<String> noMinimalThinkingModels = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> cooldownUntilMs = new ConcurrentHashMap<>();
    private final AtomicReference<PreferredSelection> preferredModel = new AtomicReference<>();

    @PostConstruct
    public void init() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(java.time.Duration.ofSeconds(4));
        factory.setReadTimeout(java.time.Duration.ofSeconds(6));
        this.restClient = RestClient.builder()
                .requestFactory(factory)
                .defaultHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/122.0.0.0")
                .build();
    }

    @Override
    @Transactional
    public TranslateResponse translate(TranslateRequest request) {
        String textToTranslate = request.getText();
        AiMessage message = null;

        if (request.getMessageId() != null) {
            message = messageRepository.findById(request.getMessageId()).orElse(null);
            if (message != null) {
                // Nếu tin nhắn đã có bản dịch sẵn trong DB và hợp lệ (khác câu gốc và không phải chuỗi lỗi), trả về ngay
                if (message.getTextVi() != null 
                        && !message.getTextVi().isBlank() 
                        && !message.getTextVi().trim().equalsIgnoreCase(message.getTextJa().trim())
                        && !message.getTextVi().trim().equalsIgnoreCase("Không có bản dịch tiếng Việt.")) {
                    return TranslateResponse.builder()
                            .messageId(message.getId())
                            .originalText(message.getTextJa())
                            .translatedText(message.getTextVi())
                            .build();
                }
                if (textToTranslate == null || textToTranslate.isBlank()) {
                    textToTranslate = message.getTextJa();
                }
            }
        }

        if (textToTranslate == null || textToTranslate.isBlank()) {
            throw new AppException(ErrorCode.UNCAUGHT_EXCEPTION);
        }

        String translated = translateJapaneseToVietnamese(textToTranslate.trim());

        // Lưu bản dịch vào ai_message nếu dịch thành công sang tiếng Việt
        if (message != null 
                && translated != null 
                && !translated.isBlank() 
                && !translated.trim().equalsIgnoreCase(textToTranslate.trim())
                && !translated.trim().equalsIgnoreCase("Không có bản dịch tiếng Việt.")) {
            message.setTextVi(translated);
            messageRepository.save(message);
        }

        return TranslateResponse.builder()
                .messageId(request.getMessageId())
                .originalText(textToTranslate.trim())
                .translatedText(translated)
                .build();
    }

    @Override
    public String translateJapaneseToVietnamese(String textJa) {
        if (textJa == null || textJa.isBlank()) {
            return "";
        }

        String key = textJa.trim();
        String cached = translationCache.get(key);
        if (cached != null) {
            return cached;
        }

        // 1. Dùng Gemini LLM với multi-model fallback (loại model 404, cooldown model 503/504) để dịch chuẩn xác sang tiếng Việt
        String trimmedApiKey = geminiApiKey != null ? geminiApiKey.trim() : "";
        if (!trimmedApiKey.isEmpty()) {
            List<String> modelsToTry = getCandidateModels();
            String prompt = "Dịch câu tiếng Nhật sau sang tiếng Việt tự nhiên và chuẩn xác. Chỉ trả về duy nhất 1 câu dịch tiếng Việt, tuyệt đối không có giải thích hay chú thích: " + key;

            for (String currentModel : modelsToTry) {
                boolean useMinimalThinking = !noMinimalThinkingModels.contains(currentModel)
                        && !currentModel.toLowerCase(Locale.ROOT).contains("lite");
                for (int attempt = 0; attempt < 2; attempt++) {
                    try {
                        java.net.URI geminiUri = java.net.URI.create("https://generativelanguage.googleapis.com/v1beta/models/" + currentModel + ":generateContent?key=" + trimmedApiKey);

                        Map<String, Object> genConfig = new HashMap<>();
                        genConfig.put("temperature", 0.1);
                        genConfig.put("maxOutputTokens", 256);
                        if (useMinimalThinking) {
                            genConfig.put("thinkingConfig", Map.of("thinkingLevel", "MINIMAL"));
                        }

                        Map<String, Object> body = Map.of(
                                "contents", List.of(
                                        Map.of("parts", List.of(Map.of("text", prompt)))
                                ),
                                "generationConfig", genConfig
                        );

                        String geminiResponse = restClient.post()
                                .uri(geminiUri)
                                .header("Content-Type", "application/json")
                                .body(body)
                                .retrieve()
                                .body(String.class);

                        if (geminiResponse != null) {
                            JsonNode root = objectMapper.readTree(geminiResponse);
                            JsonNode candidate = root.path("candidates").path(0);
                            JsonNode parts = candidate.path("content").path("parts");
                            if (parts.isArray() && parts.size() > 0) {
                                for (JsonNode part : parts) {
                                    if (part.path("thought").asBoolean(false)) {
                                        continue;
                                    }
                                    if (part.has("text")) {
                                        String rawText = part.path("text").asText().trim();
                                        if (!rawText.isBlank()) {
                                            String[] lines = rawText.split("\n");
                                            for (String line : lines) {
                                                String clean = line.replaceAll("^[\"“*\\-\\s>]+|[\"”*\\-\\s]+$", "").trim();
                                                if (!clean.isEmpty() && !clean.equalsIgnoreCase(key)) {
                                                    preferredModel.set(new PreferredSelection(currentModel, System.currentTimeMillis() + PREFERRED_TTL_MS));
                                                    cooldownUntilMs.remove(currentModel);
                                                    translationCache.put(key, clean);
                                                    log.info("Dịch thành công qua model {}: '{}' -> '{}'", currentModel, key, clean);
                                                    return clean;
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        break;
                    } catch (HttpClientErrorException.NotFound e) {
                        deadModels.add(currentModel);
                        clearPreferredIfMatches(currentModel);
                        log.warn("Gemini model {} translation 404 — skipping permanently.", currentModel);
                        break;
                    } catch (HttpClientErrorException.BadRequest e) {
                        String respBody = e.getResponseBodyAsString();
                        String lower = (respBody != null && !respBody.isBlank() ? respBody : String.valueOf(e.getMessage())).toLowerCase(Locale.ROOT);
                        if (useMinimalThinking && attempt == 0 && lower.contains("thinking")) {
                            noMinimalThinkingModels.add(currentModel);
                            useMinimalThinking = false;
                            continue;
                        }
                        log.warn("Gemini model {} translation 400 error: {}", currentModel, e.getMessage());
                        break;
                    } catch (Exception e) {
                        if (e instanceof HttpStatusCodeException statusEx) {
                            int code = statusEx.getStatusCode().value();
                            if (code == 429 || code == 503 || code == 504 || code == 500 || code == 502) {
                                cooldownUntilMs.put(currentModel, System.currentTimeMillis() + COOLDOWN_MS);
                                clearPreferredIfMatches(currentModel);
                            }
                        } else if (e.getMessage() != null && e.getMessage().toLowerCase(Locale.ROOT).contains("timed out")) {
                            cooldownUntilMs.put(currentModel, System.currentTimeMillis() + COOLDOWN_MS);
                            clearPreferredIfMatches(currentModel);
                        }
                        log.warn("Gemini model {} translation error: {}", currentModel, e.getMessage());
                        break;
                    }
                }
            }
        }

        // 2. Dự phòng: Thử dịch qua Google Translate API
        String googleResult = translateAutoJaToVi(key);
        if (googleResult != null) {
            return googleResult;
        }

        return "Không có bản dịch tiếng Việt.";
    }

    private void clearPreferredIfMatches(String modelName) {
        PreferredSelection current = preferredModel.get();
        if (current != null && modelName.equals(current.model())) {
            preferredModel.compareAndSet(current, null);
        }
    }

    private List<String> getCandidateModels() {
        long nowMs = System.currentTimeMillis();
        List<String> result = new ArrayList<>();
        PreferredSelection prefSel = preferredModel.get();
        if (prefSel != null) {
            if (prefSel.expiresAtMs() > nowMs && isModelAvailable(prefSel.model(), nowMs)) {
                result.add(prefSel.model());
            } else if (prefSel.expiresAtMs() <= nowMs) {
                preferredModel.compareAndSet(prefSel, null);
            }
        }
        String configured = (geminiModel != null && !geminiModel.isBlank()) ? geminiModel.trim() : null;
        if (isModelAvailable(configured, nowMs) && !result.contains(configured)) {
            result.add(configured);
        }
        for (String m : DEFAULT_TRANSLATION_MODELS) {
            if (isModelAvailable(m, nowMs) && !result.contains(m)) {
                result.add(m);
            }
        }
        if (result.isEmpty()) {
            if (configured != null && !deadModels.contains(configured)) {
                result.add(configured);
            }
            for (String m : DEFAULT_TRANSLATION_MODELS) {
                if (!deadModels.contains(m) && !result.contains(m)) {
                    result.add(m);
                }
            }
        }
        return result;
    }

    private boolean isModelAvailable(String modelName, long nowMs) {
        if (modelName == null || modelName.isBlank() || deadModels.contains(modelName)) {
            return false;
        }
        Long until = cooldownUntilMs.get(modelName);
        if (until != null) {
            if (until > nowMs) {
                return false;
            }
            cooldownUntilMs.remove(modelName, until);
        }
        return true;
    }

    @Override
    public String translateAutoJaToVi(String textJa) {
        if (textJa == null || textJa.isBlank()) {
            return null;
        }
        String key = textJa.trim();
        String cached = translationCache.get(key);
        if (cached != null) {
            return cached;
        }

        try {
            String encoded = URLEncoder.encode(key, StandardCharsets.UTF_8);
            java.net.URI googleUri = java.net.URI.create(
                    "https://translate.googleapis.com/translate_a/single?client=gtx&sl=ja&tl=vi&dt=t&q=" + encoded);

            String response = restClient.get()
                    .uri(googleUri)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .retrieve()
                    .body(String.class);

            if (response != null && response.startsWith("[")) {
                JsonNode root = objectMapper.readTree(response);
                if (root.isArray() && root.size() > 0 && root.get(0).isArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonNode segment : root.get(0)) {
                        if (segment.isArray() && segment.size() > 0) {
                            sb.append(segment.get(0).asText());
                        }
                    }
                    String result = sb.toString().trim();
                    if (!result.isEmpty() && !result.equalsIgnoreCase(key)) {
                        translationCache.put(key, result);
                        return result;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Google translate auto fallback error: {}", e.getMessage());
        }
        return null;
    }
}
