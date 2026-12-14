package com.jp.elearningjp.service.gamification;

import com.jp.elearningjp.entity.gamification.UserDailyStats;
import com.jp.elearningjp.service.progress.ProgressCacheService;
import com.jp.elearningjp.shared.enums.LookupTargetType;
import com.jp.elearningjp.shared.enums.XpSource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Diem vao duy nhat cho moi hoat dong ghi su kien hoc tap.
 *
 * <p>Moi lan goi se cap nhat dong thoi 3 noi:</p>
 * <ol>
 *   <li>{@code user_daily_stats} — so tu MOI da hoc, so LAN TRA, bai hoan thanh,
 *       XP trong ngay, goal_met</li>
 *   <li>{@code study_events} — append-only de tinh top-lookups</li>
 *   <li>{@code user_gamification} + {@code xp_logs} — tong XP + streak</li>
 * </ol>
 *
 * <p><b>Phan biet "từ đã học" voi "số lần tra từ":</b></p>
 * <ul>
 *   <li>{@code new_items_learned} — so MUC MOI (moi muc chi tinh 1 lan, lan dau tien).
 *       Nguon su that: bang {@code user_learned_items} (unique constraint).</li>
 *   <li>{@code lookups} — TONG so lan tra (ke ca tra lai tu cu).</li>
 *   <li>Ca hai chi tinh TU VUNG; tra chu Han / ngu phap chi ghi {@code study_events}.</li>
 * </ul>
 *
 * <p><b>Lookup scoring:</b></p>
 * <ul>
 *   <li>lookups: tang moi lan tra (khong tran)</li>
 *   <li>new_items_learned: chi tang khi muc la MỚI (chua tung hoc)</li>
 *   <li>lookups_scored: chi tang khi < ceiling (chi dung cho viec cong XP — KHONG con dung cho leaderboard)</li>
 *   <li>Leaderboard: diem = new_items_learned (tu MOI) — dong bo Redis sau commit khi isNew == 1</li>
 * </ul>
 *
 * <p>Thiet ke theo nguyen tac "analytics khong duoc lam fail UX":
 * moi nhanh deu boc try/catch rieng, loi chi log warn.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StudyTrackerService {

    private final DailyStatsService dailyStatsService;
    private final StudyEventService studyEventService;
    private final XpService xpService;
    private final ProgressCacheService progressCacheService;
    private final LearnedItemService learnedItemService;

    /**
     * Ghi nhận 1 lần tra từ điển.
     *
     * <p>Luong xu ly:</p>
     * <ol>
     *   <li>Ghi study_events (lookup) - moi lan tra deu ghi</li>
     *   <li>Chữ Hán / ngữ pháp: dừng ở đây — không tính lần tra, không tính từ đã học</li>
     *   <li>Đăng ký "mục đã học" (LearnedItemService) → biết đây là từ MỚI hay từ CŨ</li>
     *   <li>Upsert daily_stats (lookups tang LUÔN, new_items_learned chỉ tang khi từ mới)</li>
     *   <li>Neu scored=true: cong XP + streak + ZINCRBY (sau commit)</li>
     *   <li>Neu scored=false: da vuot tran, khong cong XP</li>
     * </ol>
     *
     * @return daily stats hom nay sau khi cap nhat (co the null neu mọi nhánh đều fail)
     */
    public UserDailyStats recordLookup(Long userId, LookupTargetType targetType, Long targetId, String sourceRef) {
        // 1. Ghi study_events - moi lan tra deu ghi (khong phu thuoc tran)
        try {
            studyEventService.logLookup(userId, targetType, targetId, sourceRef, 0);
        } catch (Exception ex) {
            log.warn("[StudyTracker] studyEvents.logLookup failed for user {}: {}", userId, ex.getMessage());
        }

        // Chỉ TỪ VỰNG được tính vào "số lần tra từ" và "từ đã học" (kéo theo XP tra từ,
        // mục tiêu ngày, streak, leaderboard, top-lookups). Tra chữ Hán / ngữ pháp chỉ ghi
        // study_events ở bước 1 làm lịch sử thô, không đụng daily stats và không hiện ở
        // trang Progress → không cần xoá cache Progress.
        if (targetType != LookupTargetType.VOCAB) {
            try {
                return dailyStatsService.getTodayOrNull(userId);
            } catch (Exception ex) {
                log.warn("[StudyTracker] dailyStats.getTodayOrNull failed for user {}: {}", userId, ex.getMessage());
                return null;
            }
        }

        // 2. Đăng ký "mục đã học" - quyết định từ này là MỚI hay đã học trước đó.
        //    isNew = true  → tăng new_items_learned (đếm vào "từ đã học")
        //    isNew = false → chỉ tăng lookups (đếm vào "số lần tra từ")
        int isNew = 0;
        try {
            if (learnedItemService.register(userId, targetType, targetId, sourceRef)) {
                isNew = 1;
            }
        } catch (Exception ex) {
            log.warn("[StudyTracker] learnedItem.register failed for user {}: {}", userId, ex.getMessage());
        }

        // 3. Daily stats - upsert nguyen tu, tra ve scored flag
        DailyStatsService.LookupResult result;
        try {
            result = dailyStatsService.recordLookup(userId, xpService.getLookupXp(), isNew);
        } catch (Exception ex) {
            log.warn("[StudyTracker] dailyStats.recordLookup failed for user {}: {}", userId, ex.getMessage());
            return null;
        }

        // 4. Chi cong XP + ZINCRBY khi duoc tinh diem (chua vuot tran)
        if (result != null && result.scored()) {
            try {
                xpService.awardXp(userId, result.stats().getXpEarned(), XpSource.DAILY_TASK, targetId);
                // Streak chi giu khi hoc MUC MOI (chinh sach STRICT).
                // Chi tra lai tu cu → khong duoc cong streak (va khong duoc
                // danh dau "da hoat dong" cho hom nay trong user_gamification).
                if (isNew == 1) {
                    xpService.touchActivity(userId);
                }
            } catch (Exception ex) {
                log.warn("[StudyTracker] awardXp failed for user {}: {}", userId, ex.getMessage());
            }
        }

        // 4b. Dong bo diem leaderboard khi luot tra la tu MOI.
        //     Diem xep hang = so tu MOI da hoc (new_items_learned), KHONG phu thuoc
        //     tran lookup_ceiling (tran chi gioi han XP). Tu moi la duy nhat nen
        //     khong the spam → van tinh diem du da vuot tran trong ngay.
        if (result != null && isNew == 1) {
            try {
                xpService.syncLeaderboardAfterCommit(userId);
            } catch (Exception ex) {
                log.warn("[StudyTracker] syncLeaderboard failed for user {}: {}", userId, ex.getMessage());
            }
        }

        // 5. Vo hieu hoa cache Progress (generation bump) sau khi commit
        invalidateProgressCache(userId);

        return result != null ? result.stats() : null;
    }

    /**
     * Ghi nhận hoàn thành bài học.
     *
     * @param lessonId bài học vừa hoàn thành (dùng làm sourceRefId, chống ghi trùng)
     * @param xpReward XP thưởng cho bài học
     */
    public void recordLessonComplete(Long userId, Long lessonId, Long courseId, int xpReward) {
        int xp = Math.max(0, xpReward);

        // Daily stats: tang lessons_completed + cong XP (chi lan dau tien moi bai)
        //
        // <b>THU TU QUAN TRONG</b>: phai chay TRUOC awardXp.
        // awardXp -> afterCommit -> syncUserScore doc diem tuyet doi trong tuan tu DB.
        // Neu awardXp chay truoc, dong lessons_completed chua duoc ghi -> sync doc
        // thieu diem bai hoc -> ZSET lech DB. Sau khi dao thu tu: daily stats da
        // COMMIT (REQUIRES_NEW) -> awardXp -> afterCommit doc DB thay du.
        safeStep("lessonDailyStats", () ->
                dailyStatsService.recordLessonComplete(userId, xp));

        safeStep("lessonXp", () -> {
            if (xp > 0) {
                xpService.awardXp(userId, xp, XpSource.LESSON_COMPLETE, lessonId);
            }
            xpService.touchActivity(userId);
        });

        safeStep("logLessonComplete", () -> studyEventService.logLessonComplete(userId, lessonId, xp));
    }

    private void safeStep(String name, Runnable action) {
        try {
            action.run();
        } catch (Exception ex) {
            log.warn("[StudyTracker] step '{}' failed: {}", name, ex.getMessage());
        }
    }

    /**
     * Vo hieu hoa cache Progress cua user bang cach bump generation token.
     *
     * <p><b>Vi sao sau commit?</b> Neu bump truoc khi commit, request song song
     * co the doc lai du lieu cu (chua commit) va cache lai -> van thay 0.
     * Chi bump <b>sau khi transaction commit thanh cong</b> moi dam bao
     * lan doc tiep theo thay du lieu moi.</p>
     *
     * <p>Redis loi -> chi log warn, khong anh huong luong ghi chinh.</p>
     */
    private void invalidateProgressCache(Long userId) {
        if (userId == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            doInvalidate(userId);
                        }
                    });
        } else {
            doInvalidate(userId);
        }
    }

    private void doInvalidate(Long userId) {
        try {
            progressCacheService.invalidate(userId);
        } catch (Exception ex) {
            log.warn("[StudyTracker] invalidate progress cache fail for user {}: {}",
                    userId, ex.getMessage());
        }
    }
}
