-- V71: Seed khóa học JLPT N2 và N1 (mỗi khóa 6 bài) từ từ vựng / ngữ pháp / kanji đã có trong DB.
-- Mỗi bài gồm: phần Kanji (5 chữ), Từ vựng (10 từ + câu ví dụ), Ngữ pháp (3 mẫu + ví dụ) và 1 quiz 8 câu trắc nghiệm.
-- Khóa ở trạng thái NHÁP (is_published = false, EDITING): admin/giáo viên rà lại rồi gửi duyệt / xuất bản trên giao diện.
-- Nội dung được chọn xác định (md5) từ dữ liệu có sẵn, không bịa thêm. Mỗi bài có đủ nháp ADMIN và nháp TEACHER (V65).
-- Bỏ qua khóa đã tồn tại (theo slug) nên chạy lại không trùng.

DO $$
DECLARE
    v_admin      BIGINT;
    v_lv         VARCHAR;
    v_course     BIGINT;
    v_lesson     BIGINT;
    v_draft      BIGINT;
    v_sec_kanji  BIGINT;
    v_sec_vocab  BIGINT;
    v_sec_gram   BIGINT;
    v_quiz       BIGINT;
    v_question   BIGINT;
    v_vitem      BIGINT;
    v_gitem      BIGINT;
    v_kind       VARCHAR;
    v_k          INT;
    v_q          RECORD;
    v_slug       VARCHAR;
    v_teacher    RECORD;
BEGIN
    SELECT ur.user_id INTO v_admin
    FROM user_role ur JOIN roles r ON r.id = ur.role_id WHERE r.name = 'ADMIN' ORDER BY ur.user_id LIMIT 1;
    IF v_admin IS NULL THEN
        RETURN;   -- DB trống chưa có admin: không có người tạo, bỏ qua
    END IF;

    -- Từ vựng: lấy 60 từ/cấp (có chữ Hán, có nghĩa, có câu ví dụ), chia 6 bài × 10 từ
    CREATE TEMP TABLE tmp_words (lv VARCHAR, lesson_no INT, pos INT, vocab_id BIGINT) ON COMMIT DROP;
    CREATE TEMP TABLE tmp_grammar (lv VARCHAR, lesson_no INT, pos INT, grammar_id BIGINT) ON COMMIT DROP;

    FOREACH v_lv IN ARRAY ARRAY['N2', 'N1'] LOOP
        INSERT INTO tmp_words
        SELECT v_lv, ((t.rn - 1) / 10) + 1, ((t.rn - 1) % 10) + 1, t.id
        FROM (SELECT v.id, row_number() OVER (ORDER BY md5(v.id::text)) AS rn
              FROM vocabulary v
              WHERE v.jlpt_level = v_lv AND v.deleted = FALSE AND v.is_active = TRUE
                AND v.word ~ '[一-龯]' AND v.meaning_vi IS NOT NULL AND length(v.meaning_vi) > 1
                AND v.part_of_speech IN ('NOUN', 'VERB', 'ADJECTIVE', 'ADVERB')
                AND EXISTS (SELECT 1 FROM vocabulary_examples e WHERE e.vocab_id = v.id AND e.deleted = FALSE)) t
        WHERE t.rn <= 60;

        INSERT INTO tmp_grammar
        SELECT v_lv, ((t.rn - 1) / 3) + 1, ((t.rn - 1) % 3) + 1, t.id
        FROM (SELECT g.id, row_number() OVER (ORDER BY md5(g.id::text)) AS rn
              FROM grammar_points g
              WHERE g.jlpt_level = v_lv AND g.deleted = FALSE AND g.is_active = TRUE
                AND jsonb_array_length(g.examples_json) >= 2) t
        WHERE t.rn <= 18;
    END LOOP;

    FOREACH v_lv IN ARRAY ARRAY['N2', 'N1'] LOOP
        v_slug := 'jlpt-' || lower(v_lv) || '-khoa-hoc-nang-cao';
        CONTINUE WHEN EXISTS (SELECT 1 FROM courses WHERE slug = v_slug);
        CONTINUE WHEN NOT EXISTS (SELECT 1 FROM tmp_words WHERE lv = v_lv);

        INSERT INTO courses (title, slug, jlpt_level, description, is_published, created_by,
                             review_status, has_unpublished_changes, is_premium)
        VALUES ('JLPT ' || v_lv || ' — Khóa học nâng cao', v_slug, v_lv,
                'Khóa học luyện thi JLPT ' || v_lv || ': kanji, từ vựng và ngữ pháp theo từng bài, kèm bài kiểm tra cuối bài.',
                FALSE, v_admin, 'EDITING', TRUE, FALSE)
        RETURNING id INTO v_course;

        -- Giao khóa cho giáo viên mẫu (nếu đã có)
        FOR v_teacher IN SELECT id FROM users WHERE email IN ('giaovien.tanaka@demo.jp', 'giaovien.lan@demo.jp') LOOP
            INSERT INTO course_teachers (course_id, teacher_id, assigned_by) VALUES (v_course, v_teacher.id, v_admin);
        END LOOP;

        FOR v_k IN 1..6 LOOP
            CONTINUE WHEN NOT EXISTS (SELECT 1 FROM tmp_words WHERE lv = v_lv AND lesson_no = v_k);

            INSERT INTO lessons (course_id, title, order_index, in_published_version, review_status,
                                 has_unpublished_changes, draft_revision, live_revision)
            VALUES (v_course, 'Bài ' || v_k || ' — Kanji, từ vựng và ngữ pháp ' || v_lv, v_k,
                    FALSE, 'EDITING', FALSE, 0, 0)
            RETURNING id INTO v_lesson;

            -- Nháp ADMIN và nháp TEACHER mang cùng nội dung ban đầu
            FOREACH v_kind IN ARRAY ARRAY['ADMIN', 'TEACHER'] LOOP
                INSERT INTO lesson_drafts (lesson_id, kind, status, base_live_revision, has_changes, draft_revision,
                                           needs_import, updated_by, updated_by_name, content_updated_at)
                VALUES (v_lesson, v_kind, 'EDITING', 0, FALSE, 0, FALSE, v_admin, 'System Admin', now())
                RETURNING id INTO v_draft;

                INSERT INTO lesson_sections (lesson_id, draft_id, section_type, title, order_index)
                VALUES (v_lesson, v_draft, 'KANJI', 'Kanji', 1) RETURNING id INTO v_sec_kanji;
                INSERT INTO lesson_sections (lesson_id, draft_id, section_type, title, order_index)
                VALUES (v_lesson, v_draft, 'VOCABULARY', 'Từ vựng', 2) RETURNING id INTO v_sec_vocab;
                INSERT INTO lesson_sections (lesson_id, draft_id, section_type, title, order_index)
                VALUES (v_lesson, v_draft, 'GRAMMAR', 'Ngữ pháp', 3) RETURNING id INTO v_sec_gram;

                -- Kanji: 5 chữ xuất hiện trong từ vựng của bài
                INSERT INTO lesson_kanji_items (section_id, character_id, order_index)
                SELECT v_sec_kanji, c.character_id, row_number() OVER (ORDER BY c.character_id)
                FROM (SELECT DISTINCT vc.character_id
                      FROM vocabulary_characters vc
                      JOIN writing_characters wc ON wc.id = vc.character_id AND wc.char_type = 'KANJI'
                      WHERE vc.deleted = FALSE AND vc.vocab_id IN
                            (SELECT vocab_id FROM tmp_words WHERE lv = v_lv AND lesson_no = v_k)
                      ORDER BY vc.character_id LIMIT 5) c;

                -- Từ vựng: 10 từ, mỗi từ kèm 1 câu ví dụ chính
                FOR v_q IN SELECT vocab_id, pos FROM tmp_words WHERE lv = v_lv AND lesson_no = v_k ORDER BY pos LOOP
                    INSERT INTO lesson_vocabulary_items (section_id, vocab_id, order_index)
                    VALUES (v_sec_vocab, v_q.vocab_id, v_q.pos) RETURNING id INTO v_vitem;

                    INSERT INTO lesson_vocabulary_examples (vocab_item_id, example_jp, example_vi, example_romaji,
                                                            audio_url, order_index, is_primary)
                    SELECT v_vitem, e.example_jp, e.example_vi, e.example_romaji, e.audio_url, 1, TRUE
                    FROM vocabulary_examples e
                    WHERE e.vocab_id = v_q.vocab_id AND e.deleted = FALSE
                    ORDER BY e.is_primary DESC NULLS LAST, e.order_index NULLS LAST, e.id
                    LIMIT 1;
                END LOOP;

                -- Ngữ pháp: 3 mẫu, mỗi mẫu tối đa 3 ví dụ lấy từ examples_json
                FOR v_q IN SELECT grammar_id, pos FROM tmp_grammar WHERE lv = v_lv AND lesson_no = v_k ORDER BY pos LOOP
                    INSERT INTO lesson_grammar_items (section_id, grammar_id, order_index)
                    VALUES (v_sec_gram, v_q.grammar_id, v_q.pos) RETURNING id INTO v_gitem;

                    INSERT INTO lesson_grammar_examples (grammar_item_id, example_jp, example_vi, order_index)
                    SELECT v_gitem, ex.value ->> 'jp', ex.value ->> 'vi', ex.ord::int
                    FROM grammar_points g,
                         LATERAL jsonb_array_elements(g.examples_json) WITH ORDINALITY AS ex(value, ord)
                    WHERE g.id = v_q.grammar_id AND ex.ord <= 3
                      AND ex.value ->> 'jp' IS NOT NULL AND ex.value ->> 'vi' IS NOT NULL;
                END LOOP;

                -- Quiz cuối bài: 8 câu hỏi nghĩa của từ, 3 đáp án nhiễu cùng cấp + cùng từ loại
                INSERT INTO lesson_quizzes (lesson_id, draft_id, title, description, passing_score_percent)
                VALUES (v_lesson, v_draft, 'Kiểm tra — Bài ' || v_k || ' — ' || v_lv,
                        'Kiểm tra nghĩa của các từ vựng trong bài.', 70)
                RETURNING id INTO v_quiz;

                FOR v_q IN
                    SELECT w.pos, v.id AS vid, v.word, v.hiragana, left(v.meaning_vi, 150) AS meaning, v.part_of_speech
                    FROM tmp_words w JOIN vocabulary v ON v.id = w.vocab_id
                    WHERE w.lv = v_lv AND w.lesson_no = v_k AND w.pos <= 8
                    ORDER BY w.pos
                LOOP
                    INSERT INTO quiz_questions (quiz_id, question_text, explanation, order_index, question_type, vocab_id)
                    VALUES (v_quiz,
                            format('Nghĩa của từ 「%s」(%s) là gì?', v_q.word, v_q.hiragana),
                            format('「%s」đọc là %s, nghĩa là %s.', v_q.word, v_q.hiragana, v_q.meaning),
                            v_q.pos, 'MULTIPLE_CHOICE', v_q.vid)
                    RETURNING id INTO v_question;

                    -- Đáp án đúng nằm ở vị trí xoay vòng 1..4; còn lại là đáp án nhiễu
                    INSERT INTO quiz_options (question_id, option_key, option_text, is_correct)
                    SELECT v_question, o.key, o.txt, o.ok
                    FROM (
                        SELECT row_number() OVER (ORDER BY (CASE WHEN ok THEN 0 ELSE 1 END)) AS rn, txt, ok
                        FROM (
                            SELECT v_q.meaning AS txt, TRUE AS ok
                            UNION ALL
                            (SELECT m.txt, FALSE
                             FROM (SELECT left(d.meaning_vi, 150) AS txt,
                                          row_number() OVER (PARTITION BY left(d.meaning_vi, 150)
                                                             ORDER BY md5(d.id::text || v_q.vid::text)) AS r0
                                   FROM vocabulary d
                                   WHERE d.jlpt_level = v_lv AND d.deleted = FALSE AND d.is_active = TRUE
                                     AND d.part_of_speech = v_q.part_of_speech AND d.id <> v_q.vid
                                     AND d.meaning_vi IS NOT NULL AND length(d.meaning_vi) > 1
                                     AND left(d.meaning_vi, 150) <> v_q.meaning) m
                             WHERE m.r0 = 1
                             ORDER BY md5(m.txt || v_q.vid::text) LIMIT 3)
                        ) base
                    ) ranked
                    CROSS JOIN LATERAL (
                        SELECT ((CASE WHEN ranked.ok THEN (v_q.pos % 4)
                                      ELSE ((v_q.pos % 4) + ranked.rn - 1) % 4 END) + 1)::smallint AS key,
                               ranked.txt, ranked.ok
                    ) o;
                END LOOP;
            END LOOP;
        END LOOP;
    END LOOP;
END $$;
