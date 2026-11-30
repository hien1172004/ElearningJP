-- V73: Seed dữ liệu "chờ xử lý" cho 2 màn hình admin:
--   1) Kiểm duyệt bình luận: báo cáo trạng thái OPEN (spam, xúc phạm, lạc đề, sai thông tin, khác) trên
--      bình luận và phản hồi mới của học viên mẫu (V70).
--   2) Hàng chờ duyệt nội dung:
--      * Khóa N2: 3 bài đầu giáo viên đã gửi duyệt theo bài (lesson_review_requests PENDING, nháp TEACHER = SUBMITTED).
--      * Khóa N1: giáo viên gửi duyệt cả khóa (course_review_requests PENDING, review_status = PENDING_REVIEW).
-- Khóa N1/N2 và giáo viên/học viên mẫu do V70, V71 tạo; thiếu thì khối tương ứng tự bỏ qua.
-- Nội dung bình luận vi phạm chỉ là câu mẫu để thử kiểm duyệt (liên kết dùng tên miền example.com).

DO $$
DECLARE
    v_admin    BIGINT;
    v_teacher  BIGINT;
    v_lesson   BIGINT;
    v_vocab    BIGINT;
    v_an       BIGINT; v_binh BIGINT; v_cuong BIGINT; v_dung BIGINT;
    v_em       BIGINT; v_giang BIGINT; v_hai BIGINT; v_khanh BIGINT;
    v_c_spam   BIGINT; v_c_off BIGINT; v_c_topic BIGINT; v_c_wrong BIGINT; v_c_other BIGINT;
    v_reply    BIGINT;
    v_course   BIGINT;
    v_batch    UUID := gen_random_uuid();
    v_l        RECORD;
BEGIN
    SELECT ur.user_id INTO v_admin
    FROM user_role ur JOIN roles r ON r.id = ur.role_id WHERE r.name = 'ADMIN' ORDER BY ur.user_id LIMIT 1;
    SELECT id INTO v_teacher FROM users WHERE email = 'giaovien.tanaka@demo.jp';
    SELECT id INTO v_an    FROM users WHERE email = 'hocvien.an@demo.jp';
    SELECT id INTO v_binh  FROM users WHERE email = 'hocvien.binh@demo.jp';
    SELECT id INTO v_cuong FROM users WHERE email = 'hocvien.cuong@demo.jp';
    SELECT id INTO v_dung  FROM users WHERE email = 'hocvien.dung@demo.jp';
    SELECT id INTO v_em    FROM users WHERE email = 'hocvien.em@demo.jp';
    SELECT id INTO v_giang FROM users WHERE email = 'hocvien.giang@demo.jp';
    SELECT id INTO v_hai   FROM users WHERE email = 'hocvien.hai@demo.jp';
    SELECT id INTO v_khanh FROM users WHERE email = 'hocvien.khanh@demo.jp';

    -- ===== 1) Kiểm duyệt bình luận =====
    SELECT id INTO v_lesson FROM lessons WHERE deleted = FALSE ORDER BY id LIMIT 1;
    SELECT id INTO v_vocab FROM vocabulary WHERE deleted = FALSE ORDER BY (id = 327) DESC, id LIMIT 1;

    IF v_admin IS NOT NULL AND v_lesson IS NOT NULL AND v_vocab IS NOT NULL
       AND v_an IS NOT NULL AND v_khanh IS NOT NULL
       AND NOT EXISTS (SELECT 1 FROM comment_reports WHERE status = 'OPEN') THEN

        INSERT INTO comments (target_type, target_id, user_id, content, status, created_at, updated_at)
        VALUES ('LESSON', v_lesson, v_cuong,
                'Mua khóa học giá rẻ, liên hệ zalo 0900 000 000 hoặc vào http://example.com/khuyen-mai để nhận ưu đãi!',
                'VISIBLE', now() - interval '5 hours', now() - interval '5 hours')
        RETURNING id INTO v_c_spam;

        INSERT INTO comments (target_type, target_id, user_id, content, status, created_at, updated_at)
        VALUES ('LESSON', v_lesson, v_hai,
                'Giáo viên dạy dở tệ, ai học bài này đúng là phí thời gian.',
                'VISIBLE', now() - interval '4 hours', now() - interval '4 hours')
        RETURNING id INTO v_c_off;

        INSERT INTO comments (target_type, target_id, user_id, content, status, created_at, updated_at)
        VALUES ('VOCABULARY', v_vocab, v_em,
                'Hôm nay trời đẹp quá, tối nay mọi người đi chơi không?',
                'VISIBLE', now() - interval '3 hours', now() - interval '3 hours')
        RETURNING id INTO v_c_topic;

        INSERT INTO comments (target_type, target_id, user_id, content, status, created_at, updated_at)
        VALUES ('LESSON', v_lesson, v_giang,
                'Phần giải thích cách đọc chữ này trong bài hình như bị sai, mình tra từ điển thì khác.',
                'VISIBLE', now() - interval '2 hours', now() - interval '2 hours')
        RETURNING id INTO v_c_wrong;

        INSERT INTO comments (target_type, target_id, user_id, content, status, created_at, updated_at)
        VALUES ('LESSON', v_lesson, v_dung,
                'Link tải trọn bộ đề thi JLPT miễn phí: http://example.com/de-thi-jlpt-free',
                'VISIBLE', now() - interval '90 minutes', now() - interval '90 minutes')
        RETURNING id INTO v_c_other;

        -- Phản hồi có nội dung xúc phạm dưới bình luận về cách đọc
        INSERT INTO comment_replies (comment_id, user_id, content, status, created_at, updated_at)
        VALUES (v_c_wrong, v_khanh, 'Đồ ngốc, không biết thì tự đi mà tìm hiểu, đừng hỏi linh tinh.',
                'VISIBLE', now() - interval '1 hour', now() - interval '1 hour')
        RETURNING id INTO v_reply;
        UPDATE comments SET reply_count = 1 WHERE id = v_c_wrong;

        -- Báo cáo đang chờ xử lý (mỗi người báo 1 lần cho 1 bình luận/phản hồi)
        INSERT INTO comment_reports (reporter_id, comment_id, reply_id, reason, detail, status, created_at, updated_at) VALUES
            (v_binh,  v_c_spam,  NULL, 'SPAM',       'Quảng cáo, để lại số điện thoại và link lạ', 'OPEN', now() - interval '4 hours',    now() - interval '4 hours'),
            (v_dung,  v_c_spam,  NULL, 'SPAM',       NULL,                                         'OPEN', now() - interval '3 hours',    now() - interval '3 hours'),
            (v_an,    v_c_off,   NULL, 'OFFENSIVE',  'Lời lẽ công kích giáo viên',                 'OPEN', now() - interval '3 hours',    now() - interval '3 hours'),
            (v_giang, v_c_topic, NULL, 'OFF_TOPIC',  'Không liên quan đến từ vựng',                'OPEN', now() - interval '2 hours',    now() - interval '2 hours'),
            (v_khanh, v_c_wrong, NULL, 'WRONG_INFO', 'Có thể bài viết sai cách đọc thật, nhờ admin kiểm tra lại', 'OPEN', now() - interval '100 minutes', now() - interval '100 minutes'),
            (v_binh,  v_c_other, NULL, 'OTHER',      'Link lạ, nghi tải file không an toàn',       'OPEN', now() - interval '60 minutes', now() - interval '60 minutes'),
            (v_an,    NULL,      v_reply, 'OFFENSIVE', 'Chửi người hỏi',                           'OPEN', now() - interval '30 minutes', now() - interval '30 minutes'),
            (v_hai,   NULL,      v_reply, 'OFFENSIVE', NULL,                                       'OPEN', now() - interval '20 minutes', now() - interval '20 minutes');
    END IF;

    -- ===== 2a) Hàng chờ duyệt theo bài: khóa N2, 3 bài đầu =====
    IF v_teacher IS NOT NULL AND NOT EXISTS (SELECT 1 FROM lesson_review_requests WHERE status = 'PENDING') THEN
        SELECT id INTO v_course FROM courses WHERE slug = 'jlpt-n2-khoa-hoc-nang-cao' AND deleted = FALSE;
        IF v_course IS NOT NULL THEN
            FOR v_l IN
                SELECT l.id AS lesson_id, d.id AS draft_id, d.draft_revision, d.base_live_revision
                FROM lessons l
                JOIN lesson_drafts d ON d.lesson_id = l.id AND d.kind = 'TEACHER' AND d.status = 'EDITING'
                WHERE l.course_id = v_course AND l.deleted = FALSE
                ORDER BY l.order_index LIMIT 3
            LOOP
                -- Khóa nháp TEACHER như khi giáo viên bấm "Gửi duyệt"; content NULL → admin duyệt sẽ chụp từ nháp đang khóa
                UPDATE lesson_drafts SET status = 'SUBMITTED', has_changes = TRUE, updated_by = v_teacher,
                                         updated_by_name = 'Tanaka Hiroshi (GV demo)', content_updated_at = now(),
                                         updated_at = now()
                WHERE id = v_l.draft_id;

                INSERT INTO lesson_review_requests (lesson_id, course_id, batch_id, submitted_by, note, draft_revision,
                                                    status, major_change, draft_id, base_live_revision)
                VALUES (v_l.lesson_id, v_course, v_batch, v_teacher,
                        'Em đã soạn xong phần kanji, từ vựng và ngữ pháp, nhờ admin duyệt.',
                        v_l.draft_revision, 'PENDING', FALSE, v_l.draft_id, v_l.base_live_revision);
            END LOOP;
            -- Duyệt theo bài không đổi review_status của khóa (giữ EDITING)
        END IF;
    END IF;

    -- ===== 2b) Hàng chờ duyệt cả khóa: khóa N1 =====
    IF v_teacher IS NOT NULL THEN
        SELECT id INTO v_course FROM courses WHERE slug = 'jlpt-n1-khoa-hoc-nang-cao' AND deleted = FALSE;
        IF v_course IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM course_review_requests WHERE course_id = v_course AND status = 'PENDING') THEN
            INSERT INTO course_review_requests (course_id, submitted_by, note, status)
            VALUES (v_course, v_teacher, 'Đã hoàn thiện 6 bài của khóa N1, nhờ admin duyệt và xuất bản.', 'PENDING');
            UPDATE courses SET review_status = 'PENDING_REVIEW' WHERE id = v_course;
        END IF;
    END IF;
END $$;
