package com.jp.elearningjp.service.dictionary;

import com.jp.elearningjp.dto.response.dictionary.VocabularySummaryResponse;
import com.jp.elearningjp.entity.content.Vocabulary;
import com.jp.elearningjp.entity.content.WritingCharacter;
import com.jp.elearningjp.mapper.dictionary.DictionaryMapper;
import com.jp.elearningjp.repository.content.GrammarPointRepository;
import com.jp.elearningjp.repository.content.VocabularyCharacterRepository;
import com.jp.elearningjp.repository.content.VocabularyRepository;
import com.jp.elearningjp.repository.content.WritingCharacterRepository;
import com.jp.elearningjp.service.dictionary.impl.DictionaryServiceImpl;
import com.jp.elearningjp.service.speaking.TranslationService;
import com.jp.elearningjp.shared.enums.CharacterType;
import com.jp.elearningjp.shared.enums.JlptLevel;
import com.jp.elearningjp.shared.util.JapaneseReadingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;

import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DictionaryQuickLookupTest {

    @Mock private VocabularyRepository vocabularyRepository;
    @Mock private WritingCharacterRepository writingCharacterRepository;
    @Mock private VocabularyCharacterRepository vocabularyCharacterRepository;
    @Mock private GrammarPointRepository grammarPointRepository;
    @Mock private DictionaryMapper dictionaryMapper;
    @Mock private DictionaryCacheService dictionaryCache;
    @Mock private TranslationService translationService;

    private DictionaryServiceImpl dictionaryService;

    @BeforeEach
    void setUp() {
        JapaneseReadingService realReadingService = new JapaneseReadingService();
        dictionaryService = new DictionaryServiceImpl(
                vocabularyRepository,
                writingCharacterRepository,
                vocabularyCharacterRepository,
                grammarPointRepository,
                dictionaryMapper,
                dictionaryCache,
                realReadingService,
                translationService
        );

        lenient().when(dictionaryCache.getOrLoad(any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    Supplier<?> loader = inv.getArgument(3);
                    return loader.get();
                });
    }

    @Test
    void quickLookup_stripsPunctuationAndFindsExactMatch() {
        Vocabulary vocab = Vocabulary.builder().word("こんな").hiragana("こんな").meaningVi("như thế này").build();
        vocab.setId(10L);
        VocabularySummaryResponse summary = VocabularySummaryResponse.builder()
                .id(10L).word("こんな").hiragana("こんな").meaningVi("như thế này").build();

        when(vocabularyRepository.findExactMatches("こんな")).thenReturn(List.of(vocab));
        when(dictionaryMapper.toVocabSummaryList(List.of(vocab))).thenReturn(List.of(summary));

        List<VocabularySummaryResponse> result = dictionaryService.quickLookup("「こんな」");

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getWord()).isEqualTo("こんな");
        verify(vocabularyRepository).findExactMatches("こんな");
    }

    @Test
    void quickLookup_lemmatizesConjugatedVerbViaKuromoji() {
        Vocabulary baseVocab = Vocabulary.builder().word("食べる").hiragana("たべる").meaningVi("ăn").build();
        baseVocab.setId(20L);
        VocabularySummaryResponse summary = VocabularySummaryResponse.builder()
                .id(20L).word("食べる").hiragana("たべる").meaningVi("ăn").build();

        when(vocabularyRepository.findExactMatches("食べて")).thenReturn(List.of());
        when(vocabularyRepository.findExactMatches("食べる")).thenReturn(List.of(baseVocab));
        when(dictionaryMapper.toVocabSummaryList(List.of(baseVocab))).thenReturn(List.of(summary));

        List<VocabularySummaryResponse> result = dictionaryService.quickLookup("食べて");

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getWord()).isEqualTo("食べる");
    }

    @Test
    void quickLookup_prioritizesSingleKanjiBeforeFuzzyCompoundSearch() {
        when(vocabularyRepository.findExactMatches("爪")).thenReturn(List.of());

        WritingCharacter kanji = WritingCharacter.builder()
                .character("爪")
                .charType(CharacterType.KANJI)
                .kunyomi(List.of("つめ"))
                .hanViet("TRẢO")
                .meaningVi("móng tay, vuốt")
                .jlptLevel(JlptLevel.N2)
                .active(true)
                .build();
        when(writingCharacterRepository.findByCharacterInAndDeletedFalse(List.of("爪")))
                .thenReturn(List.of(kanji));

        List<VocabularySummaryResponse> result = dictionaryService.quickLookup("爪");

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getId()).isNull();
        assertThat(result.get(0).getWord()).isEqualTo("爪");
        assertThat(result.get(0).getHiragana()).isEqualTo("つめ");
        assertThat(result.get(0).getPartOfSpeech()).isEqualTo("Chữ Hán");
        verify(vocabularyRepository, never()).searchWithFilter(any(), any(), any());
    }

    @Test
    void quickLookup_fallsBackToAutoTranslateWhenNotInDictionary() {
        when(vocabularyRepository.findExactMatches("面内")).thenReturn(List.of());
        when(vocabularyRepository.searchWithFilter(any(), isNull(), any())).thenReturn(Page.empty());
        when(translationService.translateAutoJaToVi("面内")).thenReturn("Trong khu vực");

        List<VocabularySummaryResponse> result = dictionaryService.quickLookup("面内");

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getId()).isNull();
        assertThat(result.get(0).getWord()).isEqualTo("面内");
        assertThat(result.get(0).getMeaningVi()).isEqualTo("Trong khu vực");
        assertThat(result.get(0).getPartOfSpeech()).isEqualTo("AUTO_TRANSLATE");
    }

    @Test
    void quickLookup_rejectsOverlongTextWithoutQueryingDb() {
        String longSentence = "日本には昔から夜に爪を切ってはいけないという言い伝えがあります。".repeat(2);

        List<VocabularySummaryResponse> result = dictionaryService.quickLookup(longSentence);

        assertThat(result).isEmpty();
        verifyNoInteractions(vocabularyRepository, writingCharacterRepository);
    }
}
