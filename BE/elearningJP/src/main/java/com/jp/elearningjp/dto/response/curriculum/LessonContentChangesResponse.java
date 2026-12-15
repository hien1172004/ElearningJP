package com.jp.elearningjp.dto.response.curriculum;

import com.jp.elearningjp.dto.response.curriculum.CourseChangesResponse.Status;
import com.jp.elearningjp.shared.enums.LessonSectionType;
import lombok.*;
import lombok.experimental.FieldDefaults;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Chi tiết thay đổi của bản giáo viên gửi duyệt so với bản học viên đang học lúc gửi — để ADMIN thấy đúng mục nào
 * thêm / bỏ / sửa và sửa trường gì. Chỉ liệt kê phần có thay đổi: section / mục không có ở đây là không đổi.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@FieldDefaults(level = AccessLevel.PRIVATE)
public class LessonContentChangesResponse {

    /** Phiên bản học viên đang học lúc gửi; null = bài chưa từng được duyệt (mọi nội dung là mới). */
    Integer baseVersionNo;
    Instant basePublishedAt;
    /** Bài chưa có ở bản học viên lúc gửi. */
    boolean newLesson;
    boolean hasChanges;

    /** Thông tin chung của bài (tên bài). */
    @Builder.Default
    List<FieldChange> lessonFields = new ArrayList<>();

    @Builder.Default
    List<SectionDiff> sections = new ArrayList<>();

    /** null = cả 2 bản đều không có quiz, hoặc quiz không đổi. */
    QuizDiff quiz;

    @Builder.Default
    List<ItemDiff> speaking = new ArrayList<>();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @FieldDefaults(level = AccessLevel.PRIVATE)
    public static class SectionDiff {
        Long sectionId;
        LessonSectionType sectionType;
        String title;
        /** ADDED / REMOVED / MODIFIED. */
        Status status;
        /** Đổi tên phần. */
        @Builder.Default
        List<FieldChange> fields = new ArrayList<>();
        /** Mục thêm / bỏ / sửa (mục REMOVED chỉ có ở đây, kèm nhãn để hiển thị). */
        @Builder.Default
        List<ItemDiff> items = new ArrayList<>();
        boolean reordered;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @FieldDefaults(level = AccessLevel.PRIVATE)
    public static class QuizDiff {
        Status status;
        /** Tiêu đề, mô tả, điểm đạt. */
        @Builder.Default
        List<FieldChange> fields = new ArrayList<>();
        @Builder.Default
        List<ItemDiff> questions = new ArrayList<>();
        boolean reordered;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @FieldDefaults(level = AccessLevel.PRIVATE)
    public static class ItemDiff {
        /** Id của mục (section item / câu quiz); riêng luyện nói là scenarioId. */
        Long id;
        /** ADDED / REMOVED / MODIFIED. */
        Status status;
        /** Nhãn hiển thị (vd "日 — Mặt Trời"); với mục REMOVED lấy từ bản cũ. */
        String label;
        /** Các trường bị sửa (chỉ với MODIFIED). */
        @Builder.Default
        List<FieldChange> fields = new ArrayList<>();
    }

    /**
     * Một trường đổi giá trị. {@code structural = true}: trường có cấu trúc phức tạp, không hiển thị được dạng chữ —
     * chỉ báo "có thay đổi", {@code oldValue}/{@code newValue} để trống.
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @FieldDefaults(level = AccessLevel.PRIVATE)
    public static class FieldChange {
        /** Tên trường theo DTO (vd meaningVi, customMeaning, options); FE đổi sang nhãn tiếng Việt. */
        String field;
        String oldValue;
        String newValue;
        boolean structural;
    }
}
