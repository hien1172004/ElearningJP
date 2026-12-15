package com.jp.elearningjp.repository.gamification;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SQL thật trên Postgres cho {@code countCurrentStreakBuckets}: phân bố streak của dashboard
 * admin phải tính từ {@code user_daily_stats} theo đúng định nghĩa trang tiến độ. Cần Docker.
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class UserDailyStatsStreakBucketsIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
    }

    /** Ngày xa trong tương lai để không đụng dữ liệu seed của migration. */
    private static final LocalDate TODAY = LocalDate.of(2031, 6, 15);

    @Autowired UserDailyStatsRepository repository;
    @Autowired JdbcTemplate jdbc;

    private long createUser() {
        return jdbc.queryForObject(
                "INSERT INTO users (email, password_hash, full_name) VALUES (?, 'x', 'Streak Test') RETURNING id",
                Long.class, "streak-" + System.nanoTime() + "@test.local");
    }

    /** Ghi các ngày có học từ mới: {@code TODAY - offset} với mỗi offset. */
    private void learnedOn(long userId, int... daysAgo) {
        for (int d : daysAgo) {
            jdbc.update("INSERT INTO user_daily_stats (user_id, stat_date, new_items_learned) VALUES (?, ?, 1)",
                    userId, TODAY.minusDays(d));
        }
    }

    private static int[] range(int fromDaysAgo, int toDaysAgo) {
        int[] r = new int[toDaysAgo - fromDaysAgo + 1];
        for (int i = 0; i < r.length; i++) r[i] = fromDaysAgo + i;
        return r;
    }

    private Map<Integer, Long> buckets() {
        List<Object[]> rows = repository.countCurrentStreakBuckets(
                TODAY.minusDays(30), TODAY.minusDays(1), TODAY);
        Map<Integer, Long> m = new HashMap<>();
        for (Object[] row : rows) m.put(((Number) row[0]).intValue(), ((Number) row[1]).longValue());
        return m;
    }

    @Test
    void groupsUsersByCurrentStreakLength() {
        learnedOn(createUser(), 0, 1);                 // 2 ngày, kết thúc hôm nay   → 1–2
        learnedOn(createUser(), 1, 2, 3);              // 3 ngày, kết thúc hôm qua   → 3–6
        learnedOn(createUser(), 0, 1, 2, 3, 4, 5, 6);  // 7 ngày                     → 7–29
        learnedOn(createUser(), range(0, 40));         // 41 ngày, vượt cửa sổ quét  → 30+
        learnedOn(createUser(), range(1, 30));         // đúng 30 ngày, hết hôm qua  → 30+

        assertThat(buckets()).containsExactlyInAnyOrderEntriesOf(
                Map.of(1, 1L, 2, 1L, 3, 1L, 4, 2L));
    }

    @Test
    void brokenOrInvalidStreaks_areExcluded() {
        learnedOn(createUser(), 2, 3, 4);              // dừng từ hôm kia → đã đứt
        long reviewOnly = createUser();                // chỉ ôn từ cũ, không có từ mới
        jdbc.update("INSERT INTO user_daily_stats (user_id, stat_date, lookups) VALUES (?, ?, 5)",
                reviewOnly, TODAY);
        long deleted = createUser();
        learnedOn(deleted, 0, 1);
        jdbc.update("UPDATE users SET deleted = true WHERE id = ?", deleted);

        assertThat(buckets()).isEmpty();
    }

    @Test
    void gapResetsStreak_onlyLatestRunCounts() {
        learnedOn(createUser(), 0, 1, 3, 4, 5, 6, 7);  // hổng ngày -2 → streak hiện tại = 2

        assertThat(buckets()).containsExactlyInAnyOrderEntriesOf(Map.of(1, 1L));
    }
}
