-- V69: Seed dữ liệu hoạt động mẫu (demo) cho các bảng còn trống.
-- Chạy đúng 1 lần nhờ Flyway. Mọi INSERT đều lấy khóa ngoại từ dữ liệu đang có
-- (user, đề thi, bài học, notebook...) nên DB mới chưa có dữ liệu thì tự bỏ qua, không lỗi.
-- Bỏ qua chat_sessions / chat_messages / chat_extracted_words: module chat cũ, không còn code dùng.

DO $$
DECLARE
    v_students    BIGINT[];
    v_admin       BIGINT;
    v_teacher     BIGINT;
    v_scenario    BIGINT;
    v_session     BIGINT;
    v_exam        BIGINT;
    v_version     BIGINT;
    v_attempt     BIGINT;
    v_uid         BIGINT;
    v_idx         INT := 0;
    v_total_q     INT;
    v_correct_cnt INT;
    v_started     TIMESTAMPTZ;
BEGIN
    -- Học viên = user không có role ADMIN/TEACHER
    SELECT COALESCE(array_agg(u.id ORDER BY u.id), '{}') INTO v_students
    FROM users u
    WHERE u.deleted = FALSE
      AND NOT EXISTS (SELECT 1 FROM user_role ur JOIN roles r ON r.id = ur.role_id
                      WHERE ur.user_id = u.id AND r.name IN ('ADMIN', 'TEACHER'));

    SELECT ur.user_id INTO v_admin
    FROM user_role ur JOIN roles r ON r.id = ur.role_id WHERE r.name = 'ADMIN' ORDER BY ur.user_id LIMIT 1;

    SELECT ur.user_id INTO v_teacher
    FROM user_role ur JOIN roles r ON r.id = ur.role_id WHERE r.name = 'TEACHER' ORDER BY ur.user_id LIMIT 1;

    SELECT id INTO v_scenario FROM ai_scenario ORDER BY id LIMIT 1;

    -- ===== ai_session + ai_message + ai_usage =====
    IF NOT EXISTS (SELECT 1 FROM ai_session) THEN
        FOREACH v_uid IN ARRAY v_students LOOP
            v_idx := v_idx + 1;
            EXIT WHEN v_idx > 3;

            -- Phiên theo tình huống
            INSERT INTO ai_session (user_id, scenario_id, mode, title, completed_tasks, created_at, updated_at)
            VALUES (v_uid, v_scenario, 'SCENARIO', 'Luyện hội thoại theo tình huống', '[0, 1]'::jsonb,
                    now() - (v_idx || ' days')::interval, now() - (v_idx || ' days')::interval)
            RETURNING id INTO v_session;

            INSERT INTO ai_message (session_id, role, text_ja, text_vi, correction, created_at) VALUES
              (v_session, 'AI',   'いらっしゃいませ。ご注文はお決まりですか？', 'Xin chào quý khách. Quý khách đã chọn món chưa ạ?', NULL,
               now() - (v_idx || ' days')::interval),
              (v_session, 'USER', 'ラーメンを一つください。', 'Cho tôi một tô ramen.', NULL,
               now() - (v_idx || ' days')::interval + interval '1 minute'),
              (v_session, 'AI',   'かしこまりました。お飲み物はいかがですか？', 'Vâng ạ. Quý khách dùng đồ uống gì không?', NULL,
               now() - (v_idx || ' days')::interval + interval '2 minutes'),
              (v_session, 'USER', 'みずをください。', 'Cho tôi nước lọc.',
               '{"original": "みずをください", "fixed": "お水をください。", "note_vi": "Nên dùng お水 và thêm dấu câu để lịch sự hơn."}'::jsonb,
               now() - (v_idx || ' days')::interval + interval '3 minutes');

            -- Phiên nói tự do
            INSERT INTO ai_session (user_id, mode, title, completed_tasks, created_at, updated_at)
            VALUES (v_uid, 'FREE', 'Nói chuyện tự do', '[]'::jsonb,
                    now() - (v_idx || ' hours')::interval, now() - (v_idx || ' hours')::interval)
            RETURNING id INTO v_session;

            INSERT INTO ai_message (session_id, role, text_ja, text_vi, created_at) VALUES
              (v_session, 'USER', '今日はいい天気ですね。', 'Hôm nay thời tiết đẹp nhỉ.', now() - (v_idx || ' hours')::interval),
              (v_session, 'AI',   'そうですね。散歩に行きませんか？', 'Đúng vậy nhỉ. Bạn có muốn đi dạo không?',
               now() - (v_idx || ' hours')::interval + interval '1 minute');

            -- Lượng token dùng trong 3 ngày gần nhất
            INSERT INTO ai_usage (user_id, usage_date, tokens_used)
            SELECT v_uid, (current_date - d), 800 + d * 350 + v_idx * 120
            FROM generate_series(0, 2) AS d
            ON CONFLICT DO NOTHING;
        END LOOP;
    END IF;

    -- ===== exam_attempts (SUBMITTED) + student_answers + attempt_group_scores =====
    -- Lấy đề đã xuất bản, có câu hỏi, để tạo 2 lượt thi đã nộp.
    SELECT e.id, e.published_version_id INTO v_exam, v_version
    FROM exams e
    WHERE e.is_published = TRUE AND e.deleted = FALSE
      AND EXISTS (SELECT 1 FROM exam_section_questions q WHERE q.exam_id = e.id AND q.deleted = FALSE)
    ORDER BY e.id LIMIT 1;

    IF v_exam IS NOT NULL THEN
        SELECT count(*) INTO v_total_q FROM exam_section_questions WHERE exam_id = v_exam AND deleted = FALSE;
        v_idx := 0;

        FOREACH v_uid IN ARRAY v_students LOOP
            EXIT WHEN v_idx >= 2;
            CONTINUE WHEN EXISTS (SELECT 1 FROM exam_attempts
                                  WHERE exam_id = v_exam AND user_id = v_uid AND status = 'SUBMITTED');
            v_idx := v_idx + 1;
            v_started := now() - ((v_idx * 2) || ' days')::interval;

            INSERT INTO exam_attempts (user_id, exam_id, started_at, status, attempt_type, published_version_id,
                                       created_at, updated_at)
            VALUES (v_uid, v_exam, v_started, 'SUBMITTED', 'FULL_EXAM', v_version, v_started, v_started)
            RETURNING id INTO v_attempt;

            -- Mỗi câu: lượt 1 sai câu số chia hết cho 4, lượt 2 sai câu số chia hết cho 3 (cố định, không random)
            INSERT INTO student_answers (attempt_id, exam_id, question_id, selected_option_id, is_correct,
                                         points_earned, audio_play_count, created_at, updated_at)
            SELECT v_attempt, v_exam, esq.question_id, pick.option_id, pick.ok,
                   CASE WHEN pick.ok THEN esq.points ELSE 0 END,
                   CASE WHEN es.session_type = 'LISTENING' THEN 1 ELSE 0 END,
                   v_started, v_started
            FROM (SELECT x.*, row_number() OVER (ORDER BY x.section_id, x.question_number) AS rn
                  FROM exam_section_questions x
                  WHERE x.exam_id = v_exam AND x.deleted = FALSE) esq
            JOIN exam_sections es ON es.id = esq.section_id
            CROSS JOIN LATERAL (
                SELECT o.id AS option_id, o.is_correct AS ok
                FROM question_options o
                WHERE o.question_id = esq.question_id AND o.deleted = FALSE
                  AND o.is_correct = NOT (esq.rn % (CASE WHEN v_idx = 1 THEN 4 ELSE 3 END) = 0)
                ORDER BY o.option_key LIMIT 1
            ) pick;

            -- Điểm từng nhóm: quy đổi tuyến tính theo tỉ lệ đúng
            INSERT INTO attempt_group_scores (attempt_id, exam_id, score_group_id, raw_correct_count, raw_total_count,
                                              scaled_score, is_group_passed, created_at, updated_at)
            SELECT v_attempt, v_exam, g.id,
                   count(*) FILTER (WHERE sa.is_correct),
                   count(*),
                   round(COALESCE(g.max_scaled_score, 0)::numeric * count(*) FILTER (WHERE sa.is_correct) / NULLIF(count(*), 0)),
                   round(COALESCE(g.max_scaled_score, 0)::numeric * count(*) FILTER (WHERE sa.is_correct) / NULLIF(count(*), 0))
                       >= COALESCE(g.min_required_score, 0),
                   v_started, v_started
            FROM exam_score_groups g
            JOIN exam_sections es ON es.score_group_id = g.id AND es.exam_id = v_exam AND es.deleted = FALSE
            JOIN exam_section_questions esq ON esq.section_id = es.id AND esq.deleted = FALSE
            JOIN student_answers sa ON sa.attempt_id = v_attempt AND sa.question_id = esq.question_id
            WHERE g.exam_id = v_exam
            GROUP BY g.id, g.max_scaled_score, g.min_required_score;

            -- Tổng hợp vào lượt thi
            SELECT count(*) FILTER (WHERE is_correct) INTO v_correct_cnt FROM student_answers WHERE attempt_id = v_attempt;

            UPDATE exam_attempts a
            SET submitted_at       = v_started + interval '85 minutes',
                time_spent_seconds = 85 * 60,
                total_raw_score    = (SELECT COALESCE(sum(points_earned), 0) FROM student_answers WHERE attempt_id = a.id),
                total_scaled_score = (SELECT COALESCE(sum(scaled_score), 0) FROM attempt_group_scores WHERE attempt_id = a.id),
                is_passed          = (SELECT COALESCE(sum(scaled_score), 0) FROM attempt_group_scores WHERE attempt_id = a.id)
                                         >= COALESCE((SELECT overall_passing_score FROM exams WHERE id = v_exam), 0)
                                     AND NOT EXISTS (SELECT 1 FROM attempt_group_scores
                                                     WHERE attempt_id = a.id AND is_group_passed = FALSE),
                updated_at         = v_started + interval '85 minutes'
            WHERE a.id = v_attempt;
        END LOOP;
    END IF;

    -- ===== lesson_autosaves: bản nháp chưa lưu của giáo viên =====
    IF v_teacher IS NOT NULL AND NOT EXISTS (SELECT 1 FROM lesson_autosaves) THEN
        INSERT INTO lesson_autosaves (user_id, lesson_id, form_key, content)
        SELECT v_teacher, l.id, k.form_key, k.content::jsonb
        FROM (SELECT id FROM lessons WHERE deleted = FALSE ORDER BY id LIMIT 2) l
        CROSS JOIN (VALUES
            ('vocab:new:1', '{"word": "勉強", "reading": "べんきょう", "meaningVi": "học tập"}'),
            ('quiz:new',    '{"question": "「学校」の読み方は？", "options": ["がっこう", "がくこう"]}')
        ) AS k(form_key, content);
    END IF;

    -- ===== notebook_views: người khác xem notebook của chủ sở hữu =====
    IF NOT EXISTS (SELECT 1 FROM notebook_views) THEN
        INSERT INTO notebook_views (notebook_id, user_id, viewed_at)
        SELECT n.id, u.id, now() - ((n.id + u.id) % 7 || ' days')::interval
        FROM notebooks n
        JOIN users u ON u.deleted = FALSE AND u.id <> n.user_id
        WHERE (n.id + u.id) % 2 = 0;
    END IF;

    -- ===== course_review_comments: góp ý của admin trên yêu cầu duyệt khóa =====
    IF v_admin IS NOT NULL AND NOT EXISTS (SELECT 1 FROM course_review_comments) THEN
        INSERT INTO course_review_comments (review_request_id, course_id, content, author_id, resolved,
                                            resolved_by, resolved_at)
        SELECT r.id, r.course_id, c.content, v_admin, c.resolved,
               CASE WHEN c.resolved THEN v_teacher END,
               CASE WHEN c.resolved THEN now() END
        FROM course_review_requests r
        CROSS JOIN (VALUES
            ('Kiểm tra lại cách đọc của các từ trong bài đầu tiên.', TRUE),
            ('Nên thêm ví dụ minh họa cho phần ngữ pháp.', FALSE)
        ) AS c(content, resolved);
    END IF;

    -- ===== comment_dislikes / comment_reply_dislikes (không trùng với like của cùng người) =====
    IF NOT EXISTS (SELECT 1 FROM comment_dislikes) THEN
        INSERT INTO comment_dislikes (user_id, comment_id)
        SELECT u.id, c.id
        FROM comments c
        JOIN users u ON u.deleted = FALSE AND u.id <> c.user_id
        WHERE NOT EXISTS (SELECT 1 FROM comment_likes l WHERE l.user_id = u.id AND l.comment_id = c.id)
          AND (c.id + u.id) % 3 = 0
        LIMIT 5;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM comment_reply_dislikes) THEN
        INSERT INTO comment_reply_dislikes (user_id, reply_id)
        SELECT u.id, r.id
        FROM comment_replies r
        JOIN users u ON u.deleted = FALSE AND u.id <> r.user_id
        WHERE NOT EXISTS (SELECT 1 FROM comment_reply_likes l WHERE l.user_id = u.id AND l.reply_id = r.id)
        LIMIT 3;
    END IF;
END $$;
