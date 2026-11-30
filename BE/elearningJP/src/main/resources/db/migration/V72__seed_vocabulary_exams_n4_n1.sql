-- V72: Seed đề thi phần TỪ VỰNG cho N4–N1, sinh từ từ điển có sẵn (vocabulary + vocabulary_examples).
--   * N4: điền câu hỏi vào phần "Từ vựng" của đề N4 đã có sẵn (đang trống, chưa xuất bản).
--   * N3, N2, N1: tạo đề MINI_TEST mới chỉ có phần Từ vựng (chưa xuất bản).
-- Mỗi đề: 10 câu Cách đọc Kanji (mondai 1) + 8 câu Cách viết (mondai 2).
-- Chỉ dùng câu ví dụ có chứa NGUYÊN DẠNG từ cần hỏi để đáp án đúng chắc chắn là hiragana/chữ Hán của từ đó;
-- đáp án nhiễu cùng cấp, khác cách đọc/viết với đáp án đúng.
-- Phần Ngữ pháp, Đọc hiểu, Nghe hiểu cần nội dung biên soạn/âm thanh thật nên KHÔNG seed ở đây.
-- Đề ở trạng thái nháp: admin rà lại rồi xuất bản trên giao diện (khi xuất bản mới sinh bản chụp).

DO $$
DECLARE
    v_admin   BIGINT;
    v_lv      VARCHAR;
    v_exam    BIGINT;
    v_group   BIGINT;
    v_section BIGINT;
    v_qid     BIGINT;
    v_q       RECORD;
    v_num     INT;
    v_type    BIGINT;
    v_exists  BOOLEAN;
    v_title   VARCHAR;
BEGIN
    SELECT ur.user_id INTO v_admin
    FROM user_role ur JOIN roles r ON r.id = ur.role_id WHERE r.name = 'ADMIN' ORDER BY ur.user_id LIMIT 1;
    IF v_admin IS NULL THEN
        RETURN;
    END IF;

    -- Câu hỏi ứng viên: từ có chữ Hán xuất hiện nguyên dạng trong câu ví dụ, 18 từ/cấp, xếp ổn định theo md5
    CREATE TEMP TABLE tmp_pick (lv VARCHAR, rn INT, vocab_id BIGINT, sentence TEXT, word VARCHAR, hira VARCHAR) ON COMMIT DROP;

    FOREACH v_lv IN ARRAY ARRAY['N4', 'N3', 'N2', 'N1'] LOOP
        INSERT INTO tmp_pick
        SELECT v_lv, row_number() OVER (ORDER BY md5(t.id::text)), t.id, t.example_jp, t.word, t.hiragana
        FROM (SELECT DISTINCT ON (v.id) v.id, v.word, v.hiragana, e.example_jp
              FROM vocabulary v
              JOIN vocabulary_examples e ON e.vocab_id = v.id AND e.deleted = FALSE
              WHERE v.jlpt_level = v_lv AND v.deleted = FALSE AND v.is_active = TRUE
                AND v.word ~ '[一-龯]' AND v.word <> v.hiragana
                AND v.hiragana ~ '^[ぁ-ゖー]+$'
                AND position(v.word IN e.example_jp) > 0
                AND length(e.example_jp) <= 60
              ORDER BY v.id, e.id) t
        ORDER BY md5(t.id::text)
        LIMIT 18;
    END LOOP;

    FOREACH v_lv IN ARRAY ARRAY['N4', 'N3', 'N2', 'N1'] LOOP
        CONTINUE WHEN (SELECT count(*) FROM tmp_pick WHERE lv = v_lv) < 18;
        v_exam := NULL;

        IF v_lv = 'N4' THEN
            -- Đề N4 có sẵn, phần Từ vựng đang trống
            SELECT e.id, s.id, s.score_group_id INTO v_exam, v_section, v_group
            FROM exams e JOIN exam_sections s ON s.exam_id = e.id AND s.session_type = 'VOCABULARY' AND s.deleted = FALSE
            WHERE e.jlpt_level = 'N4' AND e.deleted = FALSE AND e.is_published = FALSE
              AND NOT EXISTS (SELECT 1 FROM exam_section_questions q WHERE q.exam_id = e.id AND q.deleted = FALSE)
            ORDER BY e.id LIMIT 1;
        ELSE
            v_title := 'Đề luyện từ vựng JLPT ' || v_lv || ' - Số 01';
            CONTINUE WHEN EXISTS (SELECT 1 FROM exams WHERE title = v_title);

            INSERT INTO exams (title, exam_type, jlpt_level, total_duration_minutes, total_scaled_max_score,
                               overall_passing_score, total_questions, is_published, created_by)
            VALUES (v_title, 'MINI_TEST', v_lv, 20, 60, 30, 0, FALSE, v_admin)
            RETURNING id INTO v_exam;

            INSERT INTO exam_score_groups (exam_id, group_code, max_scaled_score, min_required_score)
            VALUES (v_exam, 'LANGUAGE_KNOWLEDGE_READING', 60, 30) RETURNING id INTO v_group;

            INSERT INTO exam_sections (exam_id, score_group_id, session_type, section_title, order_index, duration_minutes)
            VALUES (v_exam, v_group, 'VOCABULARY', 'Phần 1: Từ vựng (20 phút)', 1, 20)
            RETURNING id INTO v_section;
        END IF;

        CONTINUE WHEN v_exam IS NULL OR v_section IS NULL;
        v_num := 0;

        -- ===== Mondai 1: Cách đọc Kanji (10 câu đầu) =====
        SELECT id INTO v_type FROM mondai_types WHERE code = 'KANJI_READING';
        FOR v_q IN SELECT * FROM tmp_pick WHERE lv = v_lv AND rn <= 10 ORDER BY rn LOOP
            v_num := v_num + 1;
            INSERT INTO questions (mondai_type_id, question_text, explanation_vi, jlpt_level, skill_type, created_by, is_active)
            VALUES (v_type,
                    replace(v_q.sentence, v_q.word, '<u>' || v_q.word || '</u>'),
                    format('「%s」đọc là 「%s」.', v_q.word, v_q.hira),
                    v_lv, 'VOCABULARY', v_admin, TRUE)
            RETURNING id INTO v_qid;

            -- Đáp án nhiễu: cách đọc của từ khác cùng cấp, cùng độ dài, khác đáp án đúng
            INSERT INTO question_options (question_id, option_key, option_text, is_correct)
            SELECT v_qid, (((v_num % 4) + r.rn - 1) % 4 + 1)::smallint, r.txt, r.ok
            FROM (SELECT row_number() OVER (ORDER BY (CASE WHEN ok THEN 0 ELSE 1 END)) AS rn, txt, ok
                  FROM (SELECT v_q.hira AS txt, TRUE AS ok
                        UNION ALL
                        (SELECT d.hiragana, FALSE
                         FROM (SELECT DISTINCT ON (hiragana) hiragana, id FROM vocabulary
                               WHERE jlpt_level = v_lv AND deleted = FALSE AND is_active = TRUE
                                 AND hiragana ~ '^[ぁ-ゖー]+$' AND hiragana <> v_q.hira
                                 AND char_length(hiragana) = char_length(v_q.hira)
                                 AND id <> v_q.vocab_id
                               ORDER BY hiragana, id) d
                         ORDER BY md5(d.hiragana || v_q.vocab_id::text) LIMIT 3)) base) r;

            INSERT INTO exam_section_questions (exam_id, section_id, question_id, question_number, points)
            VALUES (v_exam, v_section, v_qid, v_num, 1);
        END LOOP;

        -- ===== Mondai 2: Cách viết (8 câu sau): hiragana gạch chân, chọn chữ Hán đúng =====
        SELECT id INTO v_type FROM mondai_types WHERE code = 'ORTHOGRAPHY';
        FOR v_q IN SELECT * FROM tmp_pick WHERE lv = v_lv AND rn > 10 ORDER BY rn LOOP
            v_num := v_num + 1;
            INSERT INTO questions (mondai_type_id, question_text, explanation_vi, jlpt_level, skill_type, created_by, is_active)
            VALUES (v_type,
                    replace(v_q.sentence, v_q.word, '<u>' || v_q.hira || '</u>'),
                    format('「%s」viết là 「%s」.', v_q.hira, v_q.word),
                    v_lv, 'VOCABULARY', v_admin, TRUE)
            RETURNING id INTO v_qid;

            -- Đáp án nhiễu: từ có chữ Hán khác cách đọc, ưu tiên cùng độ dài / có chung chữ với đáp án đúng
            INSERT INTO question_options (question_id, option_key, option_text, is_correct)
            SELECT v_qid, (((v_num % 4) + r.rn - 1) % 4 + 1)::smallint, r.txt, r.ok
            FROM (SELECT row_number() OVER (ORDER BY (CASE WHEN ok THEN 0 ELSE 1 END)) AS rn, txt, ok
                  FROM (SELECT v_q.word AS txt, TRUE AS ok
                        UNION ALL
                        (SELECT d.word, FALSE
                         FROM (SELECT DISTINCT ON (word) word, id FROM vocabulary
                               WHERE jlpt_level = v_lv AND deleted = FALSE AND is_active = TRUE
                                 AND word ~ '[一-龯]' AND hiragana <> v_q.hira AND word <> v_q.word
                                 AND char_length(word) = char_length(v_q.word)
                               ORDER BY word, id) d
                         ORDER BY (CASE WHEN left(d.word, 1) = left(v_q.word, 1) OR right(d.word, 1) = right(v_q.word, 1)
                                        THEN 0 ELSE 1 END),
                                  md5(d.word || v_q.vocab_id::text)
                         LIMIT 3)) base) r;

            INSERT INTO exam_section_questions (exam_id, section_id, question_id, question_number, points)
            VALUES (v_exam, v_section, v_qid, v_num, 1);
        END LOOP;

        UPDATE exams SET total_questions = (SELECT count(*) FROM exam_section_questions WHERE exam_id = v_exam AND deleted = FALSE)
        WHERE id = v_exam;
    END LOOP;
END $$;
