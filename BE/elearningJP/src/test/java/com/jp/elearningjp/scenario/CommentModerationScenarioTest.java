package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.comment.CommentCreateRequest;
import com.jp.elearningjp.dto.request.comment.CommentReplyCreateRequest;
import com.jp.elearningjp.dto.request.comment.CommentReportRequest;
import com.jp.elearningjp.dto.request.comment.CommentUpdateRequest;
import com.jp.elearningjp.dto.response.comment.CommentReactionResponse;
import com.jp.elearningjp.dto.response.comment.CommentResponse;
import com.jp.elearningjp.dto.response.comment.ModerationItemResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.comment.CommentModerationService;
import com.jp.elearningjp.service.comment.CommentReportService;
import com.jp.elearningjp.service.comment.CommentService;
import com.jp.elearningjp.service.curriculum.CourseTeacherService;
import com.jp.elearningjp.shared.enums.CommentTargetType;
import com.jp.elearningjp.shared.enums.ContentStatus;
import com.jp.elearningjp.shared.enums.ReportReason;
import com.jp.elearningjp.shared.enums.ReportStatus;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario C1 — bình luận, trả lời, reaction, báo cáo và kiểm duyệt.
 *
 * <pre>
 * bình luận → trả lời (lồng nhau) → like / dislike → báo cáo → hàng chờ kiểm duyệt
 *   → ADMIN / giáo viên được giao ẩn / khôi phục / xóa → người viết được báo
 * xóa nội dung thì thông báo trỏ tới nội dung đó cũng bị dọn
 * </pre>
 *
 * Mỗi bước ghi phát domain event; listener {@code AFTER_COMMIT} tạo thông báo cộng đồng / kiểm duyệt
 * (tôn trọng cài đặt tắt thông báo cộng đồng, không tự báo cho mình, không báo trùng). Cần Docker.
 */
class CommentModerationScenarioTest extends ScenarioTestBase {

    @Autowired CommentService commentService;
    @Autowired CommentReportService reportService;
    @Autowired CommentModerationService moderationService;
    @Autowired CourseTeacherService courseTeacherService;

    @Test
    @DisplayName("Bình luận → trả lời lồng nhau → like / dislike: thông báo đúng người, không tự báo mình, không báo trùng; bộ đếm khớp; tắt thông báo cộng đồng thì không nhận")
    void conversationAndReactionsNotifyTheRightPeople() {
        Setup s = setUp();

        // 1. Bình luận: nội dung rỗng / đối tượng không tồn tại bị từ chối
        loginAs(s.author());
        assertErrorCode(() -> commentService.createComment(CommentTargetType.LESSON, s.lessonId(), comment("   ")),
                ErrorCode.COMMENT_CONTENT_EMPTY);
        assertErrorCode(() -> commentService.createComment(CommentTargetType.LESSON, 999_999_999L, comment("x")),
                ErrorCode.COMMENT_INVALID_TARGET);
        long commentId = commentService.createComment(CommentTargetType.LESSON, s.lessonId(), comment("Bài này khó quá")).getId();

        // 2. B trả lời A → A được báo; C trả lời B (lồng) → B được báo, A cũng được báo (chủ bình luận); không ai tự báo mình
        loginAs(s.replier());
        long replyB = commentService.addReply(commentId, reply("Cố lên nhé", null)).getId();
        assertThat(notificationCount(s.author(), "COMMUNITY_REPLY")).isEqualTo(1);
        assertThat(notificationCount(s.replier(), "COMMUNITY_REPLY")).isZero();
        loginAs(s.reactor());
        long replyC = commentService.addReply(commentId, reply("Mình cũng thấy vậy", replyB)).getId();
        assertThat(notificationCount(s.replier(), "COMMUNITY_REPLY")).isEqualTo(1);
        assertThat(notificationCount(s.author(), "COMMUNITY_REPLY")).isEqualTo(2);
        assertThat(commentColumn(commentId, "reply_count")).isEqualTo(2);

        // 3. Trả lời vào reply của bình luận khác bị từ chối (parent phải cùng bình luận)
        loginAs(s.author());
        long otherComment = commentService.createComment(CommentTargetType.LESSON, s.lessonId(), comment("Bình luận khác")).getId();
        loginAs(s.reactor());
        assertErrorCode(() -> commentService.addReply(otherComment, reply("Sai cha", replyB)), ErrorCode.COMMENT_REPLY_INVALID_PARENT);

        // 4. C like → A được báo; bỏ like rồi like lại → không báo trùng; chuyển sang dislike → bộ đếm đổi đúng, không báo like
        CommentReactionResponse liked = commentService.toggleLike(commentId);
        assertThat(liked.isLiked()).isTrue();
        assertThat(liked.getLikeCount()).isEqualTo(1);
        assertThat(notificationCount(s.author(), "COMMUNITY_LIKE")).isEqualTo(1);
        assertThat(commentService.toggleLike(commentId).isLiked()).isFalse();
        assertThat(commentService.toggleLike(commentId).isLiked()).isTrue();
        assertThat(notificationCount(s.author(), "COMMUNITY_LIKE")).isEqualTo(1);
        CommentReactionResponse disliked = commentService.toggleDislike(commentId);
        assertThat(disliked.isDisliked()).isTrue();
        assertThat(disliked.getLikeCount()).isZero();
        assertThat(disliked.getDislikeCount()).isEqualTo(1);
        assertThat(notificationCount(s.author(), "COMMUNITY_LIKE")).isEqualTo(1);

        // 5. Tự like bình luận của mình không tự báo mình
        loginAs(s.author());
        commentService.toggleLike(commentId);
        assertThat(notificationCount(s.author(), "COMMUNITY_LIKE")).isEqualTo(1);

        // 6. Người đã tắt thông báo cộng đồng thì không nhận thông báo trả lời / like
        jdbc.update("INSERT INTO user_settings (user_id, notify_community) VALUES (?, FALSE)", s.author());
        loginAs(s.replier());
        commentService.addReply(commentId, reply("Thêm một ý nữa", null));
        loginAs(s.reactor());
        commentService.toggleReplyLike(replyB);                       // like reply của B (B vẫn nhận, B chưa tắt)
        assertThat(notificationCount(s.author(), "COMMUNITY_REPLY")).isEqualTo(2); // không tăng thêm
        assertThat(notificationCount(s.replier(), "COMMUNITY_LIKE")).isEqualTo(1);
        assertThat(replyC).isNotEqualTo(replyB);
    }

    @Test
    @DisplayName("Chỉ chủ nội dung mới sửa; chủ hoặc ADMIN mới xóa; xóa bình luận / trả lời thì dọn thông báo trỏ tới nó và trừ bộ đếm")
    void ownershipAndDeletionCleanUpNotifications() {
        Setup s = setUp();
        loginAs(s.author());
        long commentId = commentService.createComment(CommentTargetType.LESSON, s.lessonId(), comment("Nội dung gốc")).getId();
        loginAs(s.replier());
        long replyB = commentService.addReply(commentId, reply("Trả lời 1", null)).getId();
        loginAs(s.reactor());
        long replyC = commentService.addReply(commentId, reply("Trả lời lồng", replyB)).getId();
        assertThat(commentColumn(commentId, "reply_count")).isEqualTo(2);
        assertThat(notificationsAbout(commentId)).isPositive();

        // 1. Người khác không sửa / xóa bình luận của A; A sửa được
        loginAs(s.replier());
        assertErrorCode(() -> commentService.updateComment(commentId, update("Sửa trộm")), ErrorCode.COMMENT_FORBIDDEN);
        assertErrorCode(() -> commentService.deleteComment(commentId), ErrorCode.COMMENT_FORBIDDEN);
        loginAs(s.author());
        assertThat(commentService.updateComment(commentId, update("Nội dung đã sửa")).getContent()).isEqualTo("Nội dung đã sửa");

        // 2. B xóa reply của mình kèm reply lồng bên dưới → bộ đếm về 0, thông báo trỏ tới các reply đó biến mất
        loginAs(s.replier());
        commentService.deleteReply(replyB);
        assertThat(commentColumn(commentId, "reply_count")).isZero();
        assertThat(replyNotifications(replyB)).isZero();
        assertThat(replyNotifications(replyC)).isZero();

        // 3. A xóa bình luận của mình → mọi thông báo trỏ tới bình luận đó bị dọn
        loginAs(s.author());
        commentService.deleteComment(commentId);
        assertThat(notificationsAbout(commentId)).isZero();
        assertErrorCode(() -> commentService.toggleLike(commentId), ErrorCode.COMMENT_NOT_FOUND);
    }

    @Test
    @DisplayName("Báo cáo → hàng chờ: không tự báo, không báo trùng; ADMIN ẩn thì báo đóng, người viết được báo kèm lý do, nội dung biến khỏi danh sách và không tương tác được; khôi phục lại hiện ra")
    void reportsFlowIntoModerationQueueAndHidingNotifiesTheAuthor() {
        Setup s = setUp();
        loginAs(s.author());
        long commentId = commentService.createComment(CommentTargetType.LESSON, s.lessonId(), comment("Quảng cáo khóa học lậu")).getId();

        // 1. Báo cáo: không tự báo nội dung mình, mỗi người báo một lần
        assertErrorCode(() -> reportService.reportComment(commentId, report(ReportReason.SPAM)), ErrorCode.COMMENT_REPORT_OWN);
        loginAs(s.replier());
        reportService.reportComment(commentId, report(ReportReason.SPAM));
        assertErrorCode(() -> reportService.reportComment(commentId, report(ReportReason.SPAM)), ErrorCode.COMMENT_ALREADY_REPORTED);
        loginAs(s.reactor());
        reportService.reportComment(commentId, report(ReportReason.OFFENSIVE));

        // 2. Hàng chờ của ADMIN gom 2 báo cáo vào 1 mục; giáo viên được giao thấy, giáo viên khác khóa học thì không
        loginAsAdmin(s.admin());
        ModerationItemResponse item = onlyItem(moderationService.getReportQueue(ReportStatus.OPEN, null, 1, 20).getItems(), commentId);
        assertThat(item.getReportCount()).isEqualTo(2);
        assertThat(item.getReasons()).extracting(r -> r.getReason().name()).containsExactlyInAnyOrder("SPAM", "OFFENSIVE");
        loginAsTeacher(s.teacher());
        assertThat(onlyItem(moderationService.getReportQueue(ReportStatus.OPEN, null, 1, 20).getItems(), commentId)).isNotNull();
        loginAsTeacher(s.strangerTeacher());
        assertThat(moderationService.getReportQueue(ReportStatus.OPEN, null, 1, 20).getItems())
                .extracting(ModerationItemResponse::getId).doesNotContain(commentId);

        // 3. ADMIN ẩn bình luận → báo cáo coi như đã xử lý, người viết được báo kèm lý do, nội dung ẩn khỏi danh sách công khai
        loginAsAdmin(s.admin());
        moderationService.hideComment(commentId, "Spam quảng cáo");
        assertThat(commentColumnText(commentId, "status")).isEqualTo(ContentStatus.HIDDEN.name());
        assertThat(openReports(commentId)).isZero();
        assertThat(notificationCount(s.author(), "COMMENT_MODERATED")).isEqualTo(1);
        assertThat(notificationBody(s.author(), "COMMENT_MODERATED")).contains("Spam quảng cáo");
        loginAs(s.replier());
        assertThat(commentService.getCommentsByTarget(CommentTargetType.LESSON, s.lessonId(), 1, 20).getItems())
                .extracting(CommentResponse::getId).doesNotContain(commentId);
        assertErrorCode(() -> commentService.addReply(commentId, reply("Trả lời nội dung đã ẩn", null)), ErrorCode.COMMENT_NOT_FOUND);
        assertErrorCode(() -> commentService.toggleLike(commentId), ErrorCode.COMMENT_NOT_FOUND);

        // 4. Khôi phục → hiện lại; ẩn / khôi phục lặp lại không báo thêm
        loginAsAdmin(s.admin());
        moderationService.restoreComment(commentId);
        moderationService.hideComment(commentId, "Ẩn lần nữa");
        moderationService.restoreComment(commentId);
        loginAs(s.replier());
        assertThat(commentService.getCommentsByTarget(CommentTargetType.LESSON, s.lessonId(), 1, 20).getItems())
                .extracting(CommentResponse::getId).contains(commentId);
        assertThat(notificationCount(s.author(), "COMMENT_MODERATED")).isEqualTo(2);
    }

    @Test
    @DisplayName("Bỏ qua báo cáo: báo cáo đóng REJECTED mà nội dung vẫn hiện; ADMIN xóa trả lời thì tác giả được báo, bộ đếm giảm; ADMIN tự xử lý nội dung của mình không tự báo")
    void dismissingAndDeletingReportedContent() {
        Setup s = setUp();
        loginAs(s.author());
        long commentId = commentService.createComment(CommentTargetType.LESSON, s.lessonId(), comment("Bình luận bình thường")).getId();
        loginAs(s.replier());
        long replyId = commentService.addReply(commentId, reply("Trả lời gây tranh cãi", null)).getId();
        loginAs(s.reactor());
        reportService.reportReply(replyId, report(ReportReason.OFF_TOPIC));
        assertThat(commentColumn(commentId, "reply_count")).isEqualTo(1);

        // 1. ADMIN bỏ qua báo cáo → REJECTED, nội dung vẫn còn và không ai bị báo
        loginAsAdmin(s.admin());
        moderationService.dismissReplyReports(replyId);
        assertThat(jdbc.queryForObject("SELECT status FROM comment_reports WHERE reply_id = ?", String.class, replyId))
                .isEqualTo("REJECTED");
        assertThat(commentColumnTextOfReply(replyId, "status")).isEqualTo(ContentStatus.VISIBLE.name());
        assertThat(notificationCount(s.replier(), "COMMENT_MODERATED")).isZero();

        // 2. ADMIN xóa trả lời → tác giả được báo, bộ đếm giảm, thông báo trỏ tới reply bị dọn
        moderationService.deleteReply(replyId, "Lạc đề");
        assertThat(notificationCount(s.replier(), "COMMENT_MODERATED")).isEqualTo(1);
        assertThat(commentColumn(commentId, "reply_count")).isZero();
        assertThat(replyNotifications(replyId)).isZero();

        // 3. ADMIN xóa bình luận của chính mình qua kiểm duyệt: không tự báo
        long adminCommentId = commentService.createComment(CommentTargetType.LESSON, s.lessonId(), comment("Thông báo từ quản trị")).getId();
        moderationService.deleteComment(adminCommentId, "Đăng nhầm");
        assertThat(notificationCount(s.admin(), "COMMENT_MODERATED")).isZero();
    }

    @Test
    @DisplayName("Phân quyền kiểm duyệt: học viên không kiểm duyệt được; giáo viên chỉ kiểm duyệt bình luận bài của khóa được giao, không phải bình luận từ vựng; ADMIN kiểm duyệt mọi nơi")
    void moderationPermissions() {
        Setup s = setUp();
        long vocabId = jdbc.queryForObject("SELECT id FROM vocabulary WHERE deleted = FALSE ORDER BY id LIMIT 1", Long.class);
        loginAs(s.author());
        long lessonComment = commentService.createComment(CommentTargetType.LESSON, s.lessonId(), comment("Bình luận ở bài")).getId();
        long vocabComment = commentService.createComment(CommentTargetType.VOCABULARY, vocabId, comment("Bình luận ở từ vựng")).getId();

        // Học viên (kể cả chủ bình luận) không kiểm duyệt; giáo viên không thuộc khóa cũng không
        assertErrorCode(() -> moderationService.hideComment(lessonComment, null), ErrorCode.COMMENT_MODERATION_FORBIDDEN);
        loginAsTeacher(s.strangerTeacher());
        assertErrorCode(() -> moderationService.hideComment(lessonComment, null), ErrorCode.COMMENT_MODERATION_FORBIDDEN);

        // Giáo viên được giao: ẩn được bình luận ở bài của khóa mình, nhưng không đụng được bình luận ở từ vựng
        loginAsTeacher(s.teacher());
        moderationService.hideComment(lessonComment, "Không phù hợp");
        assertThat(commentColumnText(lessonComment, "status")).isEqualTo(ContentStatus.HIDDEN.name());
        assertErrorCode(() -> moderationService.hideComment(vocabComment, null), ErrorCode.COMMENT_MODERATION_FORBIDDEN);

        // ADMIN kiểm duyệt được cả hai
        loginAsAdmin(s.admin());
        moderationService.hideComment(vocabComment, "Vi phạm");
        assertThat(commentColumnText(vocabComment, "status")).isEqualTo(ContentStatus.HIDDEN.name());
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private record Setup(long author, long replier, long reactor, long admin, long teacher, long strangerTeacher,
                         long courseId, long lessonId) {
    }

    /** Khóa đã xuất bản 1 bài; 3 học viên; 1 ADMIN; 1 giáo viên được giao khóa và 1 giáo viên không liên quan. */
    private Setup setUp() {
        CourseFixture course = createPublishedCourse(1);
        Setup s = new Setup(createStudent("tac-gia"), createStudent("nguoi-tra-loi"), createStudent("nguoi-thich"),
                createAdmin("admin-kiem-duyet"), createTeacher("giao-vien-khoa"), createTeacher("giao-vien-khac"),
                course.courseId(), course.lessonIds().get(0));
        loginAsAdmin(s.admin());
        courseTeacherService.assignTeacher(s.courseId(), s.teacher());
        return s;
    }

    private static CommentCreateRequest comment(String content) {
        return CommentCreateRequest.builder().content(content).build();
    }

    private static CommentReplyCreateRequest reply(String content, Long parentReplyId) {
        return CommentReplyCreateRequest.builder().content(content).parentReplyId(parentReplyId).build();
    }

    private static CommentUpdateRequest update(String content) {
        return CommentUpdateRequest.builder().content(content).build();
    }

    private static CommentReportRequest report(ReportReason reason) {
        return CommentReportRequest.builder().reason(reason).build();
    }

    private static ModerationItemResponse onlyItem(java.util.List<ModerationItemResponse> items, long commentId) {
        return items.stream().filter(i -> i.getKind() == ModerationItemResponse.Kind.COMMENT && i.getId() == commentId)
                .findFirst().orElseThrow(() -> new AssertionError("Hàng chờ không có bình luận " + commentId));
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    // ------------------------------------------------------------------ đọc kết quả

    private int notificationCount(long userId, String type) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE user_id = ? AND type = ? AND deleted = FALSE", Integer.class, userId, type);
    }

    private String notificationBody(long userId, String type) {
        return jdbc.queryForObject(
                "SELECT body FROM notifications WHERE user_id = ? AND type = ? AND deleted = FALSE ORDER BY id DESC LIMIT 1",
                String.class, userId, type);
    }

    /** Thông báo cộng đồng còn hiệu lực trỏ tới 1 bình luận. */
    private int notificationsAbout(long commentId) {
        return jdbc.queryForObject("SELECT count(*) FROM notifications WHERE deleted = FALSE "
                + "AND type IN ('COMMUNITY_REPLY', 'COMMUNITY_LIKE') AND data_json->>'commentId' = ?", Integer.class, String.valueOf(commentId));
    }

    private int replyNotifications(long replyId) {
        return jdbc.queryForObject("SELECT count(*) FROM notifications WHERE deleted = FALSE "
                + "AND type IN ('COMMUNITY_REPLY', 'COMMUNITY_LIKE') AND data_json->>'replyId' = ?", Integer.class, String.valueOf(replyId));
    }

    private int openReports(long commentId) {
        return jdbc.queryForObject("SELECT count(*) FROM comment_reports WHERE comment_id = ? AND status = 'OPEN'", Integer.class, commentId);
    }

    private int commentColumn(long commentId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM comments WHERE id = ?", Integer.class, commentId);
    }

    private String commentColumnText(long commentId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM comments WHERE id = ?", String.class, commentId);
    }

    private String commentColumnTextOfReply(long replyId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM comment_replies WHERE id = ?", String.class, replyId);
    }
}
