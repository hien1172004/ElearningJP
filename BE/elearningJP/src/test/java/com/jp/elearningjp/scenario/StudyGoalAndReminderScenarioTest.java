package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.srs.SrsItemCreateRequest;
import com.jp.elearningjp.dto.request.study.StudyHeartbeatRequest;
import com.jp.elearningjp.dto.response.progress.ProgressGoalResponse;
import com.jp.elearningjp.dto.response.study.StudyHeartbeatResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.gamification.StudyTrackerService;
import com.jp.elearningjp.service.notification.NotificationScheduler;
import com.jp.elearningjp.service.progress.ProgressGoalService;
import com.jp.elearningjp.service.srs.SrsService;
import com.jp.elearningjp.service.study.StudyHeartbeatService;
import com.jp.elearningjp.shared.enums.LookupTargetType;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario A10 — mục tiêu học, thời gian học (heartbeat) và nhắc học hằng ngày.
 *
 * <pre>
 * mục tiêu tuần (30–140, bước 10) → mục tiêu ngày = ceil(tuần / 7), áp dụng ngay cho hôm nay, các ngày trước giữ nguyên
 *   → học đủ từ mới thì "đạt mục tiêu"
 * heartbeat: chỉ tab "leader" được ghi; cộng dồn theo ngày, chặn giá trị bất thường; đủ thời gian tối thiểu thì tính là đã học
 * job 7h: nhắc ôn SRS (1 lần / ngày, tôn trọng tắt thông báo và tài khoản bị khóa)
 * job 20h30: cảnh báo chuỗi sắp đứt (chỉ khi hôm qua có học, hôm nay chưa)
 * </pre>
 *
 * Ngày "hôm qua" được dựng bằng SQL (không chờ thật); job nhắc được gọi trực tiếp. Cần Docker.
 */
class StudyGoalAndReminderScenarioTest extends ScenarioTestBase {

    @Autowired ProgressGoalService goalService;
    @Autowired StudyTrackerService studyTrackerService;
    @Autowired StudyHeartbeatService heartbeatService;
    @Autowired NotificationScheduler scheduler;
    @Autowired SrsService srsService;
    @Autowired StringRedisTemplate redis;
    @Autowired Clock clock;

    @Test
    @DisplayName("Mục tiêu tuần: chỉ nhận 30–140 bước 10; mục tiêu ngày = ceil(tuần/7), áp dụng ngay cho hôm nay và không đổi các ngày trước; học đủ từ mới thì đạt mục tiêu")
    void weeklyGoalDrivesTheDailyGoal() {
        long userId = createStudent("muc-tieu");
        loginAs(userId);

        // 1. Chưa đặt: dùng mục tiêu mặc định
        ProgressGoalResponse unset = goalService.getMyGoal();
        assertThat(unset.isConfigured()).isFalse();
        assertThat(unset.getDailyGoalWords()).isEqualTo(5);

        // 2. Giá trị không hợp lệ bị từ chối: dưới 30, trên 140, không đúng bước 10
        for (int invalid : new int[]{20, 25, 150, 0}) {
            assertErrorCode(() -> goalService.updateMyGoal(invalid), ErrorCode.PROGRESS_GOAL_INVALID);
        }

        // 3. Mục tiêu hợp lệ: 70 từ/tuần → 10 từ/ngày
        ProgressGoalResponse seventy = goalService.updateMyGoal(70);
        assertThat(seventy.isConfigured()).isTrue();
        assertThat(seventy.getWeeklyGoalWords()).isEqualTo(70);
        assertThat(seventy.getDailyGoalWords()).isEqualTo(10);
        assertThat(ProgressGoalService.toDailyGoal(50)).isEqualTo(8); // làm tròn lên

        // 4. Hàng thống kê hôm nay lấy mục tiêu của user; đổi mục tiêu áp dụng ngay cho hôm nay, không đổi hôm qua
        insertDailyStats(userId, today().minusDays(1), 3, 10);
        learnNewWord(userId, 0);
        assertThat(goalWords(userId, today())).isEqualTo(10);
        goalService.updateMyGoal(140);
        assertThat(goalWords(userId, today())).isEqualTo(20);
        assertThat(goalWords(userId, today().minusDays(1))).isEqualTo(10);
    }

    @Test
    @DisplayName("Học đủ số từ mới của mục tiêu ngày thì đạt mục tiêu; tra lại từ cũ không làm tăng số từ mới")
    void learningEnoughNewWordsMeetsTheGoal() {
        long userId = createStudent("dat-muc-tieu");
        loginAs(userId);
        goalService.updateMyGoal(30); // 30/tuần → 5/ngày

        for (int i = 0; i < 4; i++) {
            learnNewWord(userId, i);
        }
        learnNewWord(userId, 0); // tra lại từ cũ: không tính từ mới
        assertThat(dailyStat(userId, "new_items_learned")).isEqualTo(4);
        assertThat(goalMet(userId)).isFalse();

        learnNewWord(userId, 4);
        assertThat(dailyStat(userId, "new_items_learned")).isEqualTo(5);
        assertThat(goalMet(userId)).isTrue();
    }

    @Test
    @DisplayName("Heartbeat: chỉ tab leader được ghi; cộng dồn trong ngày, giới hạn 1–60 giây mỗi lần; đủ thời gian tối thiểu thì tính đã học; tab khác giành lại được khi leader hết hạn; trần 16 giờ/ngày")
    void heartbeatTracksStudyTimeForTheLeaderTabOnly() {
        long userId = createStudent("thoi-gian-hoc");
        String tabA = "tab-a-" + UUID.randomUUID();
        String tabB = "tab-b-" + UUID.randomUUID();

        // 1. Tab A giành quyền leader và ghi; số giây ngoài [1, 60] bị chặn về trong khoảng, thiếu thì mặc định 30
        StudyHeartbeatResponse first = heartbeatService.record(userId, beat(tabA, 30));
        assertThat(first.getAccepted()).isTrue();
        assertThat(first.getStudySecondsToday()).isEqualTo(30);
        assertThat(heartbeatService.record(userId, beat(tabA, null)).getStudySecondsToday()).isEqualTo(60);
        assertThat(heartbeatService.record(userId, beat(tabA, 500)).getStudySecondsToday()).isEqualTo(120);
        assertThat(heartbeatService.record(userId, beat(tabA, 0)).getStudySecondsToday()).isEqualTo(121);

        // 2. Tab B không ghi được khi tab A còn giữ quyền
        StudyHeartbeatResponse rejected = heartbeatService.record(userId, beat(tabB, 30));
        assertThat(rejected.getAccepted()).isFalse();
        assertThat(rejected.getReason()).isNotBlank();
        assertThat(dailyStat(userId, "study_seconds")).isEqualTo(121);

        // 3. Đủ thời gian tối thiểu (300 giây) → ngày tính là đã học dù chưa học từ nào
        assertThat(goalMet(userId)).isFalse();
        for (int i = 0; i < 3; i++) {
            heartbeatService.record(userId, beat(tabA, 60));
        }
        assertThat(dailyStat(userId, "study_seconds")).isEqualTo(301);
        assertThat(dailyStat(userId, "new_items_learned")).isZero();
        assertThat(goalMet(userId)).isTrue();

        // 4. Tab A im lặng quá TTL (mô phỏng bằng xóa khóa leader) → tab B giành được quyền
        redis.delete("study:hb:" + userId);
        assertThat(heartbeatService.record(userId, beat(tabB, 30)).getAccepted()).isTrue();
        assertThat(heartbeatService.record(userId, beat(tabA, 30)).getAccepted()).isFalse();

        // 5. Trần 16 giờ/ngày: ghi thêm không vượt trần
        jdbc.update("UPDATE user_daily_stats SET study_seconds = ? WHERE user_id = ? AND stat_date = ?",
                16 * 3600 - 10, userId, today());
        assertThat(heartbeatService.record(userId, beat(tabB, 60)).getStudySecondsToday()).isEqualTo(16 * 3600);
        assertThat(heartbeatService.record(userId, beat(tabB, 60)).getStudySecondsToday()).isEqualTo(16 * 3600);
    }

    @Test
    @DisplayName("Job 7h: nhắc ôn SRS đúng người, mỗi ngày một lần; không nhắc người không có thẻ, người tắt nhắc, tài khoản bị khóa")
    void srsDueReminderGoesToTheRightUsersOncePerDay() {
        long due = createStudent("co-the-den-han");
        long noCards = createStudent("khong-co-the");
        long optedOut = createStudent("tat-nhac-srs");
        long banned = createStudent("bi-khoa");
        List<Long> vocab = jdbc.queryForList("SELECT id FROM vocabulary WHERE deleted = FALSE ORDER BY id LIMIT 4", Long.class);
        addSrsCard(due, vocab.get(0));
        addSrsCard(due, vocab.get(1));
        addSrsCard(optedOut, vocab.get(2));
        addSrsCard(banned, vocab.get(3));
        jdbc.update("INSERT INTO user_settings (user_id, notify_srs_due) VALUES (?, FALSE)", optedOut);
        jdbc.update("UPDATE users SET status = 'BANNED' WHERE id = ?", banned);

        scheduler.sendSrsDueReminders();
        scheduler.sendSrsDueReminders(); // chạy lại trong cùng ngày: không nhắc trùng

        assertThat(notificationCount(due, "SRS_DUE")).isEqualTo(1);
        assertThat(notificationBody(due, "SRS_DUE")).contains("2 thẻ");
        assertThat(notificationCount(noCards, "SRS_DUE")).isZero();
        assertThat(notificationCount(optedOut, "SRS_DUE")).isZero();
        assertThat(notificationCount(banned, "SRS_DUE")).isZero();
    }

    @Test
    @DisplayName("Job 20h30: cảnh báo chuỗi chỉ khi hôm qua có học mà hôm nay chưa; không cảnh báo người đã học hôm nay, chuỗi đã đứt, hoặc đã tắt cảnh báo; mỗi ngày một lần")
    void streakWarningOnlyForStreaksAtRisk() {
        long atRisk = createStudent("chuoi-sap-dut");
        long learnedToday = createStudent("da-hoc-hom-nay");
        long brokenStreak = createStudent("chuoi-da-dut");
        long optedOut = createStudent("tat-canh-bao");
        // Cache chuỗi (user_gamification.current_streak) là bước lọc đầu của job; nguồn sự thật để cảnh báo là user_daily_stats
        for (long id : new long[]{atRisk, learnedToday, brokenStreak, optedOut}) {
            jdbc.update("INSERT INTO user_gamification (user_id, current_streak) VALUES (?, 3)", id);
        }
        insertDailyStats(atRisk, today().minusDays(1), 2, 5);
        insertDailyStats(atRisk, today().minusDays(2), 2, 5);
        insertDailyStats(learnedToday, today().minusDays(1), 2, 5);
        insertDailyStats(learnedToday, today(), 1, 5);
        insertDailyStats(brokenStreak, today().minusDays(2), 2, 5); // hôm qua không học → chuỗi đã đứt
        insertDailyStats(optedOut, today().minusDays(1), 2, 5);
        jdbc.update("INSERT INTO user_settings (user_id, notify_streak_warning) VALUES (?, FALSE)", optedOut);

        scheduler.sendStreakWarnings();
        scheduler.sendStreakWarnings(); // chạy lại trong cùng ngày: không cảnh báo trùng

        assertThat(notificationCount(atRisk, "STREAK_WARNING")).isEqualTo(1);
        assertThat(notificationBody(atRisk, "STREAK_WARNING")).contains("chuỗi 2 ngày");
        assertThat(notificationCount(learnedToday, "STREAK_WARNING")).isZero();
        assertThat(notificationCount(brokenStreak, "STREAK_WARNING")).isZero();
        assertThat(notificationCount(optedOut, "STREAK_WARNING")).isZero();
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private LocalDate today() {
        return LocalDate.now(clock);
    }

    /** Tra 1 từ MỚI (mỗi {@code index} là 1 từ khác nhau) như khi học viên tra từ điển. */
    private void learnNewWord(long userId, int index) {
        studyTrackerService.recordLookup(userId, LookupTargetType.VOCAB, 920_000L + index, null);
    }

    private void insertDailyStats(long userId, LocalDate date, int newItemsLearned, int goalWords) {
        jdbc.update("INSERT INTO user_daily_stats (user_id, stat_date, new_items_learned, goal_words) VALUES (?, ?, ?, ?)",
                userId, date, newItemsLearned, goalWords);
    }

    private void addSrsCard(long userId, long vocabId) {
        SrsItemCreateRequest request = new SrsItemCreateRequest();
        request.setVocabId(vocabId);
        srsService.addItem(userId, request);
    }

    private static StudyHeartbeatRequest beat(String sessionId, Integer seconds) {
        return StudyHeartbeatRequest.builder().sessionId(sessionId).seconds(seconds).build();
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    // ------------------------------------------------------------------ đọc kết quả

    private int goalWords(long userId, LocalDate date) {
        return jdbc.queryForObject("SELECT goal_words FROM user_daily_stats WHERE user_id = ? AND stat_date = ?",
                Integer.class, userId, date);
    }

    private int dailyStat(long userId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM user_daily_stats WHERE user_id = ? AND stat_date = ?",
                Integer.class, userId, today());
    }

    private boolean goalMet(long userId) {
        return jdbc.queryForObject("SELECT goal_met FROM user_daily_stats WHERE user_id = ? AND stat_date = ?",
                Boolean.class, userId, today());
    }

    private int notificationCount(long userId, String type) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE user_id = ? AND type = ? AND deleted = FALSE", Integer.class, userId, type);
    }

    private String notificationBody(long userId, String type) {
        return jdbc.queryForObject(
                "SELECT body FROM notifications WHERE user_id = ? AND type = ? AND deleted = FALSE ORDER BY id DESC LIMIT 1",
                String.class, userId, type);
    }
}
