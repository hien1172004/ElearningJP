package com.jp.elearningjp.scenario;

import com.jp.elearningjp.config.CustomJwtDecoder;
import com.jp.elearningjp.dto.request.auth.IntrospectReq;
import com.jp.elearningjp.dto.request.auth.LoginRequest;
import com.jp.elearningjp.dto.request.auth.LogoutRequest;
import com.jp.elearningjp.dto.request.auth.RefreshRequest;
import com.jp.elearningjp.dto.request.user.AdminCreateUserRequest;
import com.jp.elearningjp.dto.request.user.AdminUpdateUserRolesRequest;
import com.jp.elearningjp.dto.request.user.AdminUpdateUserStatusRequest;
import com.jp.elearningjp.dto.request.user.RegisterRequest;
import com.jp.elearningjp.dto.response.auth.AuthResponse;
import com.jp.elearningjp.dto.response.auth.LoginResponse;
import com.jp.elearningjp.dto.response.user.RegisterResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.auth.AuthService;
import com.jp.elearningjp.service.user.AdminUserService;
import com.jp.elearningjp.shared.enums.UserStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario A1 + B8 — vòng đời đăng nhập và việc ADMIN kiểm soát tài khoản.
 *
 * <pre>
 * A1: đăng ký → đăng nhập (sai mật khẩu bị từ chối, sai nhiều lần thì khóa tạm) → dùng token
 *     → refresh (token cũ chết) → đăng xuất (token chết)
 * B8: ADMIN khóa tài khoản / đổi vai trò → token đang dùng chết ngay, đăng nhập / refresh bị chặn đúng lý do
 *     → mở lại tài khoản thì đăng nhập lại được với token mới; ADMIN không tự sửa tài khoản của mình
 * </pre>
 *
 * "Token còn dùng được không" được kiểm tra bằng {@link CustomJwtDecoder} — chính bộ giải mã mà Spring Security dùng
 * cho mọi request — nên scenario phủ cả chữ ký, blacklist (Redis) và thu hồi theo user (Redis). Cần Docker.
 *
 * <p>Lưu ý thời gian: thu hồi so {@code iat} (tính theo giây) với giây lúc thu hồi, token cấp trong cùng giây vẫn
 * hợp lệ (xem {@code UserTokenRevocationService}); vì vậy trước khi ADMIN thu hồi, test chờ qua giây kế tiếp.</p>
 */
class AuthAndAccountControlScenarioTest extends ScenarioTestBase {

    private static final String PASSWORD = "matkhau-12345";

    @Autowired AuthService authService;
    @Autowired AdminUserService adminUserService;
    @Autowired CustomJwtDecoder jwtDecoder;
    @Autowired EntityManagerFactory entityManagerFactory;

    @Test
    @DisplayName("A1: đăng ký → đăng nhập → dùng token → refresh → đăng xuất; email trùng, mật khẩu sai, token cũ đều bị từ chối")
    void registerLoginRefreshAndLogout() throws Exception {
        String email = newEmail("hoc-vien");
        String ip = newIp();

        // 1. Đăng ký (token cấp luôn), trùng email / mật khẩu nhập lại sai bị từ chối
        String registeredToken = register(registerRequest(email, PASSWORD, PASSWORD), ip).getToken();
        assertThat(jwtDecoder.decode(registeredToken).getClaimAsString("scope")).contains("ROLE_USER");
        assertErrorCode(() -> register(registerRequest(email, PASSWORD, PASSWORD), ip), ErrorCode.USER_EXISTED);
        assertErrorCode(() -> register(registerRequest(newEmail("khac"), PASSWORD, "khac-nhau-123"), ip),
                ErrorCode.PASSWORD_CONFIRM_NOT_MATCH);

        // 2. Đăng nhập: sai mật khẩu bị từ chối, đúng thì có token dùng được
        assertErrorCode(() -> login(email, "sai-mat-khau-1", ip), ErrorCode.PASSWORD_INVALID);
        String token = login(email, PASSWORD, ip).getAccessToken();
        Jwt jwt = jwtDecoder.decode(token);
        assertThat(jwt.getSubject()).isEqualTo(email);
        assertThat(jwt.getClaimAsString("scope")).contains("ROLE_USER");
        assertThat(authService.introspect(introspect(token)).isValid()).isTrue();

        // 3. Refresh: token mới dùng được, token cũ bị vô hiệu hóa (blacklist)
        String refreshed = refreshToken(token).getToken();
        assertThat(refreshed).isNotEqualTo(token);
        assertThat(jwtDecoder.decode(refreshed).getSubject()).isEqualTo(email);
        assertRejected(token);

        // 4. Đăng xuất: token vừa dùng chết ngay
        authService.logout(logout(refreshed));
        assertRejected(refreshed);
        assertThat(authService.introspect(introspect(refreshed)).isValid()).isFalse();
    }

    @Test
    @DisplayName("A1: nhập sai mật khẩu quá số lần cho phép thì khóa tạm — kể cả khi sau đó nhập đúng")
    void tooManyFailedLoginsLocksTheAccountTemporarily() {
        String email = newEmail("sai-nhieu-lan");
        String ip = newIp();
        register(registerRequest(email, PASSWORD, PASSWORD), ip);

        for (int i = 0; i < 5; i++) {
            assertErrorCode(() -> login(email, "sai-mat-khau-1", ip), ErrorCode.PASSWORD_INVALID);
        }

        assertErrorCode(() -> login(email, PASSWORD, ip), ErrorCode.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("B8: ADMIN khóa tài khoản — token đang dùng chết ngay, đăng nhập / refresh bị chặn; mở lại thì đăng nhập được, token cũ vẫn chết")
    void banningAnAccountKillsItsTokensUntilReinstated() throws Exception {
        long adminId = createAdmin("admin-khoa");
        String email = newEmail("bi-khoa");
        String ip = newIp();
        register(registerRequest(email, PASSWORD, PASSWORD), ip);
        long studentId = userId(email);
        String oldToken = login(email, PASSWORD, ip).getAccessToken();
        assertThat(jwtDecoder.decode(oldToken)).isNotNull();

        waitUntilNextSecond(); // token cấp cùng giây với lúc thu hồi vẫn hợp lệ — xem javadoc lớp

        // 1. ADMIN khóa → token cũ chết ngay trên mọi thiết bị
        loginAsAdmin(adminId);
        adminUserService.updateStatus(studentId, status(UserStatus.BANNED));
        assertRejected(oldToken);

        // 2. Không đăng nhập hay refresh để lấy token mới được
        assertErrorCode(() -> login(email, PASSWORD, ip), ErrorCode.USER_BANNED);
        assertErrorCode(() -> refreshToken(oldToken), ErrorCode.UNAUTHENTICATED);

        // 3. Mở lại → đăng nhập được với token mới; token cũ (cấp trước lúc khóa) vẫn chết
        adminUserService.updateStatus(studentId, status(UserStatus.ACTIVE));
        String newToken = login(email, PASSWORD, ip).getAccessToken();
        assertThat(jwtDecoder.decode(newToken).getSubject()).isEqualTo(email);
        assertRejected(oldToken);
    }

    @Test
    @DisplayName("B8: ADMIN đổi vai trò — token cũ chết, đăng nhập lại có quyền mới; cấp tài khoản giáo viên; không tự sửa tài khoản mình")
    void changingRolesForcesRelogin() throws Exception {
        long adminId = createAdmin("admin-vai-tro");
        String email = newEmail("len-giao-vien");
        String ip = newIp();
        register(registerRequest(email, PASSWORD, PASSWORD), ip);
        long studentId = userId(email);
        String oldToken = login(email, PASSWORD, ip).getAccessToken();
        assertThat(jwtDecoder.decode(oldToken).getClaimAsString("scope")).doesNotContain("ROLE_TEACHER");

        waitUntilNextSecond();

        // 1. Gán vai trò giáo viên → token cũ (quyền cũ) chết, đăng nhập lại mới có quyền mới; USER luôn được giữ
        loginAsAdmin(adminId);
        adminUserService.updateRoles(studentId, AdminUpdateUserRolesRequest.builder().roles(Set.of("TEACHER")).build());
        assertRejected(oldToken);
        String scope = jwtDecoder.decode(login(email, PASSWORD, ip).getAccessToken())
                .getClaimAsString("scope");
        assertThat(scope).contains("ROLE_TEACHER").contains("ROLE_USER");

        // 2. ADMIN cấp thẳng tài khoản giáo viên → đăng nhập được ngay với quyền giáo viên
        String teacherEmail = newEmail("giao-vien-moi");
        adminUserService.createUser(AdminCreateUserRequest.builder()
                .email(teacherEmail).fullName("Giáo viên mới").password(PASSWORD).role("TEACHER").build());
        assertThat(jwtDecoder.decode(login(teacherEmail, PASSWORD, ip).getAccessToken())
                .getClaimAsString("scope")).contains("ROLE_TEACHER");

        // 3. ADMIN không tự khóa / đổi vai trò tài khoản của chính mình
        assertErrorCode(() -> adminUserService.updateStatus(adminId, status(UserStatus.BANNED)),
                ErrorCode.CANNOT_MODIFY_OWN_ACCOUNT);
        assertErrorCode(() -> adminUserService.updateRoles(adminId,
                AdminUpdateUserRolesRequest.builder().roles(Set.of("USER")).build()), ErrorCode.CANNOT_MODIFY_OWN_ACCOUNT);
    }

    // ------------------------------------------------------------------ dựng request / kiểm tra

    /**
     * Mô phỏng open-in-view (đang bật ở môi trường thật): mỗi request web giữ MỘT EntityManager mở từ đầu tới cuối.
     * {@code AuthService.registerUser/loginUser/refreshToken} không có {@code @Transactional} và dựa vào đó
     * (entity vừa save còn gắn để tạo ví / gói FREE; {@code user.roles} lazy còn đọc được khi dựng token) —
     * gọi thẳng từ test sẽ lỗi {@code detached entity} / {@code LazyInitializationException}. Mỗi lần gọi ở đây
     * dùng EntityManager riêng nên không dùng chung cache với lần gọi khác, như hai request thật.
     */
    private <T> T asRequest(RequestCall<T> call) {
        EntityManager em = entityManagerFactory.createEntityManager();
        TransactionSynchronizationManager.bindResource(entityManagerFactory, new EntityManagerHolder(em));
        try {
            return call.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            TransactionSynchronizationManager.unbindResource(entityManagerFactory);
            em.close();
        }
    }

    @FunctionalInterface
    private interface RequestCall<T> {
        T run() throws Exception;
    }

    private RegisterResponse register(RegisterRequest request, String ip) {
        return asRequest(() -> authService.registerUser(request, ip));
    }

    private LoginResponse login(String email, String password, String ip) {
        return asRequest(() -> authService.loginUser(loginRequest(email, password), ip));
    }

    private AuthResponse refreshToken(String token) {
        return asRequest(() -> authService.refreshToken(refresh(token)));
    }

    private static String newEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID() + "@scenario.local";
    }

    /** IP riêng cho mỗi test để giới hạn tốc độ theo IP (đăng ký 5/giờ, đăng nhập 20/phút) không lẫn giữa các test. */
    private static String newIp() {
        return "scenario-" + UUID.randomUUID();
    }

    private long userId(String email) {
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private static RegisterRequest registerRequest(String email, String password, String confirm) {
        return RegisterRequest.builder().email(email).password(password).confirmPassword(confirm)
                .fullName("Người dùng scenario").phone("0900000000").build();
    }

    private static LoginRequest loginRequest(String email, String password) {
        return LoginRequest.builder().email(email).password(password).build();
    }

    private static IntrospectReq introspect(String token) {
        return IntrospectReq.builder().token(token).build();
    }

    private static RefreshRequest refresh(String token) {
        return RefreshRequest.builder().token(token).build();
    }

    private static LogoutRequest logout(String token) {
        return LogoutRequest.builder().token(token).build();
    }

    private static AdminUpdateUserStatusRequest status(UserStatus status) {
        return AdminUpdateUserStatusRequest.builder().status(status).build();
    }

    private void assertRejected(String token) {
        assertThatThrownBy(() -> jwtDecoder.decode(token)).isInstanceOf(JwtException.class);
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    /** Chờ qua ranh giới giây kế tiếp để {@code iat} của token cũ chắc chắn nhỏ hơn giây thu hồi. */
    private static void waitUntilNextSecond() throws InterruptedException {
        long millis = System.currentTimeMillis();
        Thread.sleep(1000 - (millis % 1000) + 50);
    }
}
