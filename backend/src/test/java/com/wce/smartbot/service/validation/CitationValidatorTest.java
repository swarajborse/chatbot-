package com.wce.smartbot.service.validation;

import com.wce.smartbot.dto.SourceInfo;
import com.wce.smartbot.service.retrieval.ReciprocalRankFusion;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CitationValidatorTest {

    private CitationValidator validator;

    @BeforeEach
    void setUp() {
        validator = new CitationValidator();
    }

    private static TextSegment seg(String title, String url, String pageNum, String text) {
        Metadata meta = new Metadata();
        if (title != null) meta.put("title", title);
        if (url != null) meta.put("url", url);
        if (pageNum != null) meta.put("pageNumber", pageNum);
        return TextSegment.from(text, meta);
    }

    private static ReciprocalRankFusion.RankedResult ranked(TextSegment seg) {
        return new ReciprocalRankFusion.RankedResult(seg, 0.03, 0.85);
    }

    @Test
    @DisplayName("Valid cited source index is preserved and source included in output")
    void validate_validCitationKept() {
        TextSegment s1 = seg("Fee Structure", "https://walchandsangli.ac.in/fees", null,
                "The annual tuition fee for Open Category B.Tech is 85000 rupees.");
        List<ReciprocalRankFusion.RankedResult> fused = List.of(ranked(s1));

        String answer = "The tuition fee is 85000 rupees for Open Category students [Source 1].";
        CitationValidator.ValidationResult result = validator.validate(answer, fused);

        assertThat(result.sanitizedAnswer()).contains("[Source 1]");
        assertThat(result.verifiedSources()).hasSize(1);
        assertThat(result.verifiedSources().get(0).url()).isEqualTo("https://walchandsangli.ac.in/fees");
        assertThat(result.invalidCitationsRemoved()).isZero();
    }

    @Test
    @DisplayName("Out-of-bounds citations e.g. [Source 99] are stripped")
    void validate_outOfBoundsStripped() {
        TextSegment s1 = seg("Hostel Rules", "https://walchandsangli.ac.in/hostel", null,
                "Hostel admission is based on merit.");
        List<ReciprocalRankFusion.RankedResult> fused = List.of(ranked(s1));

        String answer = "Hostel admission is strictly merit-based [Source 1]. The canteen is open 24 hours [Source 99].";
        CitationValidator.ValidationResult result = validator.validate(answer, fused);

        assertThat(result.sanitizedAnswer()).contains("[Source 1]");
        assertThat(result.sanitizedAnswer()).doesNotContain("[Source 99]");
        assertThat(result.invalidCitationsRemoved()).isEqualTo(1);
        assertThat(result.verifiedSources()).hasSize(1);
    }

    @Test
    @DisplayName("Ungrounded citation claiming unrelated facts is dropped")
    void validate_ungroundedCitationDropped() {
        TextSegment s1 = seg("CSE Syllabus", "https://walchandsangli.ac.in/cse", null,
                "Data structures algorithms computer architecture discrete mathematics");
        List<ReciprocalRankFusion.RankedResult> fused = List.of(ranked(s1));

        String answer = "The swimming pool is Olympic sized and heated during winter [Source 1].";
        CitationValidator.ValidationResult result = validator.validate(answer, fused);

        // [Source 1] does not talk about swimming pool -> should be dropped
        assertThat(result.sanitizedAnswer()).doesNotContain("[Source 1]");
        assertThat(result.invalidCitationsRemoved()).isEqualTo(1);
    }

    @Test
    @DisplayName("PDF page number from metadata is injected into citation")
    void validate_pdfPageNumberInjected() {
        TextSegment s1 = seg("Academic Rules 2024", "https://walchandsangli.ac.in/rules.pdf", "7",
                "Students with ATKT backlog must clear within four semesters.");
        List<ReciprocalRankFusion.RankedResult> fused = List.of(ranked(s1));

        String answer = "Students with backlog must clear ATKT within four semesters [Source 1].";
        CitationValidator.ValidationResult result = validator.validate(answer, fused);

        assertThat(result.sanitizedAnswer()).contains("[Source 1, Page 7]");
        assertThat(result.verifiedSources().get(0).pageNumber()).isEqualTo(7);
    }

    @Test
    @DisplayName("Refusal responses return empty verified sources list")
    void validate_refusalNoMisleadingSources() {
        TextSegment s1 = seg("Old Data", "https://walchandsangli.ac.in/old", null, "Some old text");
        List<ReciprocalRankFusion.RankedResult> fused = List.of(ranked(s1));

        String refusal = "I couldn't find verified official information about this in the official WCE documents. Please contact WCE directly.";
        CitationValidator.ValidationResult result = validator.validate(refusal, fused);

        assertThat(result.verifiedSources()).isEmpty();
    }

    @Test
    @DisplayName("Empty fused results strips all source tags and returns empty sources")
    void validate_emptyFusedResults() {
        String answer = "Some statement [Source 1].";
        CitationValidator.ValidationResult result = validator.validate(answer, List.of());

        assertThat(result.sanitizedAnswer()).doesNotContain("[Source 1]");
        assertThat(result.verifiedSources()).isEmpty();
    }
}

