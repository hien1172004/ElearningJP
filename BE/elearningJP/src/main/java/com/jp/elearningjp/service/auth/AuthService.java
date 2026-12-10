package com.jp.elearningjp.service.auth;

import com.jp.elearningjp.dto.request.auth.GoogleLoginRequest;
import com.jp.elearningjp.dto.request.auth.IntrospectReq;
import com.jp.elearningjp.dto.request.auth.LoginRequest;
import com.jp.elearningjp.dto.request.auth.LogoutRequest;
import com.jp.elearningjp.dto.request.auth.RefreshRequest;
import com.jp.elearningjp.dto.request.user.RegisterRequest;
import com.jp.elearningjp.dto.response.auth.AuthResponse;
import com.jp.elearningjp.dto.response.auth.LoginResponse;
import com.jp.elearningjp.dto.response.user.RegisterResponse;
import com.jp.elearningjp.entity.user.Role;
import com.jp.elearningjp.entity.user.User;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.mapper.UserMapper;
import com.jp.elearningjp.repository.user.RoleRepository;
import com.jp.elearningjp.repository.user.UserRepository;
import com.jp.elearningjp.service.redis.RateLimitService;
import com.jp.elearningjp.service.redis.TokenBlacklistService;
import com.jp.elearningjp.service.redis.UserTokenRevocationService;
import com.jp.elearningjp.shared.constants.PredefinedRole;
import com.jp.elearningjp.entity.user.UserProfile;
import com.jp.elearningjp.repository.user.UserProfileRepository;
import com.jp.elearningjp.shared.enums.AuthProvider;
import com.jp.elearningjp.shared.enums.JlptLevel;
import com.jp.elearningjp.shared.enums.LearnerLevel;
import com.jp.elearningjp.shared.enums.UserStatus;
import com.jp.elearningjp.shared.response.IntrospectResponse;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class AuthService {

    private final UserMapper userMapper;
    private final UserRepository userRepo;
    private final PasswordEncoder passwordEncoder;
    private final TokenBlacklistService tokenBlacklistService;
    private final UserTokenRevocationService userTokenRevocationService;
    private final RoleRepository roleRepository;
    private final UserProfileRepository userProfileRepository;
    private final com.jp.elearningjp.service.subscription.SubscriptionService subscriptionService;
    private final RateLimitService rateLimitService;

    static final int REGISTER_MAX_PER_IP = 5;              // mỗi giờ
    static final int LOGIN_MAX_PER_IP_PER_MINUTE = 20;
    static final int LOGIN_MAX_FAILS = 5;                  // sai 5 lần → khóa email trong LOGIN_LOCK_DURATION
    static final Duration LOGIN_LOCK_DURATION = Duration.ofMinutes(15);
    static final int GOOGLE_MAX_PER_IP_PER_MINUTE = 20;

    @Value("${app.google.client-id:}")
    String googleClientId;
    @Value("${jwt.signerKey}")
    String signerKey;

    @Value("${jwt.valid-duration:3600}")        // mặc định 1 giờ
    long validDuration;

    @Value("${jwt.refreshable-duration:86400}") // mặc định 24 giờ
    long refreshableDuration;

    // =========================================================
    // ĐĂNG KÝ
    // =========================================================
    public RegisterResponse registerUser(RegisterRequest registerRequest, String clientIp) {
        rateLimitService.check("register:ip:" + clientIp, REGISTER_MAX_PER_IP, Duration.ofHours(1));
        // Kiểm tra username đã tồn tại chưa
        if (userRepo.existsByEmail((registerRequest.getEmail()))) {
            throw new AppException(ErrorCode.USER_EXISTED);
        }
        if(!registerRequest.getPassword().equals(registerRequest.getConfirmPassword())){
            throw new AppException(ErrorCode.PASSWORD_CONFIRM_NOT_MATCH);
        }
        User userEntity = userMapper.toUserEntity(registerRequest);
        userEntity.setPassword(passwordEncoder.encode(userEntity.getPassword()));
        Role role = roleRepository
                .findByName(PredefinedRole.USER_ROLE)
                .orElseThrow(() -> new RuntimeException("Role not found"));

        userEntity.setRoles(Set.of(role));
        userEntity = userRepo.save(userEntity);
        subscriptionService.initializeUserFreeTierAndWallet(userEntity);

        return RegisterResponse.builder()
                .userInfoResponse(userMapper.toUserInfoResponse(userEntity))
                .token(generateToken(userEntity))
                .build();
    }

    // =========================================================
    // ĐĂNG NHẬP
    // =========================================================
    public LoginResponse loginUser(LoginRequest loginRequest, String clientIp) {
        // Lớp 1: theo IP, đếm mọi lần gọi — chặn thử 1 mật khẩu trên nhiều email
        rateLimitService.check("login:ip:" + clientIp, LOGIN_MAX_PER_IP_PER_MINUTE, Duration.ofMinutes(1));
        // Lớp 2: theo email, chỉ đếm lần sai — đã khóa thì từ chối cả khi mật khẩu đúng
        String failKey = "login:fail:" + loginRequest.getEmail().trim().toLowerCase(Locale.ROOT);
        if (rateLimitService.isOverLimit(failKey, LOGIN_MAX_FAILS)) {
            throw new AppException(ErrorCode.TOO_MANY_REQUESTS);
        }

        // Email không tồn tại cũng tính là sai, để việc bị khóa không lộ email nào đã đăng ký
        User userEntity = userRepo.findUserByEmail(loginRequest.getEmail()).orElse(null);
        if (userEntity == null) {
            rateLimitService.hit(failKey, LOGIN_LOCK_DURATION);
            throw new AppException(ErrorCode.USER_NOT_FOUND);
        }
        if (!passwordEncoder.matches(loginRequest.getPassword(), userEntity.getPassword())) {
            rateLimitService.hit(failKey, LOGIN_LOCK_DURATION);
            throw new AppException(ErrorCode.PASSWORD_INVALID);
        }
        rateLimitService.reset(failKey);
        if(!userEntity.getStatus() .equals(UserStatus.ACTIVE)) {
            throw new AppException(ErrorCode.USER_BANNED);
        }
        return LoginResponse.builder()
                .success(true)
                .accessToken(generateToken(userEntity))
                .build();
    }

    // =========================================================
    // ĐĂNG NHẬP BẰNG GOOGLE (OAUTH2 ID TOKEN)
    // =========================================================
    public LoginResponse loginWithGoogle(GoogleLoginRequest request, String clientIp) {
        rateLimitService.check("google:ip:" + clientIp, GOOGLE_MAX_PER_IP_PER_MINUTE, Duration.ofMinutes(1));
        Map<String, Object> tokenInfo;
        try {
            org.springframework.http.client.SimpleClientHttpRequestFactory requestFactory =
                    new org.springframework.http.client.SimpleClientHttpRequestFactory();
            requestFactory.setConnectTimeout(Duration.ofSeconds(10));
            requestFactory.setReadTimeout(Duration.ofSeconds(15));
            RestClient restClient = RestClient.builder()
                    .requestFactory(requestFactory)
                    .build();
            tokenInfo = restClient.get()
                    .uri("https://oauth2.googleapis.com/tokeninfo?id_token=" + request.getIdToken())
                    .retrieve()
                    .body(new ParameterizedTypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.error("Google token verification failed: {}", e.getMessage());
            throw new AppException(ErrorCode.UNAUTHENTICATED);
        }

        if (tokenInfo == null || !"true".equals(String.valueOf(tokenInfo.get("email_verified")))) {
            throw new AppException(ErrorCode.UNAUTHENTICATED);
        }

        if (googleClientId != null && !googleClientId.isBlank() && !googleClientId.contains("your-google-client-id")) {
            String aud = (String) tokenInfo.get("aud");
            if (!googleClientId.equals(aud)) {
                log.warn("Google token audience mismatch: expected={}, actual={}", googleClientId, aud);
                throw new AppException(ErrorCode.UNAUTHENTICATED);
            }
        }

        String email = (String) tokenInfo.get("email");
        String googleId = (String) tokenInfo.get("sub");
        String name = (String) tokenInfo.get("name");
        String picture = (String) tokenInfo.get("picture");

        if (email == null || email.isBlank()) {
            throw new AppException(ErrorCode.UNAUTHENTICATED);
        }

        User user = userRepo.findUserByEmail(email)
                .map(existingUser -> {
                    if (existingUser.getStatus() == UserStatus.BANNED) {
                        throw new AppException(ErrorCode.USER_BANNED);
                    }
                    if (existingUser.getAuthProvider() == null || existingUser.getAuthProvider() == AuthProvider.LOCAL) {
                        existingUser.setAuthProvider(AuthProvider.GOOGLE);
                    }
                    if (existingUser.getProviderId() == null || existingUser.getProviderId().isBlank()) {
                        existingUser.setProviderId(googleId);
                    }
                    if ((existingUser.getAvatarUrl() == null || existingUser.getAvatarUrl().isBlank()) && picture != null) {
                        existingUser.setAvatarUrl(picture);
                    }
                    return userRepo.save(existingUser);
                })
                .orElseGet(() -> {
                    Role role = roleRepository.findByName(PredefinedRole.USER_ROLE)
                            .orElseThrow(() -> new RuntimeException("Role not found"));

                    String displayName = (name != null && !name.isBlank()) ? name : email.split("@")[0];

                    User newUser = User.builder()
                            .email(email)
                            .fullName(displayName)
                            .avatarUrl(picture)
                            .authProvider(AuthProvider.GOOGLE)
                            .providerId(googleId)
                            .status(UserStatus.ACTIVE)
                            .emailVerifiedAt(Instant.now())
                            .roles(Set.of(role))
                            .build();

                    User savedUser = userRepo.save(newUser);

                    UserProfile profile = UserProfile.builder()
                            .user(savedUser)
                            .currentLevel(LearnerLevel.BEGINNER)
                            .targetLevel(JlptLevel.N5)
                            .dailyStudyTimeMinutes(30)
                            .timezone("Asia/Ho_Chi_Minh")
                            .build();
                    userProfileRepository.save(profile);
                    subscriptionService.initializeUserFreeTierAndWallet(savedUser);

                    log.info("Created new user via Google login: email={}, id={}", email, savedUser.getId());
                    return savedUser;
                });

        return LoginResponse.builder()
                .success(true)
                .accessToken(generateToken(user))
                .build();
    }

    // =========================================================
    // ĐĂNG XUẤT
    // =========================================================
    public void logout(LogoutRequest request) throws ParseException, JOSEException {
        try {
            // isRefresh=true: token hết hạn nhưng còn refresh được vẫn phải bị chặn
            SignedJWT signedJWT = verifyToken(request.getToken(), true);

            // Chặn đến hết hạn refresh (không phải hết hạn access) — nếu không, sau 1 giờ token lại refresh được
            tokenBlacklistService.blacklist(signedJWT.getJWTClaimsSet().getJWTID(), refreshDeadline(signedJWT));

        } catch (AppException e) {
            // Token đã quá hạn refresh — không còn dùng được, không cần làm gì
            log.info("Token already expired, logout skipped.");
        }
    }

    // =========================================================
    // REFRESH TOKEN
    // =========================================================
    public AuthResponse refreshToken(RefreshRequest request) throws ParseException, JOSEException {
        // Verify với refreshable duration (dài hơn valid duration)
        SignedJWT signedJWT = verifyToken(request.getToken(), true);

        // Vô hiệu hóa token cũ đến hết hạn refresh — token đã hết hạn access cũng không refresh lại được
        tokenBlacklistService.blacklist(signedJWT.getJWTClaimsSet().getJWTID(), refreshDeadline(signedJWT));

        // Tìm user và cấp token mới
        String email = signedJWT.getJWTClaimsSet().getSubject();
        User userEntity = userRepo.findUserByEmail(email)
                .orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND));

        // Tài khoản bị khóa/vô hiệu hóa thì không được cấp token mới
        if (userEntity.getStatus() != UserStatus.ACTIVE) {
            throw new AppException(ErrorCode.USER_BANNED);
        }

        return AuthResponse.builder()
                .token(generateToken(userEntity))
                .build();
    }

    // =========================================================
    // INTROSPECT
    // =========================================================
    public IntrospectResponse introspect(IntrospectReq introspectReq) {
        boolean isValid = true;
        try {
            verifyToken(introspectReq.getToken(), false);
        } catch (AppException | JOSEException | ParseException e) {
            isValid = false;
        }
        return IntrospectResponse.builder().valid(isValid).build();
    }

    // =========================================================
    // PRIVATE HELPERS
    // =========================================================

    /**
     * Verify token — dùng chung cho introspect, logout, refresh
     * @param isRefresh true → dùng refreshableDuration thay vì validDuration
     */
    public SignedJWT verifyToken(String token, boolean isRefresh) throws JOSEException, ParseException {
        JWSVerifier verifier = new MACVerifier(getSignerKey());
        SignedJWT signedJWT = SignedJWT.parse(token);

        // Nếu là refresh → cho phép token đã hết hạn bình thường nhưng vẫn trong refreshable window
        Instant issueTime = signedJWT.getJWTClaimsSet().getIssueTime().toInstant();
        Date expiryTime = isRefresh
                ? refreshDeadline(signedJWT)
                : signedJWT.getJWTClaimsSet().getExpirationTime();

        boolean verified = signedJWT.verify(verifier);

        if (!verified || expiryTime.before(new Date()))
            throw new AppException(ErrorCode.UNAUTHENTICATED);

        // Kiểm tra blacklist (Redis)
        String jwtId = signedJWT.getJWTClaimsSet().getJWTID();
        if (tokenBlacklistService.isBlacklisted(jwtId))
            throw new AppException(ErrorCode.UNAUTHENTICATED);

        // Admin đã khóa tài khoản / đổi role sau khi token được cấp → token cũ hết hiệu lực
        Long userId = signedJWT.getJWTClaimsSet().getLongClaim("userId");
        if (userTokenRevocationService.isRevoked(userId, issueTime))
            throw new AppException(ErrorCode.UNAUTHENTICATED);

        return signedJWT;
    }

    /** Mốc cuối cùng token còn refresh được = thời điểm cấp + refreshableDuration. */
    private Date refreshDeadline(SignedJWT signedJWT) throws ParseException {
        return Date.from(signedJWT.getJWTClaimsSet().getIssueTime().toInstant()
                .plus(refreshableDuration, ChronoUnit.SECONDS));
    }

    public String generateToken(User user) {
        Instant now = Instant.now();

        JWTClaimsSet.Builder claimsBuilder = new JWTClaimsSet.Builder()
                .subject(user.getEmail())
                .issuer("E-Learning JP Service")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(validDuration, ChronoUnit.SECONDS)))
                .jwtID(UUID.randomUUID().toString())
                .claim("scope", buildScope(user))
                .claim("userId", user.getId());

        if (user.getFullName() != null && !user.getFullName().isBlank()) {
            claimsBuilder.claim("fullName", user.getFullName());
        }
        if (user.getAvatarUrl() != null && !user.getAvatarUrl().isBlank()) {
            claimsBuilder.claim("avatarUrl", user.getAvatarUrl());
        }

        JWTClaimsSet claims = claimsBuilder.build();

        SignedJWT signedJWT = new SignedJWT(new JWSHeader(JWSAlgorithm.HS512), claims);

        try {
            signedJWT.sign(new MACSigner(getSignerKey()));
            return signedJWT.serialize();
        } catch (JOSEException e) {
            log.error("Cannot create token", e);
            throw new RuntimeException("Token generation failed", e);
        }
    }

    private byte[] getSignerKey() {
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(signerKey);
        } catch (IllegalArgumentException e) {
            keyBytes = signerKey.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
        if (keyBytes.length < 64) {
            return Arrays.copyOf(keyBytes, 64);
        }
        return keyBytes;
    }

    private String buildScope(User user) {
        StringJoiner scopeJoiner = new StringJoiner(" ");
        if (!CollectionUtils.isEmpty(user.getRoles())) {
            user.getRoles().forEach(role -> scopeJoiner.add("ROLE_" + role.getName()));
        }
        return scopeJoiner.toString();
    }
}