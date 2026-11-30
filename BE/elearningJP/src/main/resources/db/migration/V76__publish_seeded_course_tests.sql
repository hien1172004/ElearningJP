-- V76: Xuất bản các bài kiểm tra cuối khóa N5/N4/N3 do V75 seed (đề gắn khóa, MINI_TEST, đang là nháp).
-- Tab "Bài kiểm tra" của khóa học và phía học viên chỉ liệt kê đề ĐÃ XUẤT BẢN (API /exams/course/{id}),
-- nên đề nháp không hiện. Migration này tạo bản phát hành V1 đúng cấu trúc ExamSnapshot
-- (summary / detail / sections[].questions[] với review + taking) giống đề N5 mẫu đã xuất bản sẵn,
-- rồi bật is_published + gắn published_version_id. Chỉ đụng đề gắn khóa chưa xuất bản, MINI_TEST, có câu hỏi.

DO $$
DECLARE
    v_admin   BIGINT;
    v_exam    RECORD;
    v_content JSONB;
    v_version BIGINT;
BEGIN
    SELECT ur.user_id INTO v_admin
    FROM user_role ur JOIN roles r ON r.id = ur.role_id WHERE r.name = 'ADMIN' ORDER BY ur.user_id LIMIT 1;

    FOR v_exam IN
        SELECT e.* FROM exams e
        WHERE e.course_id IS NOT NULL AND e.deleted = FALSE AND e.is_published = FALSE
          AND e.published_version_id IS NULL AND e.exam_type = 'MINI_TEST'
          AND EXISTS (SELECT 1 FROM exam_section_questions q WHERE q.exam_id = e.id AND q.deleted = FALSE)
        ORDER BY e.id
    LOOP
        SELECT jsonb_build_object(
            'schemaVersion', 1,
            'summary', jsonb_build_object(
                'id', v_exam.id, 'title', v_exam.title, 'examType', v_exam.exam_type, 'changelog', NULL,
                'jlptLevel', v_exam.jlpt_level, 'published', FALSE, 'versionNo', NULL, 'pendingRemoval', FALSE,
                'totalQuestions', v_exam.total_questions, 'publishedVersionId', NULL,
                'overallPassingScore', v_exam.overall_passing_score,
                'totalScaledMaxScore', v_exam.total_scaled_max_score,
                'totalDurationMinutes', v_exam.total_duration_minutes),
            'detail', jsonb_build_object(
                'id', v_exam.id, 'title', v_exam.title, 'examType', v_exam.exam_type,
                'jlptLevel', v_exam.jlpt_level, 'published', FALSE,
                'totalQuestions', v_exam.total_questions,
                'overallPassingScore', v_exam.overall_passing_score,
                'totalScaledMaxScore', v_exam.total_scaled_max_score,
                'totalDurationMinutes', v_exam.total_duration_minutes,
                'scoreGroups', COALESCE((
                    SELECT jsonb_agg(jsonb_build_object('id', g.id, 'groupCode', g.group_code,
                                                        'maxScaledScore', g.max_scaled_score,
                                                        'minRequiredScore', g.min_required_score) ORDER BY g.id)
                    FROM exam_score_groups g WHERE g.exam_id = v_exam.id), '[]'::jsonb),
                'sections', COALESCE((
                    SELECT jsonb_agg(jsonb_build_object('id', s.id, 'audioUrl', s.audio_url, 'orderIndex', s.order_index,
                                                        'sessionType', s.session_type, 'sectionTitle', s.section_title,
                                                        'questionCount', (SELECT count(*) FROM exam_section_questions x
                                                                          WHERE x.section_id = s.id AND x.deleted = FALSE),
                                                        'durationMinutes', s.duration_minutes) ORDER BY s.order_index)
                    FROM exam_sections s WHERE s.exam_id = v_exam.id AND s.deleted = FALSE), '[]'::jsonb)),
            'sections', COALESCE((
                SELECT jsonb_agg(jsonb_build_object(
                    'id', s.id, 'audioUrl', s.audio_url, 'orderIndex', s.order_index, 'sessionType', s.session_type,
                    'scoreGroupId', s.score_group_id, 'sectionTitle', s.section_title,
                    'durationMinutes', s.duration_minutes,
                    'questions', COALESCE((
                        SELECT jsonb_agg(jsonb_build_object(
                            'points', esq.points, 'skillType', q.skill_type, 'questionId', q.id,
                            'questionNumber', esq.question_number,
                            'optionIds', (SELECT jsonb_agg(o.id ORDER BY o.option_key) FROM question_options o
                                          WHERE o.question_id = q.id AND o.deleted = FALSE),
                            'correctOptionIds', COALESCE((SELECT jsonb_agg(o.id ORDER BY o.option_key) FROM question_options o
                                          WHERE o.question_id = q.id AND o.deleted = FALSE AND o.is_correct = TRUE), '[]'::jsonb),
                            'review', jsonb_build_object(
                                'id', q.id, 'version', q.version, 'passage', NULL,
                                'audioUrl', q.audio_url, 'imageUrl', q.image_url,
                                'mondaiCode', m.code, 'mondaiNameVi', m.name_vi,
                                'audioStartTime', q.audio_start_time, 'audioEndTime', q.audio_end_time,
                                'questionText', q.question_text, 'starPosition', q.star_position,
                                'transcriptJp', q.transcript_jp, 'transcriptVi', q.transcript_vi,
                                'explanationVi', q.explanation_vi,
                                'instructionJp', m.instruction_jp, 'instructionVi', m.instruction_vi,
                                'studentAnswer', NULL, 'questionNumber', esq.question_number,
                                'hasVisualOptions', COALESCE(q.has_visual_options, FALSE),
                                'options', (SELECT jsonb_agg(jsonb_build_object(
                                                'id', o.id, 'correct', COALESCE(o.is_correct, FALSE), 'optionKey', o.option_key,
                                                'optionText', o.option_text, 'optionImageUrl', o.option_image_url)
                                            ORDER BY o.option_key)
                                            FROM question_options o WHERE o.question_id = q.id AND o.deleted = FALSE)),
                            'taking', jsonb_build_object(
                                'id', q.id, 'passage', NULL,
                                'audioUrl', q.audio_url, 'imageUrl', q.image_url,
                                'mondaiCode', m.code, 'mondaiNameVi', m.name_vi,
                                'audioStartTime', q.audio_start_time, 'audioEndTime', q.audio_end_time,
                                'questionText', q.question_text, 'starPosition', q.star_position,
                                'instructionJp', m.instruction_jp, 'instructionVi', m.instruction_vi,
                                'questionNumber', esq.question_number,
                                'hasVisualOptions', COALESCE(q.has_visual_options, FALSE),
                                'options', (SELECT jsonb_agg(jsonb_build_object(
                                                'id', o.id, 'optionKey', o.option_key,
                                                'optionText', o.option_text, 'optionImageUrl', o.option_image_url)
                                            ORDER BY o.option_key)
                                            FROM question_options o WHERE o.question_id = q.id AND o.deleted = FALSE))
                        ) ORDER BY esq.question_number)
                        FROM exam_section_questions esq
                        JOIN questions q ON q.id = esq.question_id
                        LEFT JOIN mondai_types m ON m.id = q.mondai_type_id
                        WHERE esq.section_id = s.id AND esq.deleted = FALSE), '[]'::jsonb)
                ) ORDER BY s.order_index)
                FROM exam_sections s WHERE s.exam_id = v_exam.id AND s.deleted = FALSE), '[]'::jsonb)
        ) INTO v_content;

        INSERT INTO exam_published_versions (exam_id, version_no, content, published_by, changelog)
        VALUES (v_exam.id, 1, v_content, v_admin, 'Phiên bản phát hành đầu tiên (V1)')
        RETURNING id INTO v_version;

        UPDATE exams SET is_published = TRUE, published_version_id = v_version, updated_at = now()
        WHERE id = v_exam.id;
    END LOOP;
END $$;
