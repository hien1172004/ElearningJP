package com.jp.elearningjp.service.curriculum.snapshot;

import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse;
import com.jp.elearningjp.entity.curriculum.CoursePublishedVersion;
import com.jp.elearningjp.entity.curriculum.LessonReviewRequest;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.repository.curriculum.CoursePublishedVersionRepository;
import com.jp.elearningjp.repository.curriculum.LessonReviewRequestRepository;
import com.jp.elearningjp.service.curriculum.LessonReviewService;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * Thay đổi của bản giáo viên gửi duyệt so với bản học viên đang học <b>lúc gửi</b> — yêu cầu đã duyệt / từ chối
 * vẫn xem lại được giáo viên đã đổi gì (so với bản live hiện tại thì yêu cầu đã duyệt luôn là "không đổi").
 */
@Service
@RequiredArgsConstructor
@FieldDefaults(level = AccessLevel.PRIVATE, makeFinal = true)
public class LessonReviewChangesService {

    LessonReviewService lessonReviewService;
    LessonReviewRequestRepository requestRepository;
    CoursePublishedVersionRepository versionRepository;
    CourseSnapshotReader snapshotReader;
    LessonSnapshotDiffer differ;

    @Transactional(readOnly = true)
    public LessonContentChangesResponse getRequestChanges(Long requestId) {
        // Kiểm tra quyền ADMIN + lấy bản đã gửi (kể cả yêu cầu cũ chưa có bản chụp)
        LessonSnapshot submitted = lessonReviewService.getRequestContent(requestId);
        LessonReviewRequest request = requestRepository.findById(requestId)
                .orElseThrow(() -> new AppException(ErrorCode.LESSON_REVIEW_REQUEST_NOT_FOUND));
        Long lessonId = request.getLesson().getId();

        Optional<CoursePublishedVersion> baseVersion = versionRepository.findLatestContainingLessonBefore(
                        request.getCourse().getId(), lessonId, request.getCreatedAt(), PageRequest.of(0, 1))
                .stream().findFirst();
        LessonSnapshot base = baseVersion
                .flatMap(v -> snapshotReader.findLesson(v.getId(), lessonId))
                .orElse(null);

        LessonContentChangesResponse response = differ.diff(submitted, base);
        if (base != null) {
            response.setBaseVersionNo(baseVersion.get().getVersionNo());
            response.setBasePublishedAt(baseVersion.get().getCreatedAt());
        }
        return response;
    }
}
