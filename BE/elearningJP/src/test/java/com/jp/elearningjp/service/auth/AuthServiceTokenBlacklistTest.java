package com.jp.elearningjp.service.auth;

import com.jp.elearningjp.dto.request.auth.LogoutRequest;
import com.jp.elearningjp.dto.request.auth.RefreshRequest;
import com.jp.elearningjp.entity.user.User;
import com.jp.elearningjp.repository.user.UserRepository;
import com.jp.elearningjp.service.redis.TokenBlacklistService;
import com.jp.elearningjp.service.redis.UserTokenRevocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Token bị chặn (logout / đã refresh) phải nằm trong blacklist tới hết hạn refresh,
 * kể cả khi access token đã hết hạn — nếu không, token cũ refresh lại được.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AuthServiceTokenBlacklistTest {

    private static final long REFRESHABLE_SECONDS = 86400;

    @Mock UserRepository userRepo;
    @Mock TokenBlacklistService tokenBlacklistService;
    @Mock UserTokenRevocationService userTokenRevocationService;

    @InjectMocks AuthService authService;

    private User user;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(authService, "signerKey", "test-signer-key-for-unit-tests-only");
        ReflectionTestUtils.setField(authService, "refreshableDuration", REFRESHABLE_SECONDS);
        // Access token đã hết hạn ngay khi cấp: tình huống refresh/logout thường gặp
        ReflectionTestUtils.setField(authService, "validDuration", -60L);
        user = User.builder().email("a@gmail.com").build();
        user.setId(6L);
        when(userRepo.findUserByEmail("a@gmail.com")).thenReturn(Optional.of(user));
    }

    private Date blacklistedUntil() {
        ArgumentCaptor<Date> until = ArgumentCaptor.forClass(Date.class);
        verify(tokenBlacklistService).blacklist(anyString(), until.capture());
        return until.getValue();
    }

    @Test
    void refreshTokenHetHan_chanDenHetHanRefresh() throws Exception {
        String token = authService.generateToken(user);

        authService.refreshToken(new RefreshRequest(token));

        assertThat(blacklistedUntil().toInstant())
                .isCloseTo(Instant.now().plusSeconds(REFRESHABLE_SECONDS), within(2, ChronoUnit.MINUTES));
    }

    @Test
    void logoutTokenHetHan_vanBiChan() throws Exception {
        String token = authService.generateToken(user);

        authService.logout(new LogoutRequest(token));

        assertThat(blacklistedUntil()).isAfter(new Date());
    }
}
