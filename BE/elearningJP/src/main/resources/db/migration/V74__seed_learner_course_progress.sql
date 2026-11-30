-- V74: Seed tiến độ học viên mẫu (V70) trong khóa N5 và N4.
--   * 8 học viên có mức tiến độ tăng dần: học viên đầu mới vào bài đầu, học viên cuối xong cả khóa N5.
--   * Học viên trình độ N4 trở lên (từ người thứ 4) ghi danh thêm khóa N4 và học các bài trong đó.
--   * Bài đã xong: COMPLETED, 100%, có điểm quiz 60–99. Bài đang học: IN_PROGRESS, tiến độ theo số mục đã học.
--   * section_progress = số mục đã học mỗi phần (KANJI/VOCABULARY/GRAMMAR), không vượt tổng số mục của bài.
-- Thiếu học viên/khóa mẫu thì tự bỏ qua. Không đụng tiến độ của người dùng đã có.

DO $$
DECLARE
    v_course_slugs CONSTANT TEXT[] := ARRAY['jlpt-n5-khoa-hoc-co-ban', 'jlpt-n4-khoa-hoc-co-ban'];
    v_emails       CONSTANT TEXT[] := ARRAY['hocvien.an@demo.jp', 'hocvien.binh@demo.jp', 'hocvien.cuong@demo.jp',
                                            'hocvien.dung@demo.jp', 'hocvien.em@demo.jp', 'hocvien.giang@demo.jp',
                                            'hocvien.hai@demo.jp', 'hocvien.khanh@demo.jp'];
    v_i        INT;
    v_c        INT;      -- chỉ số khóa (1 = N5, 2 = N4)
    v_uid      BIGINT;
    v_course   BIGINT;
    v_done     INT;      -- số bài đã hoàn thành trong khóa
    v_l        RECORD;
    v_total_k  INT;
    v_total_v  INT;
    v_total_g  INT;
    v_ratio    NUMERIC;
    v_k        INT;
    v_v        INT;
    v_g        INT;
    v_started  TIMESTAMPTZ;
BEGIN
    FOR v_i IN 1..array_length(v_emails, 1) LOOP
        SELECT id INTO v_uid FROM users WHERE email = v_emails[v_i];
        CONTINUE WHEN v_uid IS NULL;

        FOR v_c IN 1..2 LOOP
            -- Khóa N4 chỉ dành cho học viên từ người thứ 4 trở đi
            CONTINUE WHEN v_c = 2 AND v_i < 4;
            SELECT id INTO v_course FROM courses WHERE slug = v_course_slugs[v_c] AND deleted = FALSE;
            CONTINUE WHEN v_course IS NULL;

            v_done := CASE WHEN v_c = 1 THEN (v_i * 3) / 8 ELSE ((v_i - 3) * 3) / 5 END;
            v_ratio := 0.30 + 0.05 * v_i;   -- tỉ lệ đã học của bài đang dở

            INSERT INTO course_enrollments (user_id, course_id, status, created_at, updated_at)
            SELECT v_uid, v_course, 'ACTIVE', now() - ((14 - v_i) || ' days')::interval, now() - ((14 - v_i) || ' days')::interval
            WHERE NOT EXISTS (SELECT 1 FROM course_enrollments
                              WHERE user_id = v_uid AND course_id = v_course AND deleted = FALSE);

            FOR v_l IN
                SELECT row_number() OVER (ORDER BY l.order_index) AS rn, l.id AS lesson_id
                FROM lessons l
                WHERE l.course_id = v_course AND l.deleted = FALSE AND l.in_published_version = TRUE
                  AND l.created_kind IS NULL
                ORDER BY l.order_index LIMIT 3
            LOOP
                CONTINUE WHEN v_l.rn > v_done + 1;   -- chưa tới bài này
                CONTINUE WHEN EXISTS (SELECT 1 FROM user_lesson_progress
                                      WHERE user_id = v_uid AND lesson_id = v_l.lesson_id AND deleted = FALSE);

                -- Tổng số mục mỗi phần, tính trên nháp ADMIN của bài
                SELECT
                    COALESCE((SELECT count(*) FROM lesson_kanji_items i JOIN lesson_sections s ON s.id = i.section_id
                              JOIN lesson_drafts d ON d.id = s.draft_id
                              WHERE s.lesson_id = v_l.lesson_id AND d.kind = 'ADMIN' AND d.status <> 'ARCHIVED'
                                AND s.section_type = 'KANJI' AND i.deleted = FALSE AND s.deleted = FALSE), 0),
                    COALESCE((SELECT count(*) FROM lesson_vocabulary_items i JOIN lesson_sections s ON s.id = i.section_id
                              JOIN lesson_drafts d ON d.id = s.draft_id
                              WHERE s.lesson_id = v_l.lesson_id AND d.kind = 'ADMIN' AND d.status <> 'ARCHIVED'
                                AND s.section_type = 'VOCABULARY' AND i.deleted = FALSE AND s.deleted = FALSE), 0),
                    COALESCE((SELECT count(*) FROM lesson_grammar_items i JOIN lesson_sections s ON s.id = i.section_id
                              JOIN lesson_drafts d ON d.id = s.draft_id
                              WHERE s.lesson_id = v_l.lesson_id AND d.kind = 'ADMIN' AND d.status <> 'ARCHIVED'
                                AND s.section_type = 'GRAMMAR' AND i.deleted = FALSE AND s.deleted = FALSE), 0)
                INTO v_total_k, v_total_v, v_total_g;

                v_started := now() - ((12 - v_i + (3 - v_l.rn)) || ' days')::interval;

                IF v_l.rn <= v_done THEN
                    v_k := v_total_k; v_v := v_total_v; v_g := v_total_g;
                    INSERT INTO user_lesson_progress (user_id, lesson_id, status, started_at, last_accessed_at, completed_at,
                                                      best_score, section_progress, progress_percent, created_at, updated_at)
                    VALUES (v_uid, v_l.lesson_id, 'COMPLETED', v_started, v_started + interval '2 days',
                            v_started + interval '2 days',
                            60 + ((v_i * 17 + v_l.rn::int * 11) % 40),
                            jsonb_build_object('KANJI', v_k, 'VOCABULARY', v_v, 'GRAMMAR', v_g),
                            100, v_started, v_started + interval '2 days');
                ELSE
                    v_k := floor(v_total_k * v_ratio);
                    v_v := floor(v_total_v * v_ratio);
                    v_g := floor(v_total_g * v_ratio);
                    INSERT INTO user_lesson_progress (user_id, lesson_id, status, started_at, last_accessed_at,
                                                      section_progress, progress_percent, created_at, updated_at)
                    VALUES (v_uid, v_l.lesson_id, 'IN_PROGRESS', v_started, now() - ((v_i % 3) || ' days')::interval,
                            jsonb_build_object('KANJI', v_k, 'VOCABULARY', v_v, 'GRAMMAR', v_g),
                            CASE WHEN v_total_k + v_total_v + v_total_g = 0 THEN 0
                                 ELSE round(100.0 * (v_k + v_v + v_g) / (v_total_k + v_total_v + v_total_g))::int END,
                            v_started, now() - ((v_i % 3) || ' days')::interval);
                END IF;
            END LOOP;
        END LOOP;
    END LOOP;
END $$;
