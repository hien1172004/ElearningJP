package com.jp.elearningjp.service.speaking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jp.elearningjp.dto.request.speaking.SendMessageRequest;
import com.jp.elearningjp.dto.response.speaking.AiSpeakingResponse;
import com.jp.elearningjp.entity.speaking.AiMessage;
import com.jp.elearningjp.entity.speaking.AiSession;
import com.jp.elearningjp.entity.user.User;
import com.jp.elearningjp.repository.curriculum.LessonRepository;
import com.jp.elearningjp.repository.speaking.AiMessageRepository;
import com.jp.elearningjp.repository.speaking.AiScenarioRepository;
import com.jp.elearningjp.repository.speaking.AiSessionRepository;
import com.jp.elearningjp.repository.speaking.AiUsageRepository;
import com.jp.elearningjp.repository.user.UserRepository;
import com.jp.elearningjp.service.speaking.impl.AiSpeakingServiceImpl;
import com.jp.elearningjp.service.speaking.mapper.AiSpeakingMapper;
import com.jp.elearningjp.service.subscription.SubscriptionService;
import com.jp.elearningjp.shared.enums.AiPracticeMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AiSpeakingTokenDeductionTest {

    @Mock private AiSessionRepository sessionRepository;
    @Mock private AiMessageRepository messageRepository;
    @Mock private AiScenarioRepository scenarioRepository;
    @Mock private AiUsageRepository usageRepository;
    @Mock private UserRepository userRepository;
    @Mock private LessonRepository lessonRepository;
    @Mock private PromptBuilderService promptBuilderService;
    @Mock private TranslationService translationService;
    @Mock private LlmClient llmClient;
    @Mock private AiSpeakingMapper speakingMapper;
    @Mock private PlatformTransactionManager transactionManager;
    @Mock private SubscriptionService subscriptionService;

    private AiSpeakingServiceImpl speakingService;

    @BeforeEach
    void setUp() {
        speakingService = new AiSpeakingServiceImpl(
                sessionRepository,
                messageRepository,
                scenarioRepository,
                usageRepository,
                userRepository,
                lessonRepository,
                promptBuilderService,
                translationService,
                llmClient,
                speakingMapper,
                new ObjectMapper(),
                transactionManager,
                subscriptionService
        );

        TransactionStatus txStatus = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any())).thenReturn(txStatus);

        User user = new User();
        user.setId(42L);

        AiSession session = AiSession.builder()
                .user(user)
                .mode(AiPracticeMode.FREE)
                .build();
        session.setId(13L);

        when(sessionRepository.findById(13L)).thenReturn(Optional.of(session));
        when(messageRepository.save(any(AiMessage.class))).thenAnswer(inv -> {
            AiMessage m = inv.getArgument(0);
            if (m.getId() == null) m.setId(100L);
            return m;
        });
        when(messageRepository.findRecentMessagesBySessionId(13L, 10)).thenReturn(List.of());
        when(promptBuilderService.buildPrompt(any(), any(), any()))
                .thenReturn(LlmSpeakingPrompt.builder().systemInstruction("sys").build());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendMessageStream_deducts100TokensOnSuccess() {
        doAnswer(inv -> {
            Consumer<AiSpeakingResponse> onComplete = inv.getArgument(2);
            onComplete.accept(AiSpeakingResponse.builder()
                    .replyJa("こんにちは！")
                    .replyVi("Xin chào!")
                    .build());
            return null;
        }).when(llmClient).streamResponse(any(), any(), any(), any());

        SendMessageRequest req = new SendMessageRequest();
        req.setMessage("こんにちは");

        speakingService.sendMessageStream(42L, 13L, req, new SseEmitter());

        verify(usageRepository, times(1)).recordUsage(eq(42L), any(LocalDate.class), eq(100));
        verify(subscriptionService, times(1)).deductTokens(42L, 100);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendMessageStream_deductsFlat100TokensEvenWhenLlmReportsHigherTokenCount() {
        doAnswer(inv -> {
            Consumer<AiSpeakingResponse> onComplete = inv.getArgument(2);
            onComplete.accept(AiSpeakingResponse.builder()
                    .replyJa("こんにちは！")
                    .replyVi("Xin chào!")
                    .tokensUsed(1250)
                    .build());
            return null;
        }).when(llmClient).streamResponse(any(), any(), any(), any());

        SendMessageRequest req = new SendMessageRequest();
        req.setMessage("こんにちは");

        speakingService.sendMessageStream(42L, 13L, req, new SseEmitter());

        verify(usageRepository, times(1)).recordUsage(eq(42L), any(LocalDate.class), eq(1250));
        verify(subscriptionService, times(1)).deductTokens(42L, 100);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendMessageStream_doesNotDeductTokensWhenLlmErrors() {
        doAnswer(inv -> {
            Consumer<Throwable> onError = inv.getArgument(3);
            onError.accept(new RuntimeException("Gemini timeout"));
            return null;
        }).when(llmClient).streamResponse(any(), any(), any(), any());

        SendMessageRequest req = new SendMessageRequest();
        req.setMessage("こんにちは");

        speakingService.sendMessageStream(42L, 13L, req, new SseEmitter());

        verify(subscriptionService, never()).deductTokens(anyLong(), anyInt());
    }
}
