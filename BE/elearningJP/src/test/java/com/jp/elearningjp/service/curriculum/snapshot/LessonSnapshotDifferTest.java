package com.jp.elearningjp.service.curriculum.snapshot;

import com.jp.elearningjp.dto.response.curriculum.CourseChangesResponse.Status;
import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse;
import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse.FieldChange;
import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse.ItemDiff;
import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse.SectionDiff;
import com.jp.elearningjp.dto.response.curriculum.LessonDetailResponse;
import com.jp.elearningjp.dto.response.curriculum.LessonKanjiItemResponse;
import com.jp.elearningjp.dto.response.curriculum.LessonSectionResponse;
import com.jp.elearningjp.dto.response.curriculum.LessonVocabularyExampleResponse;
import com.jp.elearningjp.dto.response.curriculum.LessonVocabularyItemResponse;
import com.jp.elearningjp.shared.enums.LessonSectionType;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

/** So bản gửi duyệt với bản học viên lúc gửi: mục thêm / bỏ / sửa (kèm trường cũ → mới), đổi thứ tự, quiz. */
class LessonSnapshotDifferTest {

    LessonSnapshotDiffer differ = new LessonSnapshotDiffer(Jackson2ObjectMapperBuilder.json().build());

    private static LessonKanjiItemResponse kanji(long id, String ch, String meaning, long version) {
        return LessonKanjiItemResponse.builder().id(id).character(ch).meaningVi(meaning).version(version).build();
    }

    private static LessonSectionResponse kanjiSection(long id, String title, LessonKanjiItemResponse... items) {
        return LessonSectionResponse.builder().id(id).title(title).sectionType(LessonSectionType.KANJI)
                .kanjiItems(List.of(items)).build();
    }

    private static LessonSnapshot lesson(String title, LessonSectionResponse... sections) {
        return LessonSnapshot.builder()
                .detail(LessonDetailResponse.builder().title(title).build())
                .sections(new ArrayList<>(List.of(sections)))
                .build();
    }

    private static QuizSnapshot.Question question(long id, String text, String correctOption, long version) {
        return QuizSnapshot.Question.builder().id(id).version(version).questionText(text)
                .options(List.of(
                        QuizSnapshot.Option.builder().id(id * 10).optionText("A").correct("A".equals(correctOption)).build(),
                        QuizSnapshot.Option.builder().id(id * 10 + 1).optionText("B").correct("B".equals(correctOption)).build()))
                .build();
    }

    @Test
    void noChange_ignoresVersionAndOrderIndex() {
        LessonSnapshot base = lesson("Bài 1", kanjiSection(5, "Chữ Hán", kanji(1, "日", "ngày", 1)));
        LessonSnapshot submitted = lesson("Bài 1", kanjiSection(5, "Chữ Hán", kanji(1, "日", "ngày", 9)));

        LessonContentChangesResponse r = differ.diff(submitted, base);

        assertThat(r.isHasChanges()).isFalse();
        assertThat(r.isNewLesson()).isFalse();
        assertThat(r.getSections()).isEmpty();
        assertThat(r.getQuiz()).isNull();
    }

    @Test
    void items_added_removed_modified_withOldNewValues() {
        LessonSnapshot base = lesson("Bài 1", kanjiSection(5, "Chữ Hán",
                kanji(1, "日", "ngày", 1), kanji(2, "人", "người", 1), kanji(3, "本", "sách", 1)));
        LessonSnapshot submitted = lesson("Bài 1", kanjiSection(5, "Chữ Hán",
                kanji(1, "日", "Mặt Trời; ngày", 2), kanji(3, "本", "sách", 1), kanji(4, "学", "học", 0)));

        LessonContentChangesResponse r = differ.diff(submitted, base);

        assertThat(r.isHasChanges()).isTrue();
        SectionDiff section = r.getSections().get(0);
        assertThat(section.getStatus()).isEqualTo(Status.MODIFIED);
        assertThat(section.isReordered()).isFalse();
        // 本 không đổi → không có trong danh sách
        assertThat(section.getItems()).extracting(ItemDiff::getId, ItemDiff::getStatus, ItemDiff::getLabel)
                .containsExactly(
                        tuple(1L, Status.MODIFIED, "日 — Mặt Trời; ngày"),
                        tuple(4L, Status.ADDED, "学 — học"),
                        tuple(2L, Status.REMOVED, "人 — người"));
        assertThat(section.getItems().get(0).getFields())
                .extracting(FieldChange::getField, FieldChange::getOldValue, FieldChange::getNewValue, FieldChange::isStructural)
                .containsExactly(tuple("meaningVi", "ngày", "Mặt Trời; ngày", false));
    }

    @Test
    void reorderOnly_flagsSection_withoutItemDiffs() {
        LessonSnapshot base = lesson("Bài 1", kanjiSection(5, "Chữ Hán", kanji(1, "日", "ngày", 1), kanji(2, "人", "người", 1)));
        LessonSnapshot submitted = lesson("Bài 1", kanjiSection(5, "Chữ Hán", kanji(2, "人", "người", 1), kanji(1, "日", "ngày", 1)));

        SectionDiff section = differ.diff(submitted, base).getSections().get(0);

        assertThat(section.isReordered()).isTrue();
        assertThat(section.getItems()).isEmpty();
    }

    @Test
    void vocabulary_customFieldAndExamples_reported_displayFieldsIgnored() {
        LessonVocabularyItemResponse before = LessonVocabularyItemResponse.builder().id(1L).word("私").meaningVi("tôi")
                .displayMeaning("tôi")
                .examples(List.of(LessonVocabularyExampleResponse.builder().id(9L).exampleJp("私は学生です").exampleVi("Tôi là sinh viên").build()))
                .build();
        LessonVocabularyItemResponse after = LessonVocabularyItemResponse.builder().id(1L).word("私").meaningVi("tôi")
                .customMeaning("tôi (trang trọng)").displayMeaning("tôi (trang trọng)")
                .examples(List.of(LessonVocabularyExampleResponse.builder().id(9L).exampleJp("私は先生です").exampleVi("Tôi là giáo viên").build()))
                .build();
        LessonSectionResponse s1 = LessonSectionResponse.builder().id(6L).title("Từ vựng")
                .sectionType(LessonSectionType.VOCABULARY).vocabularyItems(List.of(before)).build();
        LessonSectionResponse s2 = LessonSectionResponse.builder().id(6L).title("Từ vựng")
                .sectionType(LessonSectionType.VOCABULARY).vocabularyItems(List.of(after)).build();

        ItemDiff item = differ.diff(lesson("Bài 1", s2), lesson("Bài 1", s1)).getSections().get(0).getItems().get(0);

        assertThat(item.getLabel()).isEqualTo("私 — tôi (trang trọng)");
        assertThat(item.getFields())
                .extracting(FieldChange::getField, FieldChange::getOldValue, FieldChange::getNewValue)
                .containsExactly(
                        tuple("customMeaning", null, "tôi (trang trọng)"),
                        tuple("examples", "私は学生です — Tôi là sinh viên", "私は先生です — Tôi là giáo viên"));
    }

    @Test
    void sectionAdded_and_removed_listAllItems() {
        LessonSnapshot base = lesson("Bài 1", kanjiSection(5, "Chữ Hán cũ", kanji(1, "日", "ngày", 1)));
        LessonSnapshot submitted = lesson("Bài 1", kanjiSection(7, "Chữ Hán mới", kanji(2, "人", "người", 0)));

        List<SectionDiff> sections = differ.diff(submitted, base).getSections();

        assertThat(sections).extracting(SectionDiff::getSectionId, SectionDiff::getStatus)
                .containsExactly(tuple(7L, Status.ADDED), tuple(5L, Status.REMOVED));
        assertThat(sections.get(0).getItems()).extracting(ItemDiff::getStatus).containsExactly(Status.ADDED);
        assertThat(sections.get(1).getItems()).extracting(ItemDiff::getStatus, ItemDiff::getLabel)
                .containsExactly(tuple(Status.REMOVED, "日 — ngày"));
    }

    @Test
    void lessonTitle_and_sectionTitle_changes() {
        LessonSnapshot base = lesson("Bài 1", kanjiSection(5, "Chữ Hán", kanji(1, "日", "ngày", 1)));
        LessonSnapshot submitted = lesson("Bài 1: Chào hỏi", kanjiSection(5, "Chữ Hán cơ bản", kanji(1, "日", "ngày", 1)));

        LessonContentChangesResponse r = differ.diff(submitted, base);

        assertThat(r.getLessonFields()).extracting(FieldChange::getField, FieldChange::getOldValue, FieldChange::getNewValue)
                .containsExactly(tuple("title", "Bài 1", "Bài 1: Chào hỏi"));
        assertThat(r.getSections().get(0).getFields()).extracting(FieldChange::getField, FieldChange::getNewValue)
                .containsExactly(tuple("title", "Chữ Hán cơ bản"));
    }

    @Test
    void quiz_questionAndOptions_andPassingScore() {
        LessonSnapshot base = lesson("Bài 1");
        base.setQuiz(QuizSnapshot.builder().quizId(1L).title("Quiz").passingScorePercent(80)
                .questions(List.of(question(1, "日 đọc là?", "A", 1), question(2, "人 đọc là?", "A", 1))).build());
        LessonSnapshot submitted = lesson("Bài 1");
        submitted.setQuiz(QuizSnapshot.builder().quizId(1L).title("Quiz").passingScorePercent(70)
                .questions(List.of(question(1, "日 đọc là?", "B", 2), question(2, "人 đọc là?", "A", 1))).build());

        LessonContentChangesResponse.QuizDiff quiz = differ.diff(submitted, base).getQuiz();

        assertThat(quiz.getStatus()).isEqualTo(Status.MODIFIED);
        assertThat(quiz.getFields()).extracting(FieldChange::getField, FieldChange::getOldValue, FieldChange::getNewValue)
                .containsExactly(tuple("passingScorePercent", "80", "70"));
        assertThat(quiz.getQuestions()).extracting(ItemDiff::getId, ItemDiff::getStatus).containsExactly(tuple(1L, Status.MODIFIED));
        assertThat(quiz.getQuestions().get(0).getFields())
                .extracting(FieldChange::getField, FieldChange::getOldValue, FieldChange::getNewValue)
                .containsExactly(tuple("options", "A ✓; B", "A; B ✓"));
    }

    @Test
    void speaking_matchedByScenarioId_idIsScenarioId() {
        LessonSnapshot base = lesson("Bài 1");
        base.setSpeaking(List.of(
                com.jp.elearningjp.dto.response.curriculum.LessonSpeakingResponse.builder().id(1L).scenarioId(100L).title("Chào hỏi").minTurns(3).build(),
                com.jp.elearningjp.dto.response.curriculum.LessonSpeakingResponse.builder().id(2L).scenarioId(200L).title("Mua sắm").build()));
        LessonSnapshot submitted = lesson("Bài 1");
        submitted.setSpeaking(List.of(
                com.jp.elearningjp.dto.response.curriculum.LessonSpeakingResponse.builder().id(1L).scenarioId(100L).title("Chào hỏi").minTurns(5).build()));

        List<ItemDiff> speaking = differ.diff(submitted, base).getSpeaking();

        assertThat(speaking).extracting(ItemDiff::getId, ItemDiff::getStatus, ItemDiff::getLabel)
                .containsExactly(tuple(100L, Status.MODIFIED, "Chào hỏi"), tuple(200L, Status.REMOVED, "Mua sắm"));
        assertThat(speaking.get(0).getFields()).extracting(FieldChange::getField, FieldChange::getOldValue, FieldChange::getNewValue)
                .containsExactly(tuple("minTurns", "3", "5"));
    }

    @Test
    void newLesson_everythingAdded() {
        LessonSnapshot submitted = lesson("Bài mới", kanjiSection(5, "Chữ Hán", kanji(1, "日", "ngày", 0)));
        submitted.setQuiz(QuizSnapshot.builder().questions(List.of(question(1, "日 đọc là?", "A", 0))).build());

        LessonContentChangesResponse r = differ.diff(submitted, null);

        assertThat(r.isNewLesson()).isTrue();
        assertThat(r.isHasChanges()).isTrue();
        assertThat(r.getLessonFields()).isEmpty();
        assertThat(r.getSections()).extracting(SectionDiff::getStatus).containsExactly(Status.ADDED);
        assertThat(r.getQuiz().getStatus()).isEqualTo(Status.ADDED);
        assertThat(r.getQuiz().getQuestions()).extracting(ItemDiff::getStatus).containsExactly(Status.ADDED);
    }
}
