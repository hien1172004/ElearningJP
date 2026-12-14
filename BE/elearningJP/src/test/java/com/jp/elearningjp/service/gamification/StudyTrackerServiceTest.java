package com.jp.elearningjp.service.gamification;

import com.jp.elearningjp.entity.gamification.UserDailyStats;
import com.jp.elearningjp.service.progress.ProgressCacheService;
import com.jp.elearningjp.shared.enums.LookupTargetType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit test cho {@link StudyTrackerService#recordLookup}: chỉ tra TỪ VỰNG mới được tính
 * vào "số lần tra từ" / "từ đã học"; chữ Hán và ngữ pháp chỉ ghi lịch sử tra cứu.
 */
@ExtendWith(MockitoExtension.class)
class StudyTrackerServiceTest {

    @Mock DailyStatsService dailyStatsService;
    @Mock StudyEventService studyEventService;
    @Mock XpService xpService;
    @Mock ProgressCacheService progressCacheService;
    @Mock LearnedItemService learnedItemService;

    @InjectMocks StudyTrackerService service;

    private static final Long USER_ID = 42L;

    @Test
    @DisplayName("Tra chữ Hán: ghi lịch sử, không tính lần tra / từ đã học / XP")
    void kanjiLookupIsNotCounted() {
        UserDailyStats today = UserDailyStats.builder().newItemsLearned(3).build();
        when(dailyStatsService.getTodayOrNull(USER_ID)).thenReturn(today);

        UserDailyStats result = service.recordLookup(USER_ID, LookupTargetType.KANJI, null, "日");

        assertThat(result).isSameAs(today);
        verify(studyEventService).logLookup(USER_ID, LookupTargetType.KANJI, null, "日", 0);
        verify(learnedItemService, never()).register(any(), any(), any(), any());
        verify(dailyStatsService, never()).recordLookup(anyLong(), anyInt(), anyInt());
        verify(xpService, never()).awardXp(any(), anyInt(), any(), any());
        verify(xpService, never()).syncLeaderboardAfterCommit(any());
    }

    @Test
    @DisplayName("Tra ngữ pháp: ghi lịch sử, không tính lần tra / từ đã học / XP")
    void grammarLookupIsNotCounted() {
        service.recordLookup(USER_ID, LookupTargetType.GRAMMAR, 7L, null);

        verify(studyEventService).logLookup(USER_ID, LookupTargetType.GRAMMAR, 7L, null, 0);
        verify(learnedItemService, never()).register(any(), any(), any(), any());
        verify(dailyStatsService, never()).recordLookup(anyLong(), anyInt(), anyInt());
        verify(xpService, never()).awardXp(any(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("Tra từ vựng mới: tính lần tra + từ đã học")
    void newVocabLookupIsCounted() {
        UserDailyStats stats = UserDailyStats.builder().newItemsLearned(1).xpEarned(2).build();
        when(learnedItemService.register(USER_ID, LookupTargetType.VOCAB, 100L, null)).thenReturn(true);
        when(xpService.getLookupXp()).thenReturn(2);
        when(dailyStatsService.recordLookup(USER_ID, 2, 1))
                .thenReturn(new DailyStatsService.LookupResult(stats, true));

        UserDailyStats result = service.recordLookup(USER_ID, LookupTargetType.VOCAB, 100L, null);

        assertThat(result).isSameAs(stats);
        verify(dailyStatsService).recordLookup(USER_ID, 2, 1);
        verify(xpService).awardXp(eq(USER_ID), eq(2), any(), eq(100L));
        verify(xpService).touchActivity(USER_ID);
        verify(xpService).syncLeaderboardAfterCommit(USER_ID);
        verify(dailyStatsService, never()).getTodayOrNull(any());
    }

    @Test
    @DisplayName("Tra lại từ vựng cũ: vẫn tính lần tra, không tính từ đã học")
    void repeatedVocabLookupCountsLookupOnly() {
        UserDailyStats stats = UserDailyStats.builder().build();
        when(learnedItemService.register(USER_ID, LookupTargetType.VOCAB, 100L, null)).thenReturn(false);
        when(xpService.getLookupXp()).thenReturn(2);
        when(dailyStatsService.recordLookup(USER_ID, 2, 0))
                .thenReturn(new DailyStatsService.LookupResult(stats, false));

        service.recordLookup(USER_ID, LookupTargetType.VOCAB, 100L, null);

        verify(dailyStatsService).recordLookup(USER_ID, 2, 0);
        verify(xpService, never()).syncLeaderboardAfterCommit(any());
        verify(learnedItemService).register(eq(USER_ID), eq(LookupTargetType.VOCAB), eq(100L), isNull());
    }
}
