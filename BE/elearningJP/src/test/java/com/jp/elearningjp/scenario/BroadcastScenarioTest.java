package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.notification.BroadcastRequest;
import com.jp.elearningjp.dto.response.notification.BroadcastResponse;
import com.jp.elearningjp.dto.response.notification.NotificationListResponse;
import com.jp.elearningjp.dto.response.notification.NotificationResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.curriculum.CourseTeacherService;
import com.jp.elearningjp.service.curriculum.EnrollmentService;
import com.jp.elearningjp.service.notification.BroadcastService;
import com.jp.elearningjp.service.notification.NotificationService;
import com.jp.elearningjp.shared.enums.BroadcastAudience;
import com.jp.elearningjp.shared.enums.NotificationType;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario C2 — thông báo hàng loạt (broadcast) và hộp thông báo của người nhận.
 *
 * <pre>
 * giáo viên: chỉ gửi cho học viên khóa được giao; ADMIN: toàn bộ / theo vai trò / học viên một khóa
 * người nhận luôn là tài khoản đang hoạt động, không gồm người gửi; số người nhận xem trước khớp số thật gửi
 * lịch sử: ADMIN thấy tất cả, giáo viên chỉ thấy của mình, lọc theo từ khóa / đối tượng
 * hộp thông báo: danh sách, số chưa đọc, đánh dấu đã đọc, xóa, không đụng được thông báo của người khác
 * </pre>
 *
 * Cần Docker.
 */
class BroadcastScenarioTest extends ScenarioTestBase {

    @Autowired BroadcastService broadcastService;
    @Autowired NotificationService notificationService;
    @Autowired CourseTeacherService courseTeacherService;
    @Autowired EnrollmentService enrollmentService;

    @Test
    @DisplayName("Giáo viên gửi cho học viên khóa được giao: đúng người nhận, bỏ tài khoản bị khóa và người gửi; không gửi được ra ngoài phạm vi; không người nhận thì từ chối")
    void teacherBroadcastsToItsOwnCourseStudentsOnly() {
        Course c = setUp();
        loginAsTeacher(c.teacher());

        // 1. Xem trước và gửi: 2 học viên đang hoạt động (bỏ người chưa đăng ký và người bị khóa)
        assertThat(broadcastService.countRecipients(BroadcastAudience.COURSE_STUDENTS, null, c.courseId())).isEqualTo(2);
        BroadcastResponse sent = broadcastService.send(course(c, "Lịch học tuần này", "Buổi học bù vào thứ bảy", "/courses/" + c.courseId()));
        assertThat(sent.getRecipientCount()).isEqualTo(2);
        assertThat(sent.getSenderId()).isEqualTo(c.teacher());
        for (long enrolled : new long[]{c.student1(), c.student2()}) {
            assertThat(announcementCount(enrolled, sent.getId())).isEqualTo(1);
        }
        for (long other : new long[]{c.notEnrolled(), c.banned(), c.teacher()}) {
            assertThat(announcementCount(other, sent.getId())).as("user %d không được nhận", other).isZero();
        }

        // 2. Giáo viên không gửi được tới toàn hệ thống / theo vai trò / khóa không được giao
        assertErrorCode(() -> broadcastService.send(request(BroadcastAudience.ALL_USERS, null, null)), ErrorCode.BROADCAST_FORBIDDEN);
        assertErrorCode(() -> broadcastService.send(request(BroadcastAudience.ROLE, "USER", null)), ErrorCode.BROADCAST_FORBIDDEN);
        long strangerTeacher = createTeacher("giao-vien-la");
        loginAsTeacher(strangerTeacher);
        assertErrorCode(() -> broadcastService.send(request(BroadcastAudience.COURSE_STUDENTS, null, c.courseId())), ErrorCode.BROADCAST_FORBIDDEN);
        assertErrorCode(() -> broadcastService.countRecipients(BroadcastAudience.COURSE_STUDENTS, null, c.courseId()), ErrorCode.BROADCAST_FORBIDDEN);

        // 3. Đối tượng không hợp lệ hoặc không có người nhận bị từ chối
        loginAsTeacher(c.teacher());
        assertErrorCode(() -> broadcastService.send(request(BroadcastAudience.COURSE_STUDENTS, null, null)), ErrorCode.BROADCAST_INVALID_AUDIENCE);
        assertErrorCode(() -> broadcastService.send(request(null, null, null)), ErrorCode.BROADCAST_INVALID_AUDIENCE);
        CourseFixture empty = createPublishedCourse(1);
        loginAsAdmin(c.admin());
        courseTeacherService.assignTeacher(empty.courseId(), c.teacher());
        loginAsTeacher(c.teacher());
        assertErrorCode(() -> broadcastService.send(request(BroadcastAudience.COURSE_STUDENTS, null, empty.courseId())), ErrorCode.BROADCAST_NO_RECIPIENTS);
    }

    @Test
    @DisplayName("ADMIN gửi theo vai trò và toàn hệ thống: số người nhận xem trước khớp số thật; không gồm người gửi và tài khoản không hoạt động; vai trò lạ bị từ chối")
    void adminBroadcastsByRoleAndToEveryone() {
        Course c = setUp();
        long teacherB = createTeacher("giao-vien-b");
        long bannedTeacher = createTeacher("giao-vien-bi-khoa");
        jdbc.update("UPDATE users SET status = 'BANNED' WHERE id = ?", bannedTeacher);
        long otherAdmin = createAdmin("admin-khac");
        loginAsAdmin(c.admin());

        // 1. Theo vai trò TEACHER (chấp nhận cả tiền tố ROLE_): chỉ giáo viên đang hoạt động
        BroadcastResponse toTeachers = broadcastService.send(request(BroadcastAudience.ROLE, "ROLE_teacher", null));
        assertThat(announcementCount(c.teacher(), toTeachers.getId())).isEqualTo(1);
        assertThat(announcementCount(teacherB, toTeachers.getId())).isEqualTo(1);
        assertThat(announcementCount(bannedTeacher, toTeachers.getId())).isZero();
        assertThat(announcementCount(c.student1(), toTeachers.getId())).isZero();
        assertThat(toTeachers.getRole()).isEqualTo("TEACHER");

        // 2. Theo vai trò ADMIN: ADMIN khác nhận, người gửi không tự nhận
        BroadcastResponse toAdmins = broadcastService.send(request(BroadcastAudience.ROLE, "ADMIN", null));
        assertThat(announcementCount(otherAdmin, toAdmins.getId())).isEqualTo(1);
        assertThat(announcementCount(c.admin(), toAdmins.getId())).isZero();

        // 3. Vai trò lạ / thiếu bị từ chối
        assertErrorCode(() -> broadcastService.send(request(BroadcastAudience.ROLE, "SUPERUSER", null)), ErrorCode.BROADCAST_INVALID_AUDIENCE);
        assertErrorCode(() -> broadcastService.send(request(BroadcastAudience.ROLE, null, null)), ErrorCode.BROADCAST_INVALID_AUDIENCE);

        // 4. Toàn hệ thống: số xem trước = số thật gửi = số tài khoản đang hoạt động trừ người gửi
        long expected = jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE deleted = FALSE AND status = 'ACTIVE' AND id <> ?", Long.class, c.admin());
        assertThat(broadcastService.countRecipients(BroadcastAudience.ALL_USERS, null, null)).isEqualTo(expected);
        BroadcastResponse toAll = broadcastService.send(request(BroadcastAudience.ALL_USERS, null, null));
        assertThat((long) toAll.getRecipientCount()).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE type = 'ANNOUNCEMENT' "
                + "AND data_json->>'broadcastId' = ?", Long.class, String.valueOf(toAll.getId()))).isEqualTo(expected);
        assertThat(announcementCount(c.student1(), toAll.getId())).isEqualTo(1);
        assertThat(announcementCount(c.banned(), toAll.getId())).isZero();
        assertThat(announcementCount(c.admin(), toAll.getId())).isZero();
    }

    @Test
    @DisplayName("Lịch sử gửi: ADMIN thấy tất cả, giáo viên chỉ thấy của mình; lọc theo từ khóa và đối tượng. Hộp thông báo: danh sách, chưa đọc, đánh dấu đã đọc, xóa, không đụng được của người khác")
    void historyAndRecipientInbox() {
        Course c = setUp();
        String tag = UUID.randomUUID().toString().substring(0, 8);

        loginAsTeacher(c.teacher());
        BroadcastResponse byTeacher = broadcastService.send(course(c, "GV-" + tag, "Nội dung của giáo viên", null));
        loginAsAdmin(c.admin());
        BroadcastResponse byAdmin = broadcastService.send(course(c, "AD-" + tag, "Nội dung của quản trị", "/courses/" + c.courseId()));

        // 1. Lịch sử: ADMIN thấy cả hai, giáo viên chỉ thấy lần gửi của mình; lọc từ khóa / đối tượng
        List<Long> adminSees = ids(broadcastService.getHistory(1, 100, tag, null));
        assertThat(adminSees).containsExactlyInAnyOrder(byTeacher.getId(), byAdmin.getId());
        assertThat(ids(broadcastService.getHistory(1, 100, "AD-" + tag, BroadcastAudience.COURSE_STUDENTS))).containsExactly(byAdmin.getId());
        assertThat(ids(broadcastService.getHistory(1, 100, tag, BroadcastAudience.ALL_USERS))).isEmpty();
        loginAsTeacher(c.teacher());
        assertThat(ids(broadcastService.getHistory(1, 100, tag, null))).containsExactly(byTeacher.getId());
        assertThat(ids(broadcastService.getHistory(1, 100))).doesNotContain(byAdmin.getId());

        // 2. Hộp thông báo của học viên: cả hai thông báo, chưa đọc, có đường dẫn khi có link
        NotificationListResponse inbox = notificationService.getList(c.student1(), 1, 50, true, Set.of(NotificationType.ANNOUNCEMENT));
        assertThat(inbox.getUnreadCount()).isEqualTo(2);
        NotificationResponse fromAdmin = inbox.getItems().stream().filter(n -> n.getTitle().equals("AD-" + tag)).findFirst().orElseThrow();
        assertThat(fromAdmin.getType()).isEqualTo(NotificationType.ANNOUNCEMENT);
        assertThat(fromAdmin.getBody()).isEqualTo("Nội dung của quản trị");
        assertThat(fromAdmin.isRead()).isFalse();
        assertThat(fromAdmin.getDataJson().path("link").asText()).isEqualTo("/courses/" + c.courseId());
        assertThat(fromAdmin.getDataJson().path("courseId").asLong()).isEqualTo(c.courseId());

        // 3. Người khác không đánh dấu đã đọc / xóa được thông báo của mình
        assertErrorCode(() -> notificationService.markAsRead(c.student2(), fromAdmin.getId()), ErrorCode.NOTIFICATION_FORBIDDEN);
        assertErrorCode(() -> notificationService.delete(c.student2(), fromAdmin.getId()), ErrorCode.NOTIFICATION_FORBIDDEN);

        // 4. Đánh dấu đã đọc một thông báo (lặp lại vẫn ổn), rồi tất cả; xóa thì biến khỏi danh sách
        notificationService.markAsRead(c.student1(), fromAdmin.getId());
        notificationService.markAsRead(c.student1(), fromAdmin.getId());
        assertThat(notificationService.countUnread(c.student1())).isEqualTo(1);
        notificationService.markAllAsRead(c.student1());
        assertThat(notificationService.countUnread(c.student1())).isZero();
        notificationService.delete(c.student1(), fromAdmin.getId());
        assertThat(notificationService.getList(c.student1(), 1, 50, false, Set.of(NotificationType.ANNOUNCEMENT)).getItems())
                .extracting(NotificationResponse::getTitle).containsExactly("GV-" + tag);
        assertErrorCode(() -> notificationService.markAsRead(c.student1(), fromAdmin.getId()), ErrorCode.NOTIFICATION_NOT_FOUND);
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private record Course(long admin, long teacher, long student1, long student2, long notEnrolled, long banned, long courseId) {
    }

    /** Khóa đã xuất bản với 1 giáo viên được giao; 2 học viên đang học, 1 học viên chưa đăng ký, 1 học viên đã đăng ký nhưng bị khóa. */
    private Course setUp() {
        long admin = createAdmin("admin-thong-bao");
        long teacher = createTeacher("giao-vien");
        long s1 = createStudent("hoc-vien-1");
        long s2 = createStudent("hoc-vien-2");
        long notEnrolled = createStudent("chua-dang-ky");
        long banned = createStudent("bi-khoa");
        CourseFixture fixture = createPublishedCourse(1);

        loginAsAdmin(admin);
        courseTeacherService.assignTeacher(fixture.courseId(), teacher);
        for (long student : new long[]{s1, s2, banned}) {
            loginAs(student);
            enrollmentService.enrollInCourse(fixture.courseId());
        }
        jdbc.update("UPDATE users SET status = 'BANNED' WHERE id = ?", banned);
        loginAsAdmin(admin);
        return new Course(admin, teacher, s1, s2, notEnrolled, banned, fixture.courseId());
    }

    private static BroadcastRequest request(BroadcastAudience audience, String role, Long courseId) {
        return BroadcastRequest.builder().title("Thông báo").body("Nội dung").audience(audience).role(role).courseId(courseId).build();
    }

    private static BroadcastRequest course(Course c, String title, String body, String link) {
        return BroadcastRequest.builder().title(title).body(body).audience(BroadcastAudience.COURSE_STUDENTS)
                .courseId(c.courseId()).link(link).build();
    }

    private static List<Long> ids(com.jp.elearningjp.shared.response.PageResponse<BroadcastResponse> page) {
        return page.getItems().stream().map(BroadcastResponse::getId).toList();
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    // ------------------------------------------------------------------ đọc kết quả

    /** Số thông báo ANNOUNCEMENT của 1 lần gửi mà user nhận được. */
    private int announcementCount(long userId, long broadcastId) {
        return jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'ANNOUNCEMENT' "
                + "AND deleted = FALSE AND data_json->>'broadcastId' = ?", Integer.class, userId, String.valueOf(broadcastId));
    }
}
