package com.jp.elearningjp.repository.curriculum;

import com.jp.elearningjp.entity.curriculum.CoursePublishedVersion;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public interface CoursePublishedVersionRepository extends JpaRepository<CoursePublishedVersion, Long> {

    @Query("SELECT COALESCE(MAX(v.versionNo), 0) FROM CoursePublishedVersion v WHERE v.courseId = :courseId")
    int findMaxVersionNo(@Param("courseId") Long courseId);

    /**
     * Phiên bản mới nhất của khóa tạo trước {@code before} mà có bài {@code lessonId} — bản học viên đang học tại
     * thời điểm đó (truyền {@code PageRequest.of(0, 1)}).
     */
    @Query("SELECT v FROM CoursePublishedVersion v WHERE v.courseId = :courseId AND v.createdAt < :before "
            + "AND EXISTS (SELECT 1 FROM CoursePublishedLesson pl WHERE pl.publishedVersionId = v.id "
            + "AND pl.lessonId = :lessonId) ORDER BY v.versionNo DESC")
    List<CoursePublishedVersion> findLatestContainingLessonBefore(@Param("courseId") Long courseId,
                                                                   @Param("lessonId") Long lessonId,
                                                                   @Param("before") Instant before,
                                                                   Pageable pageable);
}
