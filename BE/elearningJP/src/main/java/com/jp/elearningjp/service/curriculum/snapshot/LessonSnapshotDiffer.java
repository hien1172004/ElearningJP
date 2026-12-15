package com.jp.elearningjp.service.curriculum.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jp.elearningjp.dto.response.curriculum.CourseChangesResponse.Status;
import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse;
import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse.FieldChange;
import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse.ItemDiff;
import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse.QuizDiff;
import com.jp.elearningjp.dto.response.curriculum.LessonContentChangesResponse.SectionDiff;
import com.jp.elearningjp.dto.response.curriculum.LessonSectionResponse;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * So 2 bản chụp của cùng một bài theo id ổn định (bài / section / mục / câu quiz đều xóa mềm): mục nào thêm / bỏ /
 * sửa và sửa trường gì. Hàm thuần — không đọc DB.
 */
@Component
@RequiredArgsConstructor
@FieldDefaults(level = AccessLevel.PRIVATE, makeFinal = true)
public class LessonSnapshotDiffer {

    /**
     * Trường không so: kỹ thuật (id, version, thứ tự — đổi thứ tự báo riêng), khóa liên kết (đổi mục từ điển thì
     * từ / nghĩa đổi theo), trường display* (suy ra từ custom* + từ điển, so thì báo trùng), dữ liệu theo người học.
     */
    private static final Set<String> IGNORED_FIELDS = Set.of(
            "id", "version", "orderIndex", "lessonId", "quizId", "vocabId", "characterId", "grammarId", "scenarioId",
            "displayHiragana", "displayRomaji", "displayAudioUrl", "displayMeaning", "displayStructure",
            "activeSessionId", "userTurnsCount", "completed");

    /** Trường dùng làm nhãn chính / nghĩa khi tóm tắt một mục hoặc một phần tử trong danh sách. */
    private static final List<String> LABEL_KEYS =
            List.of("character", "word", "title", "questionText", "optionText", "exampleJp");
    private static final List<String> MEANING_KEYS = List.of("displayMeaning", "meaningVi", "exampleVi");

    ObjectMapper objectMapper;

    /**
     * @param submitted bản giáo viên gửi
     * @param base      bản học viên đang học lúc gửi; null = bài chưa từng được duyệt
     */
    public LessonContentChangesResponse diff(LessonSnapshot submitted, LessonSnapshot base) {
        boolean newLesson = base == null;
        LessonSnapshot before = newLesson ? LessonSnapshot.builder().build() : base;

        List<FieldChange> lessonFields = new ArrayList<>();
        if (!newLesson && submitted.getDetail() != null && before.getDetail() != null) {
            fieldChange("title", text(before.getDetail().getTitle()), text(submitted.getDetail().getTitle()))
                    .ifPresent(lessonFields::add);
        }

        List<SectionDiff> sections = diffSections(submitted.getSections(), before.getSections());
        QuizDiff quiz = diffQuiz(submitted.getQuiz(), before.getQuiz());
        ItemsResult speaking = diffItems(submitted.getSpeaking(), before.getSpeaking(), "scenarioId");

        return LessonContentChangesResponse.builder()
                .newLesson(newLesson)
                .lessonFields(lessonFields)
                .sections(sections)
                .quiz(quiz)
                .speaking(speaking.items)
                .hasChanges(newLesson || !lessonFields.isEmpty() || !sections.isEmpty() || quiz != null
                        || !speaking.items.isEmpty() || speaking.reordered)
                .build();
    }

    // =========================================================
    // SECTION / QUIZ
    // =========================================================

    private List<SectionDiff> diffSections(List<LessonSectionResponse> now, List<LessonSectionResponse> before) {
        Map<Long, LessonSectionResponse> beforeById = new LinkedHashMap<>();
        for (LessonSectionResponse s : nullSafe(before)) {
            beforeById.put(s.getId(), s);
        }
        List<SectionDiff> result = new ArrayList<>();
        Set<Long> nowIds = new LinkedHashSet<>();
        for (LessonSectionResponse s : nullSafe(now)) {
            nowIds.add(s.getId());
            LessonSectionResponse old = beforeById.get(s.getId());
            if (old == null) {
                result.add(section(s, Status.ADDED, List.of(), diffItems(items(s), List.of(), "id")));
                continue;
            }
            List<FieldChange> fields = new ArrayList<>();
            fieldChange("title", text(old.getTitle()), text(s.getTitle())).ifPresent(fields::add);
            ItemsResult items = diffItems(items(s), items(old), "id");
            if (!fields.isEmpty() || !items.items.isEmpty() || items.reordered) {
                result.add(section(s, Status.MODIFIED, fields, items));
            }
        }
        for (LessonSectionResponse old : beforeById.values()) {
            if (!nowIds.contains(old.getId())) {
                result.add(section(old, Status.REMOVED, List.of(), diffItems(List.of(), items(old), "id")));
            }
        }
        return result;
    }

    private static SectionDiff section(LessonSectionResponse s, Status status, List<FieldChange> fields, ItemsResult items) {
        return SectionDiff.builder()
                .sectionId(s.getId())
                .sectionType(s.getSectionType())
                .title(s.getTitle())
                .status(status)
                .fields(new ArrayList<>(fields))
                .items(items.items)
                .reordered(items.reordered)
                .build();
    }

    private QuizDiff diffQuiz(QuizSnapshot now, QuizSnapshot before) {
        if (now == null && before == null) {
            return null;
        }
        if (before == null) {
            return QuizDiff.builder().status(Status.ADDED)
                    .questions(diffItems(now.getQuestions(), List.of(), "id").items).build();
        }
        if (now == null) {
            return QuizDiff.builder().status(Status.REMOVED)
                    .questions(diffItems(List.of(), before.getQuestions(), "id").items).build();
        }
        ObjectNode nowInfo = (ObjectNode) objectMapper.valueToTree(now);
        ObjectNode beforeInfo = (ObjectNode) objectMapper.valueToTree(before);
        nowInfo.remove("questions");
        beforeInfo.remove("questions");
        List<FieldChange> fields = fieldChanges(beforeInfo, nowInfo);
        ItemsResult questions = diffItems(now.getQuestions(), before.getQuestions(), "id");
        if (fields.isEmpty() && questions.items.isEmpty() && !questions.reordered) {
            return null;
        }
        return QuizDiff.builder().status(Status.MODIFIED).fields(fields)
                .questions(questions.items).reordered(questions.reordered).build();
    }

    // =========================================================
    // MỤC
    // =========================================================

    private record ItemsResult(List<ItemDiff> items, boolean reordered) {
    }

    /** So 2 danh sách theo trường khóa {@code key}: thêm / bỏ / sửa (kèm trường đổi) và đổi thứ tự. */
    private ItemsResult diffItems(List<?> now, List<?> before, String key) {
        Map<String, JsonNode> beforeByKey = byKey(before, key);
        Map<String, JsonNode> nowByKey = byKey(now, key);
        List<ItemDiff> items = new ArrayList<>();
        for (Map.Entry<String, JsonNode> e : nowByKey.entrySet()) {
            JsonNode node = e.getValue();
            JsonNode old = beforeByKey.get(e.getKey());
            if (old == null) {
                items.add(item(node, key, Status.ADDED, List.of()));
            } else {
                List<FieldChange> fields = fieldChanges(old, node);
                if (!fields.isEmpty()) {
                    items.add(item(node, key, Status.MODIFIED, fields));
                }
            }
        }
        for (Map.Entry<String, JsonNode> e : beforeByKey.entrySet()) {
            if (!nowByKey.containsKey(e.getKey())) {
                items.add(item(e.getValue(), key, Status.REMOVED, List.of()));
            }
        }
        boolean reordered = !sameRelativeOrder(new ArrayList<>(nowByKey.keySet()), new ArrayList<>(beforeByKey.keySet()));
        return new ItemsResult(items, reordered);
    }

    /** {@code id} của mục = giá trị trường khóa so sánh (luyện nói: scenarioId) để FE khớp với bản gửi. */
    private static ItemDiff item(JsonNode node, String key, Status status, List<FieldChange> fields) {
        JsonNode id = node.get(key);
        return ItemDiff.builder()
                .id(id != null && id.canConvertToLong() ? id.asLong() : null)
                .status(status)
                .label(label(node))
                .fields(new ArrayList<>(fields))
                .build();
    }

    /** Chỉ xét phần tử có ở cả 2 bản — thêm / bỏ một phần tử không làm các phần tử sau bị coi là đổi thứ tự. */
    private static boolean sameRelativeOrder(List<String> now, List<String> before) {
        List<String> a = now.stream().filter(before::contains).toList();
        List<String> b = before.stream().filter(now::contains).toList();
        return a.equals(b);
    }

    private Map<String, JsonNode> byKey(List<?> items, String key) {
        Map<String, JsonNode> result = new LinkedHashMap<>();
        for (Object item : nullSafe(items)) {
            JsonNode node = objectMapper.valueToTree(item);
            JsonNode k = node.get(key);
            if (k != null && !k.isNull()) {
                result.putIfAbsent(k.asText(), node);
            }
        }
        return result;
    }

    // =========================================================
    // TRƯỜNG
    // =========================================================

    /** Các trường khác nhau giữa 2 object (bỏ {@link #IGNORED_FIELDS}, cả trong object / danh sách lồng nhau). */
    private List<FieldChange> fieldChanges(JsonNode before, JsonNode now) {
        Set<String> names = new LinkedHashSet<>();
        now.fieldNames().forEachRemaining(names::add);
        before.fieldNames().forEachRemaining(names::add);
        List<FieldChange> result = new ArrayList<>();
        for (String name : names) {
            if (IGNORED_FIELDS.contains(name)) {
                continue;
            }
            JsonNode a = stripped(before.get(name));
            JsonNode b = stripped(now.get(name));
            if (isEmpty(a) && isEmpty(b) || Objects.equals(a, b)) {
                continue;
            }
            String oldText = render(a);
            String newText = render(b);
            boolean structural = (!isEmpty(a) && oldText == null) || (!isEmpty(b) && newText == null);
            result.add(FieldChange.builder()
                    .field(name)
                    .oldValue(structural ? null : oldText)
                    .newValue(structural ? null : newText)
                    .structural(structural)
                    .build());
        }
        return result;
    }

    private static java.util.Optional<FieldChange> fieldChange(String field, String oldValue, String newValue) {
        if (Objects.equals(oldValue, newValue)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(FieldChange.builder().field(field).oldValue(oldValue).newValue(newValue).build());
    }

    private static JsonNode stripped(JsonNode node) {
        if (node == null) {
            return null;
        }
        JsonNode copy = node.deepCopy();
        strip(copy);
        return copy;
    }

    private static void strip(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            obj.remove(IGNORED_FIELDS);
            obj.elements().forEachRemaining(LessonSnapshotDiffer::strip);
        } else if (node instanceof ArrayNode arr) {
            arr.forEach(LessonSnapshotDiffer::strip);
        }
    }

    private static boolean isEmpty(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode()
                || (node.isTextual() && node.asText().isBlank())
                || (node.isContainerNode() && node.isEmpty());
    }

    /**
     * Giá trị dạng chữ để hiển thị cũ → mới; null khi rỗng hoặc không biểu diễn được (object, danh sách object không
     * có nhãn).
     */
    private static String render(JsonNode node) {
        if (isEmpty(node)) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean() ? "Có" : "Không";
        }
        if (node.isValueNode()) {
            return node.asText();
        }
        if (node.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode element : node) {
                String part = element.isValueNode() ? element.asText() : label(element);
                if (part == null) {
                    return null;
                }
                if (element.path("correct").asBoolean(false)) {
                    part += " ✓";
                }
                parts.add(part);
            }
            return String.join("; ", parts);
        }
        return null;
    }

    /** "日 — Mặt Trời", "私 — tôi", câu hỏi quiz, tên kịch bản; null nếu không có trường nhãn. */
    static String label(JsonNode node) {
        String main = firstText(node, LABEL_KEYS);
        if (main == null) {
            return null;
        }
        String meaning = firstText(node, MEANING_KEYS);
        return meaning == null ? main : main + " — " + meaning;
    }

    private static String firstText(JsonNode node, List<String> keys) {
        for (String key : keys) {
            JsonNode value = node.get(key);
            if (value != null && value.isValueNode() && !value.asText().isBlank()) {
                return value.asText();
            }
        }
        return null;
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static List<?> items(LessonSectionResponse s) {
        if (s.getSectionType() == null) {
            return List.of();
        }
        List<?> list = switch (s.getSectionType()) {
            case KANJI -> s.getKanjiItems();
            case VOCABULARY -> s.getVocabularyItems();
            case GRAMMAR -> s.getGrammarItems();
        };
        return list != null ? list : List.of();
    }

    private static <T> List<T> nullSafe(List<T> list) {
        return list != null ? list : List.of();
    }
}
