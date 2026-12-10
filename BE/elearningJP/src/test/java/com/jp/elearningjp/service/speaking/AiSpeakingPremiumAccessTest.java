package com.jp.elearningjp.service.speaking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jp.elearningjp.dto.request.speaking.CreateSessionRequest;
import com.jp.elearningjp.dto.request.speaking.SendMessageRequest;
import com.jp.elearningjp.dto.response.speaking.AiScenarioResponse;
import com.jp.elearningjp.entity.speaking.AiScenario;
import com.jp.elearningjp.entity.speaking.AiSession;
import com.jp.elearningjp.entity.user.User;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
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
import com.jp.elearningjp.shared.util.CurrentUserService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AiSpeakingPremiumAccessTest {

    private static final Long USER_ID = 7L;

    @Mock AiSessionRepository sessionRepository;
    @Mock AiMessageRepository messageRepository;
    @Mock AiScenarioRepository scenarioRepository;
    @Mock AiUsageRepository usageRepository;
    @Mock UserRepository userRepository;
    @Mock LessonRepository lessonRepository;
    @Mock PromptBuilderService promptBuilderService;
    @Mock TranslationService translationService;
    @Mock LlmClient llmClient;
    @Mock AiSpeakingMapper speakingMapper;
    @Spy ObjectMapper objectMapper = new ObjectMapper();
    @Mock PlatformTransactionManager transactionManager;
    @Mock SubscriptionService subscriptionService;
    @Mock CurrentUserService currentUserService;

    @InjectMocks AiSpeakingServiceImpl service;

    private static AiScenario premiumScenario() {
        AiScenario scenario = new AiScenario();
        scenario.setPremium(true);
        scenario.setTitle("Kịch bản PRO");
        return scenario;
    }

    private CreateSessionRequest scenarioRequest() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(new User()));
        when(scenarioRepository.findById(1L)).thenReturn(Optional.of(premiumScenario()));
        CreateSessionRequest request = new CreateSessionRequest();
        request.setMode(AiPracticeMode.SCENARIO);
        request.setScenarioId(1L);
        return request;
    }

    @Test
    @DisplayName("Học viên FREE không tạo được phiên với kịch bản PRO")
    void freeUserCannotStartPremiumScenario() {
        CreateSessionRequest request = scenarioRequest();

        assertThatThrownBy(() -> service.createSession(USER_ID, request))
                .isInstanceOf(AppException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.PREMIUM_REQUIRED);
        verify(sessionRepository, never()).save(any());
    }

    @Test
    @DisplayName("Hội viên PRO tạo được phiên với kịch bản PRO")
    void proUserCanStartPremiumScenario() {
        CreateSessionRequest request = scenarioRequest();
        when(subscriptionService.isUserPro(USER_ID)).thenReturn(true);
        when(sessionRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(messageRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        service.createSession(USER_ID, request);

        verify(sessionRepository).save(any());
    }

    @Test
    @DisplayName("ADMIN / giáo viên thử được kịch bản PRO không cần gói")
    void staffCanStartPremiumScenario() {
        CreateSessionRequest request = scenarioRequest();
        when(currentUserService.isTeacherOrAdmin()).thenReturn(true);
        when(sessionRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(messageRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        service.createSession(USER_ID, request);

        verify(sessionRepository).save(any());
    }

    @Test
    @DisplayName("Hết gói PRO thì không gửi tiếp được trong phiên cũ")
    void expiredUserCannotSendInOldSession() {
        User user = new User();
        user.setId(USER_ID);
        AiSession session = AiSession.builder().user(user).scenario(premiumScenario()).build();
        when(sessionRepository.findById(3L)).thenReturn(Optional.of(session));
        SendMessageRequest request = new SendMessageRequest();
        request.setMessage("こんにちは");

        assertThatThrownBy(() -> service.sendMessageSync(USER_ID, 3L, request))
                .isInstanceOf(AppException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.PREMIUM_REQUIRED);
        verify(messageRepository, never()).save(any());
    }

    @Test
    @DisplayName("API kịch bản trả đúng tên trường isPremium cho FE")
    void scenarioResponseSerializesIsPremium() {
        JsonNode json = objectMapper.valueToTree(AiScenarioResponse.builder().isPremium(true).build());

        assertThat(json.path("isPremium").asBoolean()).isTrue();
        assertThat(json.has("premium")).isFalse();
    }
}
