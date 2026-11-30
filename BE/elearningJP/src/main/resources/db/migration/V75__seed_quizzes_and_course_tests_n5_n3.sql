-- V75: Seed bài kiểm tra cho khóa N5, N4, N3.
--   A) Quiz cuối bài cho các bài (do admin soạn, không phải bài giáo viên tự tạo) còn thiếu quiz ở nháp ADMIN/TEACHER:
--      hiện là bài 2 và bài 3 của khóa N3. Câu hỏi hỏi nghĩa của chính các từ trong bài; nháp được đánh dấu có thay đổi.
--   B) Bài kiểm tra cuối khóa (MINI_TEST gắn khóa, chưa xuất bản) cho cả 3 khóa: câu Cách đọc / Cách viết Kanji
--      lấy từ chính các từ vựng trong khóa (xác định theo md5, đáp án nhiễu cùng cấp).
-- Bỏ qua phần đã có nên chạy lại không trùng.

DO $$
DECLARE
    v_slugs   CONSTANT TEXT[] := ARRAY['jlpt-n5-khoa-hoc-co-ban', 'jlpt-n4-khoa-hoc-co-ban', 'jlp-n3-khoa-hoc-nang-cao'];
    v_admin   BIGINT;
    v_d       RECORD;
    v_q       RECORD;
    v_c       RECORD;
    v_quiz    BIGINT;
    v_question BIGINT;
    v_exam    BIGINT;
    v_group   BIGINT;
    v_section BIGINT;
    v_type    BIGINT;
    v_num     INT;
    v_n       INT;
    v_read    INT;
    v_title   VARCHAR;
BEGIN
    SELECT ur.user_id INTO v_admin
    FROM user_role ur JOIN roles r ON r.id = ur.role_id WHERE r.name = 'ADMIN' ORDER BY ur.user_id LIMIT 1;
    IF v_admin IS NULL THEN
        RETURN;
    END IF;

    -- ===== A) Quiz cho bài còn thiếu =====
    FOR v_d IN
        SELECT d.id AS draft_id, d.lesson_id, l.order_index, c.jlpt_level
        FROM lesson_drafts d
        JOIN lessons l ON l.id = d.lesson_id AND l.deleted = FALSE AND l.created_kind IS NULL
        JOIN courses c ON c.id = l.course_id AND c.slug = ANY (v_slugs) AND c.deleted = FALSE
        WHERE d.status <> 'ARCHIVED'
          AND NOT EXISTS (SELECT 1 FROM lesson_quizzes q WHERE q.draft_id = d.id AND q.deleted = FALSE)
          AND EXISTS (SELECT 1 FROM lesson_sections s JOIN lesson_vocabulary_items i ON i.section_id = s.id AND i.deleted = FALSE
                      WHERE s.draft_id = d.id AND s.deleted = FALSE)
        ORDER BY d.lesson_id, d.kind
    LOOP
        INSERT INTO lesson_quizzes (lesson_id, draft_id, title, description, passing_score_percent)
        VALUES (v_d.lesson_id, v_d.draft_id, 'Kiểm tra — Bài ' || v_d.order_index || ' — ' || v_d.jlpt_level,
                'Kiểm tra nghĩa của các từ vựng trong bài.', 70)
        RETURNING id INTO v_quiz;
        v_num := 0;

        FOR v_q IN
            SELECT v.id AS vid, v.word, v.hiragana, left(v.meaning_vi, 150) AS meaning, v.part_of_speech
            FROM lesson_sections s
            JOIN lesson_vocabulary_items i ON i.section_id = s.id AND i.deleted = FALSE
            JOIN vocabulary v ON v.id = i.vocab_id
            WHERE s.draft_id = v_d.draft_id AND s.deleted = FALSE AND v.meaning_vi IS NOT NULL AND length(v.meaning_vi) > 1
            ORDER BY i.order_index
            LIMIT 8
        LOOP
            v_num := v_num + 1;
            INSERT INTO quiz_questions (quiz_id, question_text, explanation, order_index, question_type, vocab_id)
            VALUES (v_quiz,
                    format('Nghĩa của từ 「%s」(%s) là gì?', v_q.word, v_q.hiragana),
                    format('「%s」đọc là %s, nghĩa là %s.', v_q.word, v_q.hiragana, v_q.meaning),
                    v_num, 'MULTIPLE_CHOICE', v_q.vid)
            RETURNING id INTO v_question;

            INSERT INTO quiz_options (question_id, option_key, option_text, is_correct)
            SELECT v_question, ((CASE WHEN r.ok THEN v_num % 4 ELSE (v_num % 4 + r.rn - 1) % 4 END) + 1)::smallint, r.txt, r.ok
            FROM (SELECT row_number() OVER (ORDER BY (CASE WHEN ok THEN 0 ELSE 1 END)) AS rn, txt, ok
                  FROM (SELECT v_q.meaning AS txt, TRUE AS ok
                        UNION ALL
                        (SELECT m.txt, FALSE
                         FROM (SELECT left(x.meaning_vi, 150) AS txt,
                                      row_number() OVER (PARTITION BY left(x.meaning_vi, 150)
                                                         ORDER BY md5(x.id::text || v_q.vid::text)) AS r0
                               FROM vocabulary x
                               WHERE x.jlpt_level = v_d.jlpt_level AND x.deleted = FALSE AND x.is_active = TRUE
                                 AND x.part_of_speech = v_q.part_of_speech AND x.id <> v_q.vid
                                 AND x.meaning_vi IS NOT NULL AND length(x.meaning_vi) > 1
                                 AND left(x.meaning_vi, 150) <> v_q.meaning) m
                         WHERE m.r0 = 1
                         ORDER BY md5(m.txt || v_q.vid::text) LIMIT 3)) base) r;
        END LOOP;

        UPDATE lesson_drafts SET has_changes = TRUE, content_updated_at = now(), updated_at = now() WHERE id = v_d.draft_id;
    END LOOP;

    -- ===== B) Bài kiểm tra cuối khóa =====
    CREATE TEMP TABLE tmp_course_pick (course_id BIGINT, lv VARCHAR, rn INT, vocab_id BIGINT,
                                       sentence TEXT, word VARCHAR, hira VARCHAR) ON COMMIT DROP;

    FOR v_c IN SELECT id, title, jlpt_level FROM courses WHERE slug = ANY (v_slugs) AND deleted = FALSE ORDER BY id LOOP
        INSERT INTO tmp_course_pick
        SELECT v_c.id, v_c.jlpt_level, row_number() OVER (ORDER BY md5(t.id::text)), t.id, t.example_jp, t.word, t.hiragana
        FROM (SELECT DISTINCT ON (v.id) v.id, v.word, v.hiragana, e.example_jp
              FROM lessons l
              JOIN lesson_drafts d ON d.lesson_id = l.id AND d.kind = 'ADMIN' AND d.status <> 'ARCHIVED'
              JOIN lesson_sections s ON s.draft_id = d.id AND s.deleted = FALSE
              JOIN lesson_vocabulary_items i ON i.section_id = s.id AND i.deleted = FALSE
              JOIN vocabulary v ON v.id = i.vocab_id
              JOIN vocabulary_examples e ON e.vocab_id = v.id AND e.deleted = FALSE
              WHERE l.course_id = v_c.id AND l.deleted = FALSE AND l.created_kind IS NULL
                AND v.word ~ '[一-龯]' AND v.word <> v.hiragana AND v.hiragana ~ '^[ぁ-ゖー]+$'
                AND position(v.word IN e.example_jp) > 0 AND length(e.example_jp) <= 60
              ORDER BY v.id, e.id) t
        LIMIT 18;
    END LOOP;

    FOR v_c IN SELECT id, title, jlpt_level FROM courses WHERE slug = ANY (v_slugs) AND deleted = FALSE ORDER BY id LOOP
        SELECT count(*) INTO v_n FROM tmp_course_pick WHERE course_id = v_c.id;
        CONTINUE WHEN v_n < 6;
        v_title := 'Kiểm tra cuối khóa — ' || v_c.title;
        CONTINUE WHEN EXISTS (SELECT 1 FROM exams WHERE course_id = v_c.id AND title = v_title);

        INSERT INTO exams (title, exam_type, jlpt_level, total_duration_minutes, total_scaled_max_score,
                           overall_passing_score, total_questions, is_published, created_by, course_id)
        VALUES (v_title, 'MINI_TEST', v_c.jlpt_level, 15, 60, 30, 0, FALSE, v_admin, v_c.id)
        RETURNING id INTO v_exam;
        INSERT INTO exam_score_groups (exam_id, group_code, max_scaled_score, min_required_score)
        VALUES (v_exam, 'LANGUAGE_KNOWLEDGE_READING', 60, 30) RETURNING id INTO v_group;
        INSERT INTO exam_sections (exam_id, score_group_id, session_type, section_title, order_index, duration_minutes)
        VALUES (v_exam, v_group, 'VOCABULARY', 'Phần 1: Từ vựng (15 phút)', 1, 15) RETURNING id INTO v_section;

        v_read := LEAST(10, (v_n + 1) / 2);
        v_num := 0;

        -- Cách đọc Kanji
        SELECT id INTO v_type FROM mondai_types WHERE code = 'KANJI_READING';
        FOR v_q IN SELECT * FROM tmp_course_pick WHERE course_id = v_c.id AND rn <= v_read ORDER BY rn LOOP
            v_num := v_num + 1;
            INSERT INTO questions (mondai_type_id, question_text, explanation_vi, jlpt_level, skill_type, created_by, is_active)
            VALUES (v_type, replace(v_q.sentence, v_q.word, '<u>' || v_q.word || '</u>'),
                    format('「%s」đọc là 「%s」.', v_q.word, v_q.hira), v_c.jlpt_level, 'VOCABULARY', v_admin, TRUE)
            RETURNING id INTO v_question;
            INSERT INTO question_options (question_id, option_key, option_text, is_correct)
            SELECT v_question, (((v_num % 4) + r.rn - 1) % 4 + 1)::smallint, r.txt, r.ok
            FROM (SELECT row_number() OVER (ORDER BY (CASE WHEN ok THEN 0 ELSE 1 END)) AS rn, txt, ok
                  FROM (SELECT v_q.hira AS txt, TRUE AS ok
                        UNION ALL
                        (SELECT d.hiragana, FALSE
                         FROM (SELECT DISTINCT ON (hiragana) hiragana, id FROM vocabulary
                               WHERE jlpt_level = v_c.jlpt_level AND deleted = FALSE AND is_active = TRUE
                                 AND hiragana ~ '^[ぁ-ゖー]+$' AND hiragana <> v_q.hira
                                 AND char_length(hiragana) = char_length(v_q.hira) AND id <> v_q.vocab_id
                               ORDER BY hiragana, id) d
                         ORDER BY md5(d.hiragana || v_q.vocab_id::text) LIMIT 3)) base) r;
            INSERT INTO exam_section_questions (exam_id, section_id, question_id, question_number, points)
            VALUES (v_exam, v_section, v_question, v_num, 1);
        END LOOP;

        -- Cách viết
        SELECT id INTO v_type FROM mondai_types WHERE code = 'ORTHOGRAPHY';
        FOR v_q IN SELECT * FROM tmp_course_pick WHERE course_id = v_c.id AND rn > v_read AND rn <= v_read + 8 ORDER BY rn LOOP
            v_num := v_num + 1;
            INSERT INTO questions (mondai_type_id, question_text, explanation_vi, jlpt_level, skill_type, created_by, is_active)
            VALUES (v_type, replace(v_q.sentence, v_q.word, '<u>' || v_q.hira || '</u>'),
                    format('「%s」viết là 「%s」.', v_q.hira, v_q.word), v_c.jlpt_level, 'VOCABULARY', v_admin, TRUE)
            RETURNING id INTO v_question;
            INSERT INTO question_options (question_id, option_key, option_text, is_correct)
            SELECT v_question, (((v_num % 4) + r.rn - 1) % 4 + 1)::smallint, r.txt, r.ok
            FROM (SELECT row_number() OVER (ORDER BY (CASE WHEN ok THEN 0 ELSE 1 END)) AS rn, txt, ok
                  FROM (SELECT v_q.word AS txt, TRUE AS ok
                        UNION ALL
                        (SELECT d.word, FALSE
                         FROM (SELECT DISTINCT ON (word) word, id FROM vocabulary
                               WHERE jlpt_level = v_c.jlpt_level AND deleted = FALSE AND is_active = TRUE
                                 AND word ~ '[一-龯]' AND hiragana <> v_q.hira AND word <> v_q.word
                                 AND char_length(word) = char_length(v_q.word)
                               ORDER BY word, id) d
                         ORDER BY (CASE WHEN left(d.word, 1) = left(v_q.word, 1) OR right(d.word, 1) = right(v_q.word, 1)
                                        THEN 0 ELSE 1 END), md5(d.word || v_q.vocab_id::text)
                         LIMIT 3)) base) r;
            INSERT INTO exam_section_questions (exam_id, section_id, question_id, question_number, points)
            VALUES (v_exam, v_section, v_question, v_num, 1);
        END LOOP;

        UPDATE exams SET total_questions = v_num WHERE id = v_exam;
    END LOOP;
END $$;
