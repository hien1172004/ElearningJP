package com.jp.elearningjp.scenario;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Nền chung cho scenario: khởi động toàn bộ Spring context trên Postgres + Redis THẬT (Testcontainers, cần Docker).
 *
 * <ul>
 *   <li>Hai container khởi động một lần cho cả JVM (singleton) nên mọi scenario dùng chung context Spring —
 *       không tốn thời gian dựng lại giữa các lớp scenario.</li>
 *   <li>Mọi cấu hình bí mật (JWT, mail, Cloudinary, Gemini…) là giá trị giả, và tắt luôn việc nạp file
 *       {@code .env} — scenario không bao giờ đụng tới cấu hình thật của máy dev.</li>
 *   <li>Dữ liệu được dựng bằng SQL thuần (không qua service) để scenario chỉ kiểm tra luồng cần test;
 *       mỗi scenario tự tạo user/khóa riêng với email/slug ngẫu nhiên nên không cần dọn DB giữa các test.</li>
 * </ul>
 *
 * <p>Người dùng "đăng nhập" bằng {@link #loginAs}: service lấy user hiện tại qua {@code CurrentUserService}
 * từ SecurityContext, giống như khi có JWT thật.</p>
 */
@SpringBootTest(properties = {
        // Không nạp .env của máy dev vào test
        "spring.config.import=",
        "spring.flyway.enabled=true",
        "spring.jpa.show-sql=false",
        "spring.main.lazy-initialization=false"
})
public abstract class ScenarioTestBase {

    /** Khóa checksum PayOS giả để scenario ký webhook; không có khóa thật nào. */
    protected static final String PAYOS_CHECKSUM_KEY = "scenario-payos-checksum-key";

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static {
        // Singleton container: Ryuk dọn khi JVM thoát
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));

        // Giá trị giả cho các property bắt buộc — không có bí mật thật nào
        registry.add("jwt.signerKey", () -> "scenario-test-signer-key-scenario-test-signer-key-scenario-test-0123456789");
        registry.add("spring.mail.username", () -> "scenario@test.local");
        registry.add("spring.mail.password", () -> "unused");
        registry.add("app.frontend-url", () -> "http://localhost:5173");
        registry.add("app.payos.checksum-key", () -> PAYOS_CHECKSUM_KEY);
        registry.add("CLOUD_NAME", () -> "unused");
        registry.add("CLOUD_API_KEY", () -> "unused");
        registry.add("CLOUD_API_SECRET", () -> "unused");
    }

    @Autowired
    protected JdbcTemplate jdbc;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    /** Tạo user học viên (ROLE_USER) và trả id. */
    protected long createStudent(String namePrefix) {
        String email = namePrefix + "-" + UUID.randomUUID() + "@scenario.local";
        long id = jdbc.queryForObject(
                "INSERT INTO users (email, password_hash, full_name) VALUES (?, 'x', ?) RETURNING id",
                Long.class, email, namePrefix);
        jdbc.update("INSERT INTO user_role (user_id, role_id) SELECT ?, id FROM roles WHERE name = 'USER'", id);
        return id;
    }

    /** Tạo user quản trị (ADMIN) và trả id. */
    protected long createAdmin(String namePrefix) {
        String email = namePrefix + "-" + UUID.randomUUID() + "@scenario.local";
        long id = jdbc.queryForObject(
                "INSERT INTO users (email, password_hash, full_name) VALUES (?, 'x', ?) RETURNING id",
                Long.class, email, namePrefix);
        jdbc.update("INSERT INTO user_role (user_id, role_id) SELECT ?, id FROM roles WHERE name = 'ADMIN'", id);
        return id;
    }

    /** Tạo user giáo viên (TEACHER) và trả id. */
    protected long createTeacher(String namePrefix) {
        String email = namePrefix + "-" + UUID.randomUUID() + "@scenario.local";
        long id = jdbc.queryForObject(
                "INSERT INTO users (email, password_hash, full_name) VALUES (?, 'x', ?) RETURNING id",
                Long.class, email, namePrefix);
        jdbc.update("INSERT INTO user_role (user_id, role_id) SELECT ?, id FROM roles WHERE name = 'TEACHER'", id);
        return id;
    }

    /** Tạo khóa học đã xuất bản (chưa có snapshot → học viên học theo bản live) với {@code lessonCount} bài, không quiz. */
    protected CourseFixture createPublishedCourse(int lessonCount) {
        String slug = "scenario-" + UUID.randomUUID();
        long courseId = jdbc.queryForObject(
                "INSERT INTO courses (title, slug, jlpt_level, is_published) VALUES (?, ?, 'N5', TRUE) RETURNING id",
                Long.class, "Khóa scenario " + slug, slug);
        List<Long> lessonIds = new ArrayList<>();
        for (int i = 1; i <= lessonCount; i++) {
            long lessonId = jdbc.queryForObject(
                    "INSERT INTO lessons (course_id, title, order_index) VALUES (?, ?, ?) RETURNING id",
                    Long.class, courseId, "Bài " + i, i);
            // Mỗi bài luôn có nháp TEACHER (V65) — luồng học của học viên đọc quiz qua nháp này
            jdbc.update("INSERT INTO lesson_drafts (lesson_id, kind) VALUES (?, 'TEACHER')", lessonId);
            lessonIds.add(lessonId);
        }
        return new CourseFixture(courseId, lessonIds);
    }

    /** Đặt SecurityContext như học viên vừa đăng nhập (service đọc user qua email trong SecurityContext). */
    protected void loginAs(long userId) {
        loginWithRole(userId, "ROLE_USER");
    }

    /** Như {@link #loginAs} nhưng với quyền ADMIN. */
    protected void loginAsAdmin(long userId) {
        loginWithRole(userId, "ROLE_ADMIN");
    }

    /** Như {@link #loginAs} nhưng với quyền TEACHER. */
    protected void loginAsTeacher(long userId) {
        loginWithRole(userId, "ROLE_TEACHER");
    }

    private void loginWithRole(long userId, String authority) {
        String email = jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, userId);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                email, null, List.of(new SimpleGrantedAuthority(authority))));
    }

    protected record CourseFixture(long courseId, List<Long> lessonIds) {
    }
}
