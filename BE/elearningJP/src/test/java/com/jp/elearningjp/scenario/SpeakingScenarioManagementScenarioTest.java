package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.speaking.AdminScenarioRequest;
import com.jp.elearningjp.dto.request.speaking.CreateCustomScenarioRequest;
import com.jp.elearningjp.dto.response.speaking.AdminScenarioResponse;
import com.jp.elearningjp.dto.response.speaking.AiScenarioResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.speaking.AdminScenarioService;
import com.jp.elearningjp.service.speaking.AiScenarioService;
import com.jp.elearningjp.shared.enums.JlptLevel;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario B9 — quản lý kịch bản luyện nói AI và việc học viên thấy kịch bản.
 *
 * <pre>
 * ADMIN tạo / sửa / xóa: nội dung được chuẩn hóa (cắt khoảng trắng, đánh lại số thứ tự nhiệm vụ, bỏ trường trống)
 * học viên: thấy kịch bản công khai (không thấy kịch bản "chỉ dùng trong bài" hay chủ đề luyện bài), xem được chi tiết theo id
 * giáo viên chỉ quản lý kịch bản của mình; ADMIN quản lý tất cả, kể cả kịch bản hệ thống và cộng đồng
 * người dùng tạo kịch bản cộng đồng → mọi học viên thấy; xóa kịch bản thì phiên luyện nói cũ vẫn còn
 * </pre>
 *
 * Mỗi test dùng mã chủ đề riêng nên không lẫn với kịch bản seed hay của test khác. Cần Docker.
 */
class SpeakingScenarioManagementScenarioTest extends ScenarioTestBase {

    @Autowired AdminScenarioService adminScenarioService;
    @Autowired AiScenarioService aiScenarioService;

    @Test
    @DisplayName("ADMIN tạo → chuẩn hóa nội dung; học viên thấy (trừ kịch bản chỉ dùng trong bài / chủ đề luyện bài); sửa đánh lại số nhiệm vụ; xóa thì biến mất nhưng phiên cũ còn")
    void adminCreatesUpdatesAndDeletesAScenario() {
        long adminId = createAdmin("admin-kich-ban");
        long learnerId = createStudent("hoc-vien");
        String topic = uniqueTopic();
        loginAsAdmin(adminId);

        // 1. Tạo: khoảng trắng bị cắt, nhiệm vụ đánh số 0..n-1, trường trống bị bỏ, mặc định không premium
        AdminScenarioResponse created = adminScenarioService.createScenario(request(topic, "  Đặt món ở nhà hàng  ")
                .tasks(List.of(new AdminScenarioRequest.TaskItem("  Chào nhân viên  "), new AdminScenarioRequest.TaskItem("Gọi món")))
                .sampleDialogue(List.of(new AdminScenarioRequest.DialogueLine("AI", "  いらっしゃいませ  ", "  "),
                        new AdminScenarioRequest.DialogueLine("USER", "メニューをください", "Cho tôi thực đơn")))
                .vocabulary(List.of(new AdminScenarioRequest.VocabItem("  注文  ", " ", "gọi món")))
                .grammar(List.of(new AdminScenarioRequest.GrammarItem("〜をください", "cho tôi ...", "", null)))
                .tips(List.of("  Nói chậm  "))
                .build());
        assertThat(created.getTitle()).isEqualTo("Đặt món ở nhà hàng");
        assertThat(created.getIsPremium()).isFalse();
        assertThat(created.getCreatedById()).isEqualTo(adminId);
        assertThat(created.getTasks()).hasSize(2);
        assertThat(created.getTasks().get(0).path("id").asInt()).isZero();
        assertThat(created.getTasks().get(0).path("text").asText()).isEqualTo("Chào nhân viên");
        assertThat(created.getTasks().get(1).path("id").asInt()).isEqualTo(1);
        assertThat(created.getSampleDialogue().get(0).has("vi")).isFalse();                  // bản dịch trống bị bỏ
        assertThat(created.getSampleDialogue().get(0).path("text").asText()).isEqualTo("いらっしゃいませ");
        assertThat(created.getVocabulary().get(0).has("reading")).isFalse();                 // cách đọc trống bị bỏ
        assertThat(created.getVocabulary().get(0).path("word").asText()).isEqualTo("注文");
        assertThat(created.getGrammar().get(0).has("example")).isFalse();
        assertThat(created.getTips().get(0).asText()).isEqualTo("Nói chậm");

        // 2. Học viên thấy kịch bản công khai theo chủ đề; kịch bản chỉ dùng trong bài và chủ đề luyện bài thì ẩn nhưng xem được theo id
        AdminScenarioResponse premium = adminScenarioService.createScenario(request(topic, "Kịch bản premium").isPremium(true).build());
        AdminScenarioResponse lessonOnly = adminScenarioService.createScenario(request(topic, "Chỉ dùng trong bài").isLessonOnly(true).build());
        AdminScenarioResponse lessonPractice = adminScenarioService.createScenario(request("LESSON_PRACTICE", "Luyện bài " + topic).build());
        loginAs(learnerId);
        List<AiScenarioResponse> visible = aiScenarioService.getScenarios(topic, JlptLevel.N5);
        assertThat(visible).extracting(AiScenarioResponse::getId).containsExactlyInAnyOrder(created.getId(), premium.getId());
        assertThat(visible).filteredOn(s -> s.getId().equals(premium.getId())).extracting(AiScenarioResponse::isPremium).containsExactly(true);
        assertThat(aiScenarioService.getScenarios(topic, JlptLevel.N1)).isEmpty();
        assertThat(aiScenarioService.getScenarioById(lessonOnly.getId()).getTitle()).isEqualTo("Chỉ dùng trong bài");
        assertThat(aiScenarioService.getScenarios("LESSON_PRACTICE", null)).extracting(AiScenarioResponse::getId).doesNotContain(lessonPractice.getId());

        // 3. Sửa: nhiệm vụ được thay và đánh lại số; học viên thấy bản mới
        loginAsAdmin(adminId);
        AdminScenarioResponse updated = adminScenarioService.updateScenario(created.getId(), request(topic, "Đặt món (bản mới)")
                .tasks(List.of(new AdminScenarioRequest.TaskItem("Nhiệm vụ duy nhất"))).build());
        assertThat(updated.getTasks()).hasSize(1);
        assertThat(updated.getTasks().get(0).path("id").asInt()).isZero();
        assertThat(updated.getSampleDialogue()).isEmpty();
        loginAs(learnerId);
        assertThat(aiScenarioService.getScenarioById(created.getId()).getTitle()).isEqualTo("Đặt món (bản mới)");

        // 4. Xóa: biến mất khỏi quản trị và học viên; phiên luyện nói đã dùng kịch bản vẫn còn (scenario_id về null)
        long sessionId = jdbc.queryForObject("INSERT INTO ai_session (user_id, scenario_id, mode, title) VALUES (?, ?, 'SCENARIO', 'Phiên cũ') RETURNING id",
                Long.class, learnerId, created.getId());
        loginAsAdmin(adminId);
        adminScenarioService.deleteScenario(created.getId());
        assertErrorCode(() -> adminScenarioService.getScenario(created.getId()), ErrorCode.AI_SCENARIO_NOT_FOUND);
        assertErrorCode(() -> adminScenarioService.deleteScenario(created.getId()), ErrorCode.AI_SCENARIO_NOT_FOUND);
        loginAs(learnerId);
        assertErrorCode(() -> aiScenarioService.getScenarioById(created.getId()), ErrorCode.AI_SCENARIO_NOT_FOUND);
        assertThat(jdbc.queryForObject("SELECT scenario_id FROM ai_session WHERE id = ?", Long.class, sessionId)).isNull();
        assertThat(jdbc.queryForObject("SELECT title FROM ai_session WHERE id = ?", String.class, sessionId)).isEqualTo("Phiên cũ");
    }

    @Test
    @DisplayName("Giáo viên chỉ thấy và quản lý kịch bản của mình; ADMIN thấy và quản lý tất cả, kể cả kịch bản hệ thống; lọc theo từ khóa / chủ đề / cấp độ; phân trang được giới hạn")
    void teachersManageOnlyTheirOwnScenarios() {
        long adminId = createAdmin("admin-kich-ban");
        long teacherA = createTeacher("giao-vien-a");
        long teacherB = createTeacher("giao-vien-b");
        String topic = uniqueTopic();

        loginAsAdmin(adminId);
        long byAdmin = adminScenarioService.createScenario(request(topic, "Của quản trị").build()).getId();
        loginAsTeacher(teacherA);
        long byA = adminScenarioService.createScenario(request(topic, "Của giáo viên A").jlptLevel(JlptLevel.N4).build()).getId();
        loginAsTeacher(teacherB);
        long byB = adminScenarioService.createScenario(request(topic, "Của giáo viên B").build()).getId();
        long systemScenario = jdbc.queryForObject("SELECT id FROM ai_scenario WHERE created_by IS NULL ORDER BY id LIMIT 1", Long.class);

        // 1. Giáo viên A chỉ thấy kịch bản của mình
        loginAsTeacher(teacherA);
        assertThat(ids(adminScenarioService.getScenarios(null, topic, null, 1, 50))).containsExactly(byA);
        assertThat(adminScenarioService.getScenario(byA).getCreatedById()).isEqualTo(teacherA);

        // 2. Không đọc / sửa / xóa được kịch bản của người khác hay của hệ thống
        for (long notMine : new long[]{byAdmin, byB, systemScenario}) {
            assertErrorCode(() -> adminScenarioService.getScenario(notMine), ErrorCode.AI_SCENARIO_FORBIDDEN);
            assertErrorCode(() -> adminScenarioService.updateScenario(notMine, request(topic, "Sửa trộm").build()), ErrorCode.AI_SCENARIO_FORBIDDEN);
            assertErrorCode(() -> adminScenarioService.deleteScenario(notMine), ErrorCode.AI_SCENARIO_FORBIDDEN);
        }
        assertErrorCode(() -> adminScenarioService.getScenario(999_999_999L), ErrorCode.AI_SCENARIO_NOT_FOUND);

        // 3. ADMIN thấy cả 3 kịch bản của chủ đề; lọc theo từ khóa / cấp độ; sửa và xóa được kịch bản của giáo viên và hệ thống
        loginAsAdmin(adminId);
        assertThat(ids(adminScenarioService.getScenarios(null, topic, null, 1, 50))).containsExactlyInAnyOrder(byAdmin, byA, byB);
        assertThat(ids(adminScenarioService.getScenarios("giáo viên b", topic, null, 1, 50))).containsExactly(byB);
        assertThat(ids(adminScenarioService.getScenarios(null, topic, JlptLevel.N4, 1, 50))).containsExactly(byA);
        assertThat(adminScenarioService.updateScenario(byA, request(topic, "Admin sửa giúp").jlptLevel(JlptLevel.N4).build()).getTitle())
                .isEqualTo("Admin sửa giúp");
        assertThat(adminScenarioService.getScenario(byA).getCreatedById()).isEqualTo(teacherA); // người tạo giữ nguyên
        assertThat(adminScenarioService.getScenario(systemScenario)).isNotNull();
        adminScenarioService.deleteScenario(byB);
        assertThat(ids(adminScenarioService.getScenarios(null, topic, null, 1, 50))).containsExactlyInAnyOrder(byAdmin, byA);

        // 4. Phân trang: kích thước bị chặn trong [1, 100], trang nhỏ hơn 1 coi như trang 1
        assertThat(adminScenarioService.getScenarios(null, topic, null, 0, 1000).getSize()).isEqualTo(100);
        assertThat(adminScenarioService.getScenarios(null, topic, null, 0, 1000).getPage()).isEqualTo(1);
        assertThat(adminScenarioService.getScenarios(null, topic, null, 1, 1).getItems()).hasSize(1);
        assertThat(adminScenarioService.getScenarios(null, topic, null, 1, 1).getTotalElements()).isEqualTo(2);
    }

    @Test
    @DisplayName("Người dùng tạo kịch bản cộng đồng: mọi học viên thấy; tiêu đề mặc định lấy từ mô tả; có nhiệm vụ mặc định; ADMIN quản lý được, giáo viên không")
    void communityScenariosAreVisibleToEveryoneButManagedByAdmins() {
        long adminId = createAdmin("admin-kich-ban");
        long creatorId = createStudent("nguoi-tao");
        long otherLearnerId = createStudent("nguoi-khac");
        long teacherId = createTeacher("giao-vien");
        String longDescription = "Tôi muốn luyện hỏi đường tới ga tàu gần nhất bằng tiếng Nhật";

        loginAs(creatorId);
        AiScenarioResponse created = aiScenarioService.createCustomScenario(CreateCustomScenarioRequest.builder()
                .userRole("Du khách").aiRole("Người qua đường").description(longDescription).jlptLevel(JlptLevel.N5).build());
        assertThat(created.getTopicId()).isEqualTo("COMMUNITY");
        assertThat(created.getTitle()).isEqualTo(longDescription.substring(0, 30) + "...");
        assertThat(created.getTasks()).hasSize(3);
        assertThat(created.isPremium()).isFalse();
        AiScenarioResponse titled = aiScenarioService.createCustomScenario(CreateCustomScenarioRequest.builder()
                .userRole("Khách").aiRole("Nhân viên").description("Mua vé").jlptLevel(JlptLevel.N5).title("  Mua vé tàu  ").build());
        assertThat(titled.getTitle()).isEqualTo("Mua vé tàu");

        // 1. Học viên khác thấy kịch bản cộng đồng
        loginAs(otherLearnerId);
        assertThat(aiScenarioService.getScenarios("COMMUNITY", JlptLevel.N5)).extracting(AiScenarioResponse::getId)
                .contains(created.getId(), titled.getId());

        // 2. Giáo viên không quản lý được (không phải của mình); ADMIN thấy, sửa và xóa được
        loginAsTeacher(teacherId);
        assertErrorCode(() -> adminScenarioService.getScenario(created.getId()), ErrorCode.AI_SCENARIO_FORBIDDEN);
        assertThat(ids(adminScenarioService.getScenarios(null, "COMMUNITY", null, 1, 100))).doesNotContain(created.getId());
        loginAsAdmin(adminId);
        assertThat(adminScenarioService.getScenario(created.getId()).getCreatedById()).isEqualTo(creatorId);
        adminScenarioService.deleteScenario(created.getId());
        adminScenarioService.deleteScenario(titled.getId());
        loginAs(otherLearnerId);
        assertThat(aiScenarioService.getScenarios("COMMUNITY", JlptLevel.N5)).extracting(AiScenarioResponse::getId)
                .doesNotContain(created.getId(), titled.getId());
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    /** Mã chủ đề chỉ gồm chữ in hoa và gạch dưới (đúng ràng buộc), duy nhất cho mỗi test. */
    private static String uniqueTopic() {
        StringBuilder sb = new StringBuilder("SCN_");
        for (int i = 0; i < 10; i++) {
            sb.append((char) ('A' + ThreadLocalRandom.current().nextInt(26)));
        }
        return sb.toString();
    }

    /** Yêu cầu tối thiểu hợp lệ (1 nhiệm vụ); caller bổ sung / ghi đè trường cần thử. */
    private static AdminScenarioRequest.AdminScenarioRequestBuilder request(String topic, String title) {
        return AdminScenarioRequest.builder()
                .topicId(topic)
                .jlptLevel(JlptLevel.N5)
                .title(title)
                .description("Mô tả tình huống")
                .userRole("Khách hàng")
                .aiRole("Nhân viên")
                .tasks(List.of(new AdminScenarioRequest.TaskItem("Nhiệm vụ 1")));
    }

    private static List<Long> ids(com.jp.elearningjp.shared.response.PageResponse<AdminScenarioResponse> page) {
        return page.getItems().stream().map(AdminScenarioResponse::getId).toList();
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }
}
