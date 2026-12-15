package com.jp.elearningjp.service.curriculum.snapshot;

import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse;
import com.jp.elearningjp.dto.response.curriculum.LessonDetailResponse;
import com.jp.elearningjp.entity.curriculum.Course;
import com.jp.elearningjp.entity.curriculum.CoursePublishedVersion;
import com.jp.elearningjp.entity.curriculum.Lesson;
import com.jp.elearningjp.entity.curriculum.LessonReviewRequest;
import com.jp.elearningjp.repository.curriculum.CoursePublishedVersionRepository;
import com.jp.elearningjp.repository.curriculum.LessonReviewRequestRepository;
import com.jp.elearningjp.service.curriculum.LessonReviewService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Bản gửi được so với bản học viên đang học tại thời điểm gửi (không phải bản hiện tại). */
class LessonReviewChangesServiceTest {

    LessonReviewService reviewService = mock(LessonReviewService.class);
    LessonReviewRequestRepository requestRepository = mock(LessonReviewRequestRepository.class);
    CoursePublishedVersionRepository versionRepository = mock(CoursePublishedVersionRepository.class);
    CourseSnapshotReader snapshotReader = mock(CourseSnapshotReader.class);
    LessonReviewChangesService service = new LessonReviewChangesService(reviewService, requestRepository,
            versionRepository, snapshotReader, new LessonSnapshotDiffer(Jackson2ObjectMapperBuilder.json().build()));

    static final Instant SUBMITTED_AT = Instant.parse("2026-12-01T03:00:00Z");

    @BeforeEach
    void setUp() {
        Course course = Course.builder().build();
        course.setId(10L);
        Lesson lesson = Lesson.builder().title("Bài 1").build();
        lesson.setId(20L);
        LessonReviewRequest request = LessonReviewRequest.builder().course(course).lesson(lesson).build();
        request.setId(7L);
        request.setCreatedAt(SUBMITTED_AT);
        when(requestRepository.findById(7L)).thenReturn(Optional.of(request));
        when(reviewService.getRequestContent(7L)).thenReturn(LessonSnapshot.builder()
                .detail(LessonDetailResponse.builder().title("Bài 1: Chào hỏi").build()).build());
    }

    @Test
    void comparesWithVersionLiveAtSubmission() {
        CoursePublishedVersion v3 = CoursePublishedVersion.builder().courseId(10L).versionNo(3).build();
        v3.setId(33L);
        v3.setCreatedAt(Instant.parse("2026-11-20T00:00:00Z"));
        when(versionRepository.findLatestContainingLessonBefore(eq(10L), eq(20L), eq(SUBMITTED_AT), any()))
                .thenReturn(List.of(v3));
        when(snapshotReader.findLesson(33L, 20L)).thenReturn(Optional.of(LessonSnapshot.builder()
                .detail(LessonDetailResponse.builder().title("Bài 1").build()).build()));

        LessonContentChangesResponse r = service.getRequestChanges(7L);

        verify(versionRepository).findLatestContainingLessonBefore(eq(10L), eq(20L), eq(SUBMITTED_AT), any());
        assertThat(r.getBaseVersionNo()).isEqualTo(3);
        assertThat(r.getBasePublishedAt()).isEqualTo(v3.getCreatedAt());
        assertThat(r.isNewLesson()).isFalse();
        assertThat(r.getLessonFields()).hasSize(1);
    }

    @Test
    void noVersionBeforeSubmission_isNewLesson() {
        when(versionRepository.findLatestContainingLessonBefore(eq(10L), eq(20L), eq(SUBMITTED_AT), any()))
                .thenReturn(List.of());

        LessonContentChangesResponse r = service.getRequestChanges(7L);

        assertThat(r.isNewLesson()).isTrue();
        assertThat(r.getBaseVersionNo()).isNull();
    }
}
