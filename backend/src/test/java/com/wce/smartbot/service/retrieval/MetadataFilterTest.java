package com.wce.smartbot.service.retrieval;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.output.structured.Description;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MetadataFilterTest {

    private MetadataFilter filter;

    @BeforeEach
    void setUp() {
        filter = new MetadataFilter();
    }

    // ── Signal extraction ────────────────────────────────────────────────────

    @Test
    @DisplayName("Detects academic year 2024-25 in query")
    void signals_academicYear() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("2024-25 IT fees");
        assertThat(signals.academicYear()).isPresent();
        assertThat(signals.academicYear().get()).isEqualTo("2024-25");
    }

    @Test
    @DisplayName("Detects department IT in query")
    void signals_departmentIT() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("what is the IT department fee?");
        assertThat(signals.department()).isPresent();
        assertThat(signals.department().get()).isEqualTo("IT");
    }

    @Test
    @DisplayName("Detects department CE via alias 'cse'")
    void signals_departmentCSE() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("cse placement statistics");
        assertThat(signals.department()).isPresent();
        assertThat(signals.department().get()).isEqualTo("CE");
    }

    @Test
    @DisplayName("Detects department Mechanical via full name")
    void signals_departmentMechanical() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("mechanical engineering labs");
        assertThat(signals.department()).isPresent();
        assertThat(signals.department().get()).isEqualTo("Mechanical");
    }

    @Test
    @DisplayName("Detects category Fees in query")
    void signals_categoryFees() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("what are the tuition fees?");
        assertThat(signals.category()).isPresent();
        assertThat(signals.category().get()).isEqualTo("Fees");
    }

    @Test
    @DisplayName("Detects ATKT as Examination category")
    void signals_categoryAtkt() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("ATKT rules for second year");
        assertThat(signals.category()).isPresent();
        assertThat(signals.category().get()).isEqualTo("Examination");
    }

    @Test
    @DisplayName("Detects academic year 2023/24 with slash separator")
    void signals_academicYearSlash() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("fee structure 2023/24");
        assertThat(signals.academicYear()).isPresent();
        assertThat(signals.academicYear().get()).isEqualTo("2023-24");
    }

    @Test
    @DisplayName("Detects multiple signals: AY + department")
    void signals_combined() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("2024-25 IT fees");
        assertThat(signals.academicYear()).isPresent();
        assertThat(signals.department()).isPresent();
        assertThat(signals.category()).isPresent();
    }

    @Test
    @DisplayName("Lowercase pronoun 'it' does NOT falsely extract IT department")
    void signals_lowercaseItPronounNotDepartment() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("Is it an autonomous college?");
        assertThat(signals.department()).isEmpty();
    }

    @Test
    @DisplayName("Empty query returns all empty signals")
    void signals_emptyQuery() {
        MetadataFilter.QuerySignals signals = filter.extractSignals("");
        assertThat(signals.academicYear()).isEmpty();
        assertThat(signals.department()).isEmpty();
        assertThat(signals.category()).isEmpty();
    }

    // ── Filtering ────────────────────────────────────────────────────────────

    private static TextSegment seg(String text, String ay, String dept, String cat) {
        dev.langchain4j.data.document.Metadata meta = new dev.langchain4j.data.document.Metadata();
        if (ay   != null) meta.put("academicYear", ay);
        if (dept != null) meta.put("department", dept);
        if (cat  != null) meta.put("category", cat);
        return TextSegment.from(text, meta);
    }

    @Test
    @DisplayName("AY filter: wrong year segments removed, correct year kept")
    void filter_academicYearFilters() {
        List<TextSegment> segments = new ArrayList<>();
        // 7 segments with matching year — above MIN_FILTERED_RESULTS=5
        for (int i = 0; i < 7; i++) {
            segments.add(seg("correct year " + i, "2024-25", "General", "Fees"));
        }
        // 3 segments with wrong year
        for (int i = 0; i < 3; i++) {
            segments.add(seg("wrong year " + i, "2022-23", "General", "Fees"));
        }

        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                java.util.Optional.of("2024-25"),
                java.util.Optional.empty(),
                java.util.Optional.empty()
        );
        List<TextSegment> result = filter.filter(segments, signals);
        assertThat(result).hasSize(7);
        assertThat(result).allMatch(s -> "2024-25".equals(s.metadata().getString("academicYear")));
    }

    @Test
    @DisplayName("AY filter: 'General' segments always pass through")
    void filter_generalSegmentsPassThrough() {
        List<TextSegment> segments = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            segments.add(seg("general segment " + i, "General", "General", "General"));
        }
        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                java.util.Optional.of("2024-25"),
                java.util.Optional.empty(),
                java.util.Optional.empty()
        );
        List<TextSegment> result = filter.filter(segments, signals);
        // All General segments should pass through
        assertThat(result).hasSize(6);
    }

    @Test
    @DisplayName("Fallback: fewer than 5 results after filter → returns unfiltered pool")
    void filter_fallbackWhenTooFewResults() {
        List<TextSegment> segments = new ArrayList<>();
        // Only 2 matching segments — below MIN_FILTERED_RESULTS=5
        segments.add(seg("match 1", "2024-25", "IT", "Fees"));
        segments.add(seg("match 2", "2024-25", "IT", "Fees"));
        // Many non-matching
        for (int i = 0; i < 20; i++) {
            segments.add(seg("other " + i, "2022-23", "CE", "General"));
        }

        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                java.util.Optional.of("2024-25"),
                java.util.Optional.of("IT"),
                java.util.Optional.empty()
        );
        List<TextSegment> result = filter.filter(segments, signals);
        // Should fall back to full 22-segment pool
        assertThat(result).hasSize(22);
    }

    @Test
    @DisplayName("Department filter removes non-matching departments")
    void filter_departmentFilter() {
        List<TextSegment> segments = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            segments.add(seg("IT segment " + i, "General", "IT", "General"));
        }
        for (int i = 0; i < 4; i++) {
            segments.add(seg("CE segment " + i, "General", "CE", "General"));
        }

        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                java.util.Optional.empty(),
                java.util.Optional.of("IT"),
                java.util.Optional.empty()
        );
        List<TextSegment> result = filter.filter(segments, signals);
        assertThat(result).hasSize(6);
        assertThat(result).allMatch(s -> "IT".equals(s.metadata().getString("department")));
    }

    @Test
    @DisplayName("No signals: unfiltered list returned as-is")
    void filter_noSignals() {
        List<TextSegment> segments = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            segments.add(seg("segment " + i, "2024-25", "IT", "Fees"));
        }
        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                java.util.Optional.empty(),
                java.util.Optional.empty(),
                java.util.Optional.empty()
        );
        List<TextSegment> result = filter.filter(segments, signals);
        assertThat(result).hasSize(10);
    }
}

