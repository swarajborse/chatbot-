package com.wce.smartbot.service.validation;

import com.wce.smartbot.service.retrieval.MetadataFilter;
import com.wce.smartbot.service.retrieval.ReciprocalRankFusion;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class AbstentionEngineTest {

    private AbstentionEngine engine;

    @BeforeEach
    void setUp() {
        engine = new AbstentionEngine();
    }

    private static TextSegment segWithYear(String text, String ay) {
        Metadata meta = new Metadata();
        if (ay != null) meta.put("academicYear", ay);
        return TextSegment.from(text, meta);
    }

    private static ReciprocalRankFusion.RankedResult ranked(TextSegment seg, double rrf, double dense) {
        return new ReciprocalRankFusion.RankedResult(seg, rrf, dense);
    }

    @Test
    @DisplayName("Empty fused results trigger immediate abstention")
    void checkSufficiency_emptyResults() {
        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                Optional.empty(), Optional.empty(), Optional.empty());

        AbstentionEngine.SufficiencyResult result = engine.checkSufficiency(
                "What is the IT placement package for 2026?", signals, List.of());

        assertThat(result.isSufficient()).isFalse();
        assertThat(result.abstentionResponse()).contains("Career Development Cell");
    }

    @Test
    @DisplayName("Weak evidence below threshold triggers abstention")
    void checkSufficiency_weakEvidence() {
        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                Optional.empty(), Optional.empty(), Optional.empty());

        TextSegment seg = segWithYear("random irrelevant text", "General");
        List<ReciprocalRankFusion.RankedResult> weakResults = List.of(
                ranked(seg, 0.010, 0.28) // dense 0.28 < 0.38, rrf 0.010 < 0.016
        );

        AbstentionEngine.SufficiencyResult result = engine.checkSufficiency(
                "What is the foreign exchange student policy?", signals, weakResults);

        assertThat(result.isSufficient()).isFalse();
        assertThat(result.abstentionResponse()).contains("could not be found on the official WCE website");
    }

    @Test
    @DisplayName("Grading system query with stemmed match in evidence is not falsely refused")
    void checkSufficiency_gradingStemPasses() {
        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                Optional.empty(), Optional.empty(), Optional.of("Examination"));

        TextSegment seg = segWithYear("B.Tech relative grade point and CGPA calculation scheme", "General");
        List<ReciprocalRankFusion.RankedResult> results = List.of(
                ranked(seg, 0.030, 0.52)
        );

        AbstentionEngine.SufficiencyResult result = engine.checkSufficiency(
                "What is the grading system followed at WCE for B.Tech?", signals, results);

        assertThat(result.isSufficient()).isTrue();
    }

    @Test
    @DisplayName("Valid 2026-27 academic year present in retrieved docs passes sufficiency check")
    void checkSufficiency_current2026YearAllowedWhenGrounded() {
        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                Optional.of("2026-27"), Optional.empty(), Optional.of("Fees"));

        TextSegment seg = segWithYear("Fee Structure (AIDED) FY B TECH 2026-27 approved by FRA", "2026-27");
        List<ReciprocalRankFusion.RankedResult> results = List.of(
                ranked(seg, 0.035, 0.72)
        );

        AbstentionEngine.SufficiencyResult result = engine.checkSufficiency(
                "What is the FY BTech fee structure for 2026-27?", signals, results);

        assertThat(result.isSufficient()).isTrue();
    }

    @Test
    @DisplayName("Strong evidence passes sufficiency check")
    void checkSufficiency_strongEvidence() {
        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                Optional.of("2024-25"), Optional.of("CE"), Optional.of("Fees"));

        TextSegment seg = segWithYear("Computer Engineering first year fee is ₹85,000", "2024-25");
        List<ReciprocalRankFusion.RankedResult> strongResults = List.of(
                ranked(seg, 0.045, 0.88)
        );

        AbstentionEngine.SufficiencyResult result = engine.checkSufficiency(
                "What is the CE fee for 2024-25?", signals, strongResults);

        assertThat(result.isSufficient()).isTrue();
        assertThat(result.abstentionResponse()).isNull();
    }

    @Test
    @DisplayName("Placement refusal guides to CDC / TPO")
    void refusal_placementTailored() {
        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                Optional.empty(), Optional.empty(), Optional.empty());
        String msg = engine.buildTailoredRefusal("highest package for cse", signals);
        assertThat(msg).contains("Career Development Cell");
    }

    @Test
    @DisplayName("Fee refusal guides to Student Section / Accounts")
    void refusal_feesTailored() {
        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                Optional.empty(), Optional.empty(), Optional.of("Fees"));
        String msg = engine.buildTailoredRefusal("what is the fee for mba", signals);
        assertThat(msg).contains("Fees Regulating Authority");
    }

    @Test
    @DisplayName("Contradiction detected when retrieved sources span multiple academic years")
    void detectContradictions_multiYear() {
        TextSegment s1 = segWithYear("Old fee schedule 2022-23", "2022-23");
        TextSegment s2 = segWithYear("New fee schedule 2024-25", "2024-25");

        List<ReciprocalRankFusion.RankedResult> results = List.of(
                ranked(s1, 0.03, 0.8),
                ranked(s2, 0.03, 0.8)
        );

        Optional<String> alert = engine.detectContradictions(results);
        assertThat(alert).isPresent();
        assertThat(alert.get()).contains("multiple academic years");
        assertThat(alert.get()).contains("2022-23");
        assertThat(alert.get()).contains("2024-25");
    }

    @Test
    @DisplayName("No contradiction when all documents share the same year or General")
    void detectContradictions_singleYear() {
        TextSegment s1 = segWithYear("Doc 1", "2024-25");
        TextSegment s2 = segWithYear("General document", "General");

        List<ReciprocalRankFusion.RankedResult> results = List.of(
                ranked(s1, 0.03, 0.8),
                ranked(s2, 0.03, 0.8)
        );

        Optional<String> alert = engine.detectContradictions(results);
        assertThat(alert).isEmpty();
    }
}

