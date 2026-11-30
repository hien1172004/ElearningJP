-- V70: Seed tài khoản mẫu (2 giáo viên + 8 học viên) kèm hoạt động học 14 ngày gần nhất.
-- Email dạng *@demo.jp. MẬT KHẨU CHUNG CỦA TẤT CẢ TÀI KHOẢN MẪU: Demo@123456 (BCrypt cost 10).
-- Chỉ dùng cho môi trường dev/demo. Chạy 1 lần nhờ Flyway; bỏ qua tài khoản đã tồn tại (theo email).

DO $$
DECLARE
    v_hash   CONSTANT VARCHAR := '$2a$10$t5n4a6Njeo1e/G43IdilruzsDs8RLDf0H8dp6dWdlQ/kN2IcHeruK';
    v_admin  BIGINT;
    v_uid    BIGINT;
    v_rec    RECORD;
    v_n      INT := 0;
    v_cnt    INT;
    v_level  VARCHAR;
BEGIN
    SELECT ur.user_id INTO v_admin
    FROM user_role ur JOIN roles r ON r.id = ur.role_id WHERE r.name = 'ADMIN' ORDER BY ur.user_id LIMIT 1;

    -- ===== Giáo viên =====
    FOR v_rec IN
        SELECT * FROM (VALUES
            ('giaovien.tanaka@demo.jp', 'Tanaka Hiroshi (GV demo)'),
            ('giaovien.lan@demo.jp',    'Nguyễn Thị Lan (GV demo)')
        ) AS t(email, full_name)
    LOOP
        CONTINUE WHEN EXISTS (SELECT 1 FROM users WHERE email = v_rec.email);
        INSERT INTO users (email, password_hash, full_name, auth_provider, status, email_verified_at)
        VALUES (v_rec.email, v_hash, v_rec.full_name, 'LOCAL', 'ACTIVE', now())
        RETURNING id INTO v_uid;
        INSERT INTO user_role (user_id, role_id) SELECT v_uid, id FROM roles WHERE name = 'TEACHER';
        INSERT INTO user_profiles (user_id, current_level, target_level, daily_study_time_minutes, timezone)
        VALUES (v_uid, 'N1', 'N1', 30, 'Asia/Ho_Chi_Minh');
    END LOOP;

    -- ===== Học viên: email, họ tên, trình độ hiện tại, mục tiêu, mục tiêu từ/tuần =====
    FOR v_rec IN
        SELECT * FROM (VALUES
            ('hocvien.an@demo.jp',     'Nguyễn Văn An',   'BEGINNER', 'N5', 20),
            ('hocvien.binh@demo.jp',   'Trần Thị Bình',   'N5',       'N4', 25),
            ('hocvien.cuong@demo.jp',  'Lê Quốc Cường',   'N5',       'N4', 30),
            ('hocvien.dung@demo.jp',   'Phạm Thùy Dung',  'N4',       'N3', 35),
            ('hocvien.em@demo.jp',     'Hoàng Minh Em',   'N4',       'N3', 30),
            ('hocvien.giang@demo.jp',  'Vũ Hương Giang',  'N3',       'N2', 40),
            ('hocvien.hai@demo.jp',    'Đặng Thanh Hải',  'N3',       'N2', 25),
            ('hocvien.khanh@demo.jp',  'Bùi Gia Khánh',   'N2',       'N1', 50)
        ) AS t(email, full_name, cur, tgt, weekly)
    LOOP
        CONTINUE WHEN EXISTS (SELECT 1 FROM users WHERE email = v_rec.email);
        v_n := v_n + 1;

        INSERT INTO users (email, password_hash, full_name, auth_provider, status, email_verified_at)
        VALUES (v_rec.email, v_hash, v_rec.full_name, 'LOCAL', 'ACTIVE', now())
        RETURNING id INTO v_uid;
        INSERT INTO user_role (user_id, role_id) SELECT v_uid, id FROM roles WHERE name = 'USER';
        INSERT INTO user_profiles (user_id, current_level, target_level, daily_study_time_minutes, timezone, weekly_goal_words)
        VALUES (v_uid, v_rec.cur, v_rec.tgt, 15 + v_n * 5, 'Asia/Ho_Chi_Minh', v_rec.weekly);

        -- Ghi danh khóa N5 đang xuất bản
        INSERT INTO course_enrollments (user_id, course_id, status)
        SELECT v_uid, c.id, 'ACTIVE' FROM courses c
        WHERE c.is_published = TRUE AND c.deleted = FALSE
        ORDER BY c.id LIMIT 1;

        -- Từ cần học theo trình độ mục tiêu (N5 nếu chưa có)
        v_level := CASE WHEN v_rec.tgt IN ('N5', 'N4') THEN v_rec.tgt ELSE 'N4' END;
        v_cnt := 8 + v_n * 5;   -- số từ đã học tăng dần theo học viên

        -- Từ đã học rải trong 14 ngày gần nhất
        INSERT INTO user_learned_items (user_id, target_type, target_key, target_id, source_ref, first_learned_at)
        SELECT v_uid, 'VOCAB', 'id:' || w.id, w.id, 'demo-seed',
               now() - ((w.rn % 14) || ' days')::interval - ((w.rn * 37 % 600) || ' minutes')::interval
        FROM (SELECT id, row_number() OVER (ORDER BY md5(id::text || v_uid::text)) AS rn
              FROM vocabulary
              WHERE jlpt_level = v_level AND deleted = FALSE AND is_active = TRUE) w
        WHERE w.rn <= v_cnt
        ON CONFLICT DO NOTHING;

        -- Thẻ SRS: lấy từ chính các từ vừa học
        INSERT INTO srs_items (user_id, card_type, repetition_count, lapse_count, ease_factor, interval_days,
                               next_review_at, last_reviewed_at, status, vocab_id, introduced_at, created_at, updated_at)
        SELECT v_uid, 'STANDARD',
               CASE WHEN s.rn % 3 = 0 THEN 1 ELSE 3 END,
               CASE WHEN s.rn % 7 = 0 THEN 1 ELSE 0 END,
               2.50,
               CASE WHEN s.rn % 3 = 0 THEN 1 ELSE 6 END,
               date_trunc('day', now()) + ((s.rn % 5 - 1) || ' days')::interval,
               now() - ((s.rn % 4) || ' days')::interval,
               CASE WHEN s.rn % 3 = 0 THEN 'LEARNING' ELSE 'REVIEWING' END,
               s.target_id,
               now() - ((s.rn % 10 + 1) || ' days')::interval,
               now() - ((s.rn % 10 + 1) || ' days')::interval,
               now() - ((s.rn % 4) || ' days')::interval
        FROM (SELECT target_id, row_number() OVER (ORDER BY target_id) AS rn
              FROM user_learned_items WHERE user_id = v_uid AND target_type = 'VOCAB') s
        WHERE s.rn <= 12
          AND NOT EXISTS (SELECT 1 FROM srs_items x WHERE x.user_id = v_uid AND x.vocab_id = s.target_id AND x.deleted = FALSE);

        -- Thống kê theo ngày (14 ngày gần nhất, một số ngày nghỉ)
        INSERT INTO user_daily_stats (user_id, stat_date, study_seconds, cards_reviewed, new_items_learned, xp_earned,
                                      lookups, goal_met, goal_words, lessons_completed, lookups_scored)
        SELECT v_uid, (current_date - d),
               600 + ((d * 7 + v_n * 13) % 20) * 90,
               ((d * 3 + v_n) % 15),
               ((d + v_n) % 6),
               0,
               ((d * 5 + v_n * 2) % 9),
               ((d + v_n) % 6) >= 3,
               5,
               CASE WHEN (d + v_n) % 5 = 0 THEN 1 ELSE 0 END,
               ((d * 5 + v_n * 2) % 9)
        FROM generate_series(0, 13) AS d
        WHERE (d + v_n) % 7 <> 0   -- mỗi tuần nghỉ 1 ngày
        ON CONFLICT DO NOTHING;
    END LOOP;
END $$;
