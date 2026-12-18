package com.jp.elearningjp.service.speaking.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jp.elearningjp.dto.response.speaking.AiSpeakingResponse;
import com.jp.elearningjp.service.speaking.LlmSpeakingPrompt;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GeminiLlmClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private LlmSpeakingPrompt samplePrompt() {
        return LlmSpeakingPrompt.builder()
                .systemInstruction("You are a Japanese conversation partner.")
                .userNewMessage("趣味は映画を見ることです。")
                .recentHistory(List.of())
                .build();
    }

    private String validGeminiEnvelope(String replyJa, String replyVi) {
        return """
                {
                  "candidates": [
                    {
                      "content": {
                        "parts": [
                          {
                            "text": "{\\"reply_ja\\": \\"%s\\", \\"reply_vi\\": \\"%s\\"}"
                          }
                        ]
                      }
                    }
                  ],
                  "usageMetadata": { "totalTokenCount": 88 }
                }
                """.formatted(replyJa, replyVi);
    }

    @Test
    void generateResponse_puts503ModelInCooldownAndSticksToHealthyPreferredModel() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        AtomicLong fakeClock = new AtomicLong(1_000_000L);

        // Turn 1: primary (gemini-3.5-flash-lite) returns 503 -> falls back to gemini-3.1-flash-lite (200 OK)
        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":503,\"status\":\"UNAVAILABLE\"}}"));

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(validGeminiEnvelope("映画が好きなんですね！", "Bạn thích xem phim nhỉ!"), MediaType.APPLICATION_JSON));

        // Turn 2: must go straight to preferred healthy model (gemini-3.1-flash-lite) without calling 3.5-flash-lite
        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(validGeminiEnvelope("どんな映画が好きですか？", "Bạn thích thể loại phim nào?"), MediaType.APPLICATION_JSON));

        GeminiLlmClient client = new GeminiLlmClient(
                "test-key", "gemini-3.5-flash-lite", objectMapper, builder.build(), fakeClock::get);

        AiSpeakingResponse r1 = client.generateResponse(samplePrompt());
        assertEquals("映画が好きなんですね！", r1.getReplyJa());
        assertEquals(88, r1.getTokensUsed());

        fakeClock.addAndGet(5_000L);
        AiSpeakingResponse r2 = client.generateResponse(samplePrompt());
        assertEquals("どんな映画が好きですか？", r2.getReplyJa());

        server.verify();
    }

    @Test
    void generateResponse_permanentlySkips404ModelAcrossTurns() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        AtomicLong fakeClock = new AtomicLong(1_000_000L);

        // Turn 1: deprecated gemini-2.5-flash returns 404 -> falls back to gemini-3.1-flash-lite
        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":404,\"status\":\"NOT_FOUND\"}}"));

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(validGeminiEnvelope("いいですね！", "Hay quá!"), MediaType.APPLICATION_JSON));

        // Even after 10 minutes + if 3.1-flash-lite fails, 404 model must NOT be retried; goes to gemini-3-flash-preview
        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3-flash-preview:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(request -> {
                    JsonNode body = objectMapper.readTree(request.getBody().toString());
                    assertEquals(2048, body.path("generationConfig").path("max_output_tokens").asInt());
                    assertEquals("MINIMAL", body.path("generationConfig").path("thinkingConfig").path("thinkingLevel").asText());
                })
                .andRespond(withSuccess(validGeminiEnvelope("すごいですね！", "Tuyệt vời quá!"), MediaType.APPLICATION_JSON));

        GeminiLlmClient client = new GeminiLlmClient(
                "test-key", "gemini-2.5-flash", objectMapper, builder.build(), fakeClock::get);

        assertEquals("いいですね！", client.generateResponse(samplePrompt()).getReplyJa());

        fakeClock.addAndGet(600_000L);
        assertEquals("すごいですね！", client.generateResponse(samplePrompt()).getReplyJa());

        server.verify();
    }

    @Test
    void generateResponse_retriesWithoutThinkingConfigWhenModelRejectsMinimalThinking() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        // First call with thinkingLevel=MINIMAL returns 400 thinking unsupported
        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(request -> {
                    JsonNode body = objectMapper.readTree(request.getBody().toString());
                    assertEquals("MINIMAL", body.path("generationConfig").path("thinkingConfig").path("thinkingLevel").asText());
                })
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":400,\"message\":\"Thinking level MINIMAL is not supported for this model.\"}}"));

        // Immediate retry on same model omits thinkingConfig and succeeds
        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(request -> {
                    JsonNode body = objectMapper.readTree(request.getBody().toString());
                    assertTrue(body.path("generationConfig").path("thinkingConfig").isMissingNode());
                })
                .andRespond(withSuccess(validGeminiEnvelope("わかりました！", "Tôi hiểu rồi!"), MediaType.APPLICATION_JSON));

        GeminiLlmClient client = new GeminiLlmClient(
                "test-key", "gemini-3.8-flash", objectMapper, builder.build(), System::currentTimeMillis);

        AiSpeakingResponse resp = client.generateResponse(samplePrompt());
        assertEquals("わかりました！", resp.getReplyJa());
        server.verify();
    }

    @Test
    void streamResponse_emitsChunksAndCompletes() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(validGeminiEnvelope("こんにちは！元気ですか？", "Xin chào! Bạn khỏe không?"), MediaType.APPLICATION_JSON));

        GeminiLlmClient client = new GeminiLlmClient(
                "test-key", "gemini-3.1-flash-lite", objectMapper, builder.build(), System::currentTimeMillis);

        List<String> chunks = new ArrayList<>();
        AtomicReference<AiSpeakingResponse> completed = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();

        client.streamResponse(samplePrompt(), chunks::add, completed::set, error::set);

        assertNull(error.get());
        assertNotNull(completed.get());
        assertEquals("こんにちは！元気ですか？", String.join("", chunks));
        assertEquals("Xin chào! Bạn khỏe không?", completed.get().getReplyVi());
        server.verify();
    }

    @Test
    void generateResponse_skipsThoughtPartsAndHandlesEmptyPartsSafely() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String emptyPartsEnvelope = """
                { "candidates": [ { "content": { "parts": [] } } ] }
                """;
        String thoughtPlusJsonEnvelope = """
                {
                  "candidates": [
                    {
                      "content": {
                        "parts": [
                          { "thought": true, "text": "Let me think in English about how to reply..." },
                          { "text": "{\\"reply_ja\\": \\"そうなんですね！\\", \\"reply_vi\\": \\"Ra là vậy!\\"}" }
                        ]
                      }
                    }
                  ],
                  "usageMetadata": { "totalTokenCount": 120 }
                }
                """;

        // First model returns empty parts -> safely falls back without NPE to second model which emits a thought part first
        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(emptyPartsEnvelope, MediaType.APPLICATION_JSON));

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3-flash-preview:generateContent?key=test-key"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(thoughtPlusJsonEnvelope, MediaType.APPLICATION_JSON));

        GeminiLlmClient client = new GeminiLlmClient(
                "test-key", "gemini-3.1-flash-lite", objectMapper, builder.build(), System::currentTimeMillis);

        AiSpeakingResponse resp = client.generateResponse(samplePrompt());
        assertEquals("そうなんですね！", resp.getReplyJa());
        assertEquals("Ra là vậy!", resp.getReplyVi());
        assertEquals(120, resp.getTokensUsed());
        server.verify();
    }
}
