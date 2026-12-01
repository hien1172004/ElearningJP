package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.notebook.CreateNotebookGroupRequest;
import com.jp.elearningjp.dto.request.notebook.CreateNotebookRequest;
import com.jp.elearningjp.dto.request.notebook.CreateNotebookWordRequest;
import com.jp.elearningjp.dto.request.notebook.UpdateNotebookWordRequest;
import com.jp.elearningjp.dto.response.notebook.NotebookResponse;
import com.jp.elearningjp.dto.response.notebook.NotebookWordResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.notebook.NotebookGroupService;
import com.jp.elearningjp.service.notebook.NotebookService;
import com.jp.elearningjp.service.notebook.NotebookWordService;
import com.jp.elearningjp.shared.enums.NotebookItemType;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario A7 — sổ tay từ vựng: gom nhóm, thêm từ / chữ Hán / ngữ pháp, chia sẻ, nhân bản.
 *
 * <pre>
 * nhóm → sổ tay (xếp vào nhóm, chuyển nhóm, tìm kiếm, xóa nhóm thì sổ tay về "chưa phân nhóm")
 * thẻ: từ vựng / chữ Hán / ngữ pháp, không thêm trùng, bộ đếm theo loại luôn khớp, sửa / xóa / xóa hàng loạt
 * riêng tư mặc định → bật chia sẻ: người khác xem theo mã / khám phá (đủ 20 từ), thích, xem gần đây
 *   → nhân bản: bản sao độc lập, tiến độ ôn của thẻ được reset, người khác không nhân bản trùng
 * </pre>
 *
 * Mọi thao tác chạy với quyền học viên đang đăng nhập. Cần Docker.
 */
class NotebookScenarioTest extends ScenarioTestBase {

    @Autowired NotebookService notebookService;
    @Autowired NotebookGroupService groupService;
    @Autowired NotebookWordService wordService;

    @Test
    @DisplayName("Nhóm và sổ tay: tên nhóm không trùng; xếp, chuyển nhóm; tìm theo từ khóa / cấp độ / nhóm; sổ tay của người khác không thấy; xóa nhóm thì sổ tay về chưa phân nhóm")
    void organizingNotebooksIntoGroups() {
        long owner = createStudent("chu-so-tay");
        long other = createStudent("nguoi-khac");
        loginAs(owner);

        // 1. Nhóm: không trùng tên (kể cả khi thừa khoảng trắng)
        long groupN5 = groupService.createGroup(group("Ôn N5")).getId();
        long groupN4 = groupService.createGroup(group("Ôn N4")).getId();
        assertErrorCode(() -> groupService.createGroup(group("  Ôn N5  ")), ErrorCode.NOTEBOOK_GROUP_NAME_EXISTED);

        // 2. Sổ tay: xếp vào nhóm của mình, nhóm lạ bị từ chối
        long basics = notebookService.createNotebook(notebook("Từ vựng cơ bản", "N5", groupN5)).getId();
        long verbs = notebookService.createNotebook(notebook("Động từ thường gặp", "N5", groupN5)).getId();
        long loose = notebookService.createNotebook(notebook("Sổ tay lẻ", "N4", null)).getId();
        loginAs(other);
        long strangerGroup = groupService.createGroup(group("Nhóm của người khác")).getId();
        loginAs(owner);
        assertErrorCode(() -> notebookService.createNotebook(notebook("Vào nhóm lạ", "N5", strangerGroup)), ErrorCode.NOTEBOOK_GROUP_NOT_FOUND);

        // 3. Danh sách: theo nhóm, chưa phân nhóm, tìm kiếm; số sổ tay của nhóm khớp
        assertThat(ids(notebookService.getMyNotebooksByGroup(groupN5))).containsExactlyInAnyOrder(basics, verbs);
        assertThat(ids(notebookService.getMyUngroupedNotebooks())).containsExactly(loose);
        assertThat(ids(notebookService.searchMyNotebooks("động từ", null, null, PageRequest.of(0, 10)).getContent())).containsExactly(verbs);
        assertThat(ids(notebookService.searchMyNotebooks(null, "n4", null, PageRequest.of(0, 10)).getContent())).containsExactly(loose);
        assertThat(ids(notebookService.searchMyNotebooks(null, null, groupN5, PageRequest.of(0, 10)).getContent())).containsExactlyInAnyOrder(basics, verbs);
        assertThat(groupService.getMyGroups()).filteredOn(g -> g.getId() == groupN5).extracting(g -> g.getNotebookCount()).containsExactly(2);

        // 4. Chuyển nhóm; người khác không thấy và không chuyển được sổ tay của mình
        notebookService.moveToGroup(loose, groupN4);
        assertThat(ids(notebookService.getMyUngroupedNotebooks())).isEmpty();
        notebookService.moveToGroup(loose, null);
        assertThat(ids(notebookService.getMyUngroupedNotebooks())).containsExactly(loose);
        loginAs(other);
        assertThat(ids(notebookService.getMyNotebooks())).isEmpty();
        assertErrorCode(() -> notebookService.getNotebookDetail(basics), ErrorCode.NOTEBOOK_NOT_FOUND);
        assertErrorCode(() -> notebookService.moveToGroup(basics, strangerGroup), ErrorCode.NOTEBOOK_NOT_FOUND);

        // 5. Xóa nhóm: sổ tay trong nhóm không mất, về chưa phân nhóm
        loginAs(owner);
        groupService.deleteGroup(groupN5);
        assertThat(ids(notebookService.getMyUngroupedNotebooks())).containsExactlyInAnyOrder(basics, verbs, loose);
        assertThat(notebookService.getNotebookDetail(basics).getGroupId()).isNull();
        assertErrorCode(() -> groupService.getGroupById(groupN5), ErrorCode.NOTEBOOK_GROUP_NOT_FOUND);
    }

    @Test
    @DisplayName("Thẻ trong sổ tay: từ vựng liên kết từ điển, chữ Hán, ngữ pháp; không thêm trùng; bộ đếm theo loại luôn khớp qua thêm / xóa / xóa hàng loạt; tìm, sửa; người khác không đụng được")
    void addingEditingAndRemovingItems() {
        long owner = createStudent("them-the");
        long other = createStudent("nguoi-khac");
        List<Map<String, Object>> vocab = jdbc.queryForList(
                "SELECT id, word FROM vocabulary WHERE deleted = FALSE ORDER BY id LIMIT 3");
        Map<String, Object> kanji = jdbc.queryForMap("SELECT id, character FROM writing_characters WHERE deleted = FALSE ORDER BY id LIMIT 1");
        Map<String, Object> grammar = jdbc.queryForMap("SELECT id, title FROM grammar_points WHERE deleted = FALSE ORDER BY id LIMIT 1");
        loginAs(owner);
        long notebookId = notebookService.createNotebook(notebook("Sổ tay thử", "N5", null)).getId();

        // 1. Thêm 2 từ vựng, 1 chữ Hán, 1 ngữ pháp → bộ đếm từng loại và tổng khớp
        NotebookWordResponse first = wordService.addWord(notebookId, vocabWord(vocab.get(0)));
        wordService.addWord(notebookId, vocabWord(vocab.get(1)));
        wordService.addWord(notebookId, CreateNotebookWordRequest.builder()
                .itemType(NotebookItemType.KANJI).characterId(((Number) kanji.get("id")).longValue())
                .word(String.valueOf(kanji.get("character"))).meaning("chữ Hán thử").build());
        wordService.addWord(notebookId, CreateNotebookWordRequest.builder()
                .itemType(NotebookItemType.GRAMMAR).grammarId(((Number) grammar.get("id")).longValue())
                .word(String.valueOf(grammar.get("title"))).meaning("ngữ pháp thử").build());
        assertCounts(notebookId, 4, 2, 1, 1);
        assertThat(first.getVocabularyId()).isEqualTo(((Number) vocab.get(0).get("id")).longValue()); // liên kết từ điển
        assertThat(first.getRepetitionCount()).isZero();                                              // thẻ mới: chưa ôn

        // 2. Không thêm trùng cùng một mục
        assertErrorCode(() -> wordService.addWord(notebookId, vocabWord(vocab.get(0))), ErrorCode.NOTEBOOK_ITEM_ALREADY_EXISTS);
        assertCounts(notebookId, 4, 2, 1, 1);

        // 3. Tìm theo loại và từ khóa; sửa nghĩa và ghi chú
        assertThat(wordService.searchWords(notebookId, null, NotebookItemType.VOCAB, PageRequest.of(0, 10)).getTotalElements()).isEqualTo(2);
        assertThat(wordService.searchWords(notebookId, null, NotebookItemType.KANJI, PageRequest.of(0, 10)).getTotalElements()).isEqualTo(1);
        assertThat(wordService.searchWords(notebookId, "chữ hán thử", null, PageRequest.of(0, 10)).getTotalElements()).isEqualTo(1);
        NotebookWordResponse updated = wordService.updateWord(notebookId, first.getId(),
                UpdateNotebookWordRequest.builder().meaning("nghĩa đã sửa").userNote("ghi chú của tôi").build());
        assertThat(updated.getMeaning()).isEqualTo("nghĩa đã sửa");
        assertThat(updated.getUserNote()).isEqualTo("ghi chú của tôi");
        assertThat(wordService.getShuffledWords(notebookId)).hasSize(4);

        // 4. Người khác không thêm / sửa / xóa / đọc thẻ trong sổ tay riêng tư của mình
        loginAs(other);
        assertErrorCode(() -> wordService.addWord(notebookId, vocabWord(vocab.get(2))), ErrorCode.NOTEBOOK_NOT_FOUND);
        assertErrorCode(() -> wordService.deleteWord(notebookId, first.getId()), ErrorCode.NOTEBOOK_NOT_FOUND);
        assertErrorCode(() -> wordService.getWords(notebookId), ErrorCode.NOTEBOOK_FORBIDDEN);

        // 5. Xóa 1 thẻ rồi xóa hàng loạt → bộ đếm vẫn khớp; thêm lại đúng mục đã xóa thì được
        loginAs(owner);
        wordService.deleteWord(notebookId, first.getId());
        assertCounts(notebookId, 3, 1, 1, 1);
        wordService.addWord(notebookId, vocabWord(vocab.get(0)));
        assertCounts(notebookId, 4, 2, 1, 1);
        List<Long> allIds = wordService.getWords(notebookId).stream().map(NotebookWordResponse::getId).toList();
        wordService.batchDeleteWords(notebookId, allIds);
        assertCounts(notebookId, 0, 0, 0, 0);
        assertThat(wordService.getWords(notebookId)).isEmpty();
    }

    @Test
    @DisplayName("Chia sẻ và nhân bản: riêng tư thì người khác không xem; bật chia sẻ → xem theo mã, khám phá (đủ 20 từ), thích, xem gần đây; nhân bản ra bản sao độc lập reset ôn tập; không nhân bản trùng / của chính mình")
    void sharingExploringAndCloningANotebook() {
        long owner = createStudent("tac-gia-so-tay");
        long learner = createStudent("nguoi-hoc");
        List<Map<String, Object>> vocab = jdbc.queryForList(
                "SELECT id, word FROM vocabulary WHERE deleted = FALSE ORDER BY id LIMIT 20");
        assertThat(vocab).as("DB cần có sẵn ít nhất 20 từ vựng (seed JLPT)").hasSize(20);

        loginAs(owner);
        long smallId = notebookService.createNotebook(notebook("Sổ tay nhỏ", "N5", null)).getId();
        wordService.addWord(smallId, vocabWord(vocab.get(0)));
        long bigId = notebookService.createNotebook(notebook("Sổ tay 20 từ", "N5", null)).getId();
        for (Map<String, Object> v : vocab) {
            wordService.addWord(bigId, vocabWord(v));
        }
        jdbc.update("UPDATE notebook_words SET repetition_count = 5, interval_days = 30 WHERE notebook_id = ?", bigId);
        String shareCode = notebookService.getNotebookDetail(bigId).getShareCode();
        assertThat(shareCode).isNotBlank();

        // 1. Riêng tư mặc định: người khác không xem theo mã / không đọc thẻ / không thấy ở khám phá
        loginAs(learner);
        assertErrorCode(() -> notebookService.getNotebookByShareCode(shareCode), ErrorCode.NOTEBOOK_SHARE_CODE_NOT_FOUND);
        assertErrorCode(() -> notebookService.cloneNotebookByShareCode(shareCode, null), ErrorCode.NOTEBOOK_SHARE_CODE_NOT_FOUND);
        assertErrorCode(() -> notebookService.viewPublicNotebookDetail(bigId), ErrorCode.NOTEBOOK_FORBIDDEN);
        assertErrorCode(() -> wordService.getWords(bigId), ErrorCode.NOTEBOOK_FORBIDDEN);
        assertThat(ids(notebookService.exploreNotebooks(null, null, PageRequest.of(0, 100)).getContent())).doesNotContain(bigId);

        // 2. Chủ bật chia sẻ cả hai sổ tay: chỉ sổ tay đủ 20 từ lên khám phá
        loginAs(owner);
        notebookService.togglePublic(bigId, true);
        notebookService.togglePublic(smallId, true);
        loginAs(learner);
        List<Long> explored = ids(notebookService.exploreNotebooks(null, null, PageRequest.of(0, 100)).getContent());
        assertThat(explored).contains(bigId).doesNotContain(smallId);

        // 3. Xem theo mã, xem chi tiết (tăng lượt xem, vào danh sách xem gần đây), thích / bỏ thích (có trong mục yêu thích)
        NotebookResponse byCode = notebookService.getNotebookByShareCode(shareCode);
        assertThat(byCode.getIsOwner()).isFalse();
        assertThat(byCode.getIsImported()).isFalse();
        assertThat(wordService.getWords(bigId)).hasSize(20);
        assertThat(notebookService.viewPublicNotebookDetail(bigId).getViewCount()).isEqualTo(1);
        assertThat(ids(notebookService.getRecentlyViewedNotebooks(PageRequest.of(0, 10)).getContent())).containsExactly(bigId);
        assertThat(notebookService.toggleLikeNotebook(bigId)).isTrue();
        assertThat(ids(notebookService.getFavoriteNotebooks(PageRequest.of(0, 10)).getContent())).containsExactly(bigId);
        assertThat(notebookService.toggleLikeNotebook(bigId)).isFalse();
        assertThat(notebookService.toggleLikeNotebook(bigId)).isTrue();
        assertThat(likeCount(bigId)).isEqualTo(1);

        // 4. Nhân bản: bản sao độc lập (riêng tư, bật ôn tập), đủ 20 thẻ nhưng tiến độ ôn bị reset; gốc tăng lượt tải
        NotebookResponse clone = notebookService.cloneNotebookByShareCode(shareCode, null);
        assertThat(clone.getName()).isEqualTo("Bản sao - Sổ tay 20 từ");
        assertThat(clone.getIsPublic()).isFalse();
        assertThat(clone.getWordCount()).isEqualTo(20);
        assertThat(clone.getSrEnabled()).isTrue();
        assertThat(clone.getShareCode()).isNotEqualTo(shareCode);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notebook_words WHERE notebook_id = ? AND deleted = FALSE "
                + "AND repetition_count = 0 AND interval_days = 0", Integer.class, clone.getId())).isEqualTo(20);
        assertThat(jdbc.queryForObject("SELECT download_count FROM notebooks WHERE id = ?", Integer.class, bigId)).isEqualTo(1);
        assertThat(notebookService.getNotebookByShareCode(shareCode).getIsImported()).isTrue();
        assertErrorCode(() -> notebookService.cloneNotebookByShareCode(shareCode, null), ErrorCode.NOTEBOOK_ALREADY_EXISTS);

        // 5. Bản sao độc lập với bản gốc: xóa thẻ ở bản sao không đổi bản gốc
        List<Long> cloneWordIds = wordService.getWords(clone.getId()).stream().map(NotebookWordResponse::getId).limit(3).toList();
        wordService.batchDeleteWords(clone.getId(), cloneWordIds);
        assertThat(notebookService.getNotebookDetail(clone.getId()).getWordCount()).isEqualTo(17);
        loginAs(owner);
        assertThat(notebookService.getNotebookDetail(bigId).getWordCount()).isEqualTo(20);
        assertErrorCode(() -> notebookService.cloneNotebookByShareCode(shareCode, null), ErrorCode.NOTEBOOK_CANNOT_CLONE_OWN);

        // 6. Chủ tắt chia sẻ: người khác không xem theo mã nữa, nhưng bản sao đã nhân bản vẫn còn
        notebookService.toggleSharing(bigId, false);
        loginAs(learner);
        assertErrorCode(() -> notebookService.getNotebookByShareCode(shareCode), ErrorCode.NOTEBOOK_SHARE_CODE_NOT_FOUND);
        assertThat(notebookService.getNotebookDetail(clone.getId()).getName()).startsWith("Bản sao");
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private static CreateNotebookGroupRequest group(String name) {
        return CreateNotebookGroupRequest.builder().name(name).build();
    }

    private static CreateNotebookRequest notebook(String name, String level, Long groupId) {
        return CreateNotebookRequest.builder().name(name).jlptLevel(level).groupId(groupId).build();
    }

    private static CreateNotebookWordRequest vocabWord(Map<String, Object> vocab) {
        return CreateNotebookWordRequest.builder()
                .itemType(NotebookItemType.VOCAB)
                .vocabularyId(((Number) vocab.get("id")).longValue())
                .word(String.valueOf(vocab.get("word")))
                .meaning("nghĩa của " + vocab.get("word"))
                .build();
    }

    private static List<Long> ids(List<NotebookResponse> notebooks) {
        return notebooks.stream().map(NotebookResponse::getId).toList();
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    // ------------------------------------------------------------------ đọc kết quả

    private void assertCounts(long notebookId, int total, int vocab, int kanji, int grammar) {
        NotebookResponse nb = notebookService.getNotebookDetail(notebookId);
        assertThat(nb.getWordCount()).as("tổng").isEqualTo(total);
        assertThat(nb.getVocabCount()).as("từ vựng").isEqualTo(vocab);
        assertThat(nb.getKanjiCount()).as("chữ Hán").isEqualTo(kanji);
        assertThat(nb.getGrammarCount()).as("ngữ pháp").isEqualTo(grammar);
    }

    private int likeCount(long notebookId) {
        return jdbc.queryForObject("SELECT like_count FROM notebooks WHERE id = ?", Integer.class, notebookId);
    }
}
