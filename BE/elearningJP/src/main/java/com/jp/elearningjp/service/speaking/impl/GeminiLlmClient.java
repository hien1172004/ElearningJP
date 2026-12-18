package com.jp.elearningjp.service.speaking.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jp.elearningjp.dto.response.speaking.AiSpeakingResponse;
import com.jp.elearningjp.entity.speaking.AiMessage;
import com.jp.elearningjp.service.speaking.LlmClient;
import com.jp.elearningjp.service.speaking.LlmSpeakingPrompt;
import com.jp.elearningjp.shared.enums.AiMessageRole;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Implementation của LlmClient sử dụng Google Gemini REST API.
 */
@Component
@Slf4j
public class GeminiLlmClient implements LlmClient {

    private final String apiKey;
    private final String model;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final LongSupplier clockMillis;

    private record PreferredSelection(String model, long expiresAtMs) {}

    private final Set<String> deadModels = ConcurrentHashMap.newKeySet();
    private final Set<String> noMinimalThinkingModels = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> cooldownUntilMs = new ConcurrentHashMap<>();
    private final AtomicReference<PreferredSelection> preferredModel = new AtomicReference<>();

    private static final long COOLDOWN_MS = 120_000L;
    private static final long PREFERRED_TTL_MS = 300_000L;
    private static final String GEMINI_API_URL = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent?key={apiKey}";
    private static final Pattern JSON_BLOCK_PATTERN = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)\\s*```");

    static final List<String> DEFAULT_FALLBACK_MODELS = List.of(
            "gemini-3.1-flash-lite",
            "gemini-3-flash-preview",
            "gemini-3.1-flash-lite-preview",
            "gemini-3.5-flash-lite",
            "gemini-flash-lite-latest");

    @Autowired
    public GeminiLlmClient(
            @Value("${gemini.api-key:}") String apiKey,
            @Value("${gemini.model:gemini-3.1-flash-lite}") String model,
            ObjectMapper objectMapper) {
        this(apiKey, model, objectMapper, buildDefaultRestClient(), System::currentTimeMillis);
    }

    GeminiLlmClient(
            String apiKey,
            String model,
            ObjectMapper objectMapper,
            RestClient restClient,
            LongSupplier clockMillis) {
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.model = (model != null && !model.isBlank()) ? model.trim() : "gemini-3.1-flash-lite";
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.clockMillis = clockMillis;
    }

    private static RestClient buildDefaultRestClient() {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(15));
        return RestClient.builder()
                .requestFactory(requestFactory)
                .build();
    }

    private boolean isAvailable(String candidate, long nowMs) {
        if (candidate == null || candidate.isBlank() || deadModels.contains(candidate)) {
            return false;
        }
        Long until = cooldownUntilMs.get(candidate);
        if (until != null) {
            if (until > nowMs) {
                return false;
            }
            cooldownUntilMs.remove(candidate, until);
        }
        return true;
    }

    private List<String> getCandidateModels() {
        long nowMs = clockMillis.getAsLong();
        List<String> list = new ArrayList<>();

        PreferredSelection prefSel = preferredModel.get();
        if (prefSel != null) {
            if (prefSel.expiresAtMs() > nowMs && isAvailable(prefSel.model(), nowMs)) {
                list.add(prefSel.model());
            } else if (prefSel.expiresAtMs() <= nowMs) {
                preferredModel.compareAndSet(prefSel, null);
            }
        }
        if (isAvailable(model, nowMs) && !list.contains(model)) {
            list.add(model);
        }
        for (String m : DEFAULT_FALLBACK_MODELS) {
            if (isAvailable(m, nowMs) && !list.contains(m)) {
                list.add(m);
            }
        }

        // Nếu mọi model còn sống đều đang trong thời gian cooldown -> thử lại tất cả
        // model chưa chết (404)
        if (list.isEmpty()) {
            if (!model.isBlank() && !deadModels.contains(model)) {
                list.add(model);
            }
            for (String m : DEFAULT_FALLBACK_MODELS) {
                if (!deadModels.contains(m) && !list.contains(m)) {
                    list.add(m);
                }
            }
        }
        return list;
    }

    @Override
    public AiSpeakingResponse generateResponse(LlmSpeakingPrompt prompt) {
        if (apiKey.isBlank()) {
            throw new IllegalStateException("Chưa cấu hình GEMINI_API_KEY trong hệ thống!");
        }

        List<String> modelsToTry = getCandidateModels();

        for (String currentModel : modelsToTry) {
            boolean useMinimalThinking = shouldUseMinimalThinking(currentModel);
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    Map<String, Object> requestBody = buildGeminiPayload(prompt, useMinimalThinking);
                    String rawResponse = restClient.post()
                            .uri(GEMINI_API_URL, currentModel, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(requestBody)
                            .retrieve()
                            .body(String.class);

                    AiSpeakingResponse parsed = parseGeminiResponse(rawResponse);
                    if (parsed != null && parsed.getReplyJa() != null && !parsed.getReplyJa().isBlank()) {
                        preferredModel.set(new PreferredSelection(currentModel, clockMillis.getAsLong() + PREFERRED_TTL_MS));
                        cooldownUntilMs.remove(currentModel);
                        log.info("Gemini phản hồi thành công qua model: {}", currentModel);
                        return parsed;
                    }
                    break;
                } catch (HttpClientErrorException.NotFound e) {
                    deadModels.add(currentModel);
                    clearPreferredIfMatches(currentModel);
                    log.warn("Model {} trả về 404 (không còn khả dụng) — loại khỏi pool dự phòng.", currentModel);
                    break;
                } catch (HttpClientErrorException.BadRequest e) {
                    if (useMinimalThinking && attempt == 0 && isThinkingConfigError(e)) {
                        noMinimalThinkingModels.add(currentModel);
                        useMinimalThinking = false;
                        log.info("Model {} không hỗ trợ thinkingLevel=MINIMAL, thử lại không kèm thinkingConfig.",
                                currentModel);
                        continue;
                    }
                    log.warn("Model {} lỗi 400 ({}). Chuyển model dự phòng tiếp theo...", currentModel, e.getMessage());
                    break;
                } catch (Exception e) {
                    if (shouldCooldown(e)) {
                        cooldownUntilMs.put(currentModel, clockMillis.getAsLong() + COOLDOWN_MS);
                        clearPreferredIfMatches(currentModel);
                    }
                    log.warn("Model {} bị quá tải hoặc gặp sự cố ({}). Đang tự động thử model dự phòng tiếp theo...",
                            currentModel, e.getMessage());
                    break;
                }
            }
        }

        // Nếu tất cả các model đều quá tải hoặc mất mạng quốc tế, trả về phản hồi
        // fallback thông minh, không văng lỗi làm ngắt trải nghiệm học viên
        log.warn("Tất cả model Gemini đều không khả dụng. Trả về lượt thoại thông minh dự phòng.");
        return AiSpeakingResponse.builder()
                .replyJa("はい、よく分かりました！そのことについて、もっと詳しく教えていただけますか？")
                .replyVi("Vâng, tôi hiểu rồi! Bạn có thể chia sẻ thêm chi tiết về điều đó được không?")
                .build();
    }

    private void clearPreferredIfMatches(String modelName) {
        PreferredSelection current = preferredModel.get();
        if (current != null && modelName.equals(current.model())) {
            preferredModel.compareAndSet(current, null);
        }
    }

    private boolean shouldUseMinimalThinking(String modelName) {
        if (modelName == null || noMinimalThinkingModels.contains(modelName)) {
            return false;
        }
        return !modelName.toLowerCase(Locale.ROOT).contains("lite");
    }

    private boolean isThinkingConfigError(HttpClientErrorException.BadRequest e) {
        String msg = e.getResponseBodyAsString();
        if (msg == null || msg.isBlank()) {
            msg = e.getMessage();
        }
        String lower = msg != null ? msg.toLowerCase(Locale.ROOT) : "";
        return lower.contains("thinking");
    }

    private boolean shouldCooldown(Exception e) {
        if (e instanceof HttpStatusCodeException statusEx) {
            int code = statusEx.getStatusCode().value();
            return code == 429 || code == 503 || code == 504 || code == 500 || code == 502;
        }
        String msg = e.getMessage() != null ? e.getMessage().toLowerCase(Locale.ROOT) : "";
        return msg.contains("timed out") || msg.contains("timeout") || msg.contains("503") || msg.contains("504")
                || msg.contains("429");
    }

    @Override
    public void streamResponse(
            LlmSpeakingPrompt prompt,
            Consumer<String> chunkConsumer,
            Consumer<AiSpeakingResponse> onComplete,
            Consumer<Throwable> onError) {
        try {
            // Lấy phản hồi chuẩn đã validate JSON từ Gemini
            AiSpeakingResponse response = generateResponse(prompt);
            String replyJa = response.getReplyJa();

            // Stream từng cụm ký tự tiếng Nhật (progressive streaming) mượt mà nhưng không
            // gây trễ lớn trước COMPLETE/TTS
            if (replyJa != null && !replyJa.isEmpty()) {
                int chunkSize = 6;
                for (int i = 0; i < replyJa.length(); i += chunkSize) {
                    int end = Math.min(i + chunkSize, replyJa.length());
                    String piece = replyJa.substring(i, end);
                    chunkConsumer.accept(piece);
                    if (end < replyJa.length()) {
                        try {
                            Thread.sleep(15);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }

            // Hoàn tất trả về trọn vẹn kết quả
            onComplete.accept(response);
        } catch (Throwable t) {
            log.error("Lỗi trong quá trình stream lượt thoại AI: {}", t.getMessage(), t);
            onError.accept(t);
        }
    }

    private Map<String, Object> buildGeminiPayload(LlmSpeakingPrompt prompt, boolean includeMinimalThinking) {
        Map<String, Object> payload = new HashMap<>();

        // System Instruction
        Map<String, Object> systemInstruction = new HashMap<>();
        systemInstruction.put("parts", List.of(Map.of("text", prompt.getSystemInstruction())));
        payload.put("system_instruction", systemInstruction);

        // Contents (lịch sử trò chuyện + câu nói mới)
        List<Map<String, Object>> contents = new ArrayList<>();

        if (prompt.getRecentHistory() != null) {
            for (AiMessage msg : prompt.getRecentHistory()) {
                String role = (msg.getRole() == AiMessageRole.USER) ? "user" : "model";
                contents.add(Map.of(
                        "role", role,
                        "parts", List.of(Map.of("text", msg.getTextJa()))));
            }
        }

        // Câu nói mới nhất của người học
        contents.add(Map.of(
                "role", "user",
                "parts", List.of(Map.of("text", prompt.getUserNewMessage()))));
        payload.put("contents", contents);

        // Cấu hình sinh JSON — đủ token để không cắt cụt reply_vi/correction, tắt
        // thinking sâu trên model non-lite
        Map<String, Object> generationConfig = new HashMap<>();
        generationConfig.put("response_mime_type", "application/json");
        generationConfig.put("temperature", 0.7);
        generationConfig.put("max_output_tokens", 2048);
        if (includeMinimalThinking) {
            generationConfig.put("thinkingConfig", Map.of("thinkingLevel", "MINIMAL"));
        }
        payload.put("generationConfig", generationConfig);

        return payload;
    }

    private AiSpeakingResponse parseGeminiResponse(String geminiRawJson) throws Exception {
        JsonNode root = objectMapper.readTree(geminiRawJson);

        // Trích xuất text từ candidates[0].content.parts (bỏ qua các part suy nghĩ thought=true)
        JsonNode candidates = root.path("candidates");
        if (candidates.isMissingNode() || !candidates.isArray() || candidates.isEmpty()) {
            throw new RuntimeException("Gemini trả về danh sách candidates rỗng");
        }

        JsonNode parts = candidates.get(0).path("content").path("parts");
        if (!parts.isArray() || parts.isEmpty()) {
            throw new RuntimeException("Gemini trả về danh sách parts rỗng");
        }

        StringBuilder contentBuilder = new StringBuilder();
        for (JsonNode part : parts) {
            if (part.path("thought").asBoolean(false)) {
                continue;
            }
            String piece = part.path("text").asText("");
            if (!piece.isBlank()) {
                contentBuilder.append(piece);
            }
        }
        String rawContent = contentBuilder.toString();
        if (rawContent.isBlank()) {
            throw new RuntimeException("Gemini không trả về nội dung text hợp lệ");
        }
        int totalTokens = root.path("usageMetadata").path("totalTokenCount").asInt(0);

        // Làm sạch chuỗi JSON nếu có bao quanh bởi markdown ```json ... ```
        String cleanedJson = cleanJsonString(rawContent);

        AiSpeakingResponse response = objectMapper.readValue(cleanedJson, AiSpeakingResponse.class);
        response.setTokensUsed(totalTokens);
        return response;
    }

    private String cleanJsonString(String raw) {
        if (raw == null)
            return "{}";
        String trimmed = raw.trim();

        Matcher matcher = JSON_BLOCK_PATTERN.matcher(trimmed);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }

        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start != -1 && end != -1 && end > start) {
            return trimmed.substring(start, end + 1).trim();
        }

        return trimmed;
    }
}
