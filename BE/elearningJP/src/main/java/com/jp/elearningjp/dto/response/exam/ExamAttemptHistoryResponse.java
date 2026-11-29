package com.jp.elearningjp.dto.response.exam;

import com.jp.elearningjp.shared.enums.AttemptStatus;
import com.jp.elearningjp.shared.enums.AttemptType;
import com.jp.elearningjp.shared.enums.JlptLevel;
import lombok.*;
import lombok.experimental.FieldDefaults;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@FieldDefaults(level = AccessLevel.PRIVATE)
public class ExamAttemptHistoryResponse {
    Long attemptId;
    Long examId;
    String examTitle;
    JlptLevel jlptLevel;
    AttemptType attemptType;
    String sectionTitle;
    AttemptStatus status;
    Instant startedAt;
    Instant submittedAt;
    Integer timeSpentSeconds;
    BigDecimal totalRawScore;
    Integer totalScaledScore;
    Integer totalScaledMaxScore;
    Integer overallPassingScore;
    Boolean passed;
    /** Số phiên bản đề của lượt thi (v1, v2...); null = lượt thi trên đề trực tiếp, không có snapshot. */
    Integer publishedVersionNo;
    List<AttemptGroupScoreResponse> groupScores;
}
