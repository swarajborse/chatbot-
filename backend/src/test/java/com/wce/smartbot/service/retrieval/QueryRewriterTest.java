package com.wce.smartbot.service.retrieval;

import com.wce.smartbot.dto.ChatRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class QueryRewriterTest {

    private QueryRewriter rewriter;

    @BeforeEach
    void setUp() {
        rewriter = new QueryRewriter();
    }

    // ── Typo correction ──────────────────────────────────────────────────────

    @Test
    @DisplayName("Typo 'sangali' corrected to 'sangli'")
    void typoCorrection_sangali() {
        String result = rewriter.rewrite("sangali fees", List.of());
        assertThat(result.toLowerCase()).contains("sangli");
        assertThat(result.toLowerCase()).doesNotContain("sangali");
    }

    @Test
    @DisplayName("Typo 'walcand' corrected to 'walchand'")
    void typoCorrection_walcand() {
        String result = rewriter.rewrite("walcand college hostel", List.of());
        assertThat(result.toLowerCase()).contains("walchand");
        assertThat(result.toLowerCase()).doesNotContain("walcand college");
    }

    @Test
    @DisplayName("Typo 'placment' corrected to 'placement'")
    void typoCorrection_placment() {
        String result = rewriter.rewrite("cse placment 2024", List.of());
        assertThat(result.toLowerCase()).contains("placement");
    }

    // ── Marathi mapping ──────────────────────────────────────────────────────

    @Test
    @DisplayName("Marathi 'shikshan shulk' appends English fee terms")
    void marathi_shikshanShulk() {
        String result = rewriter.rewrite("shikshan shulk kiti aahe", List.of());
        assertThat(result.toLowerCase()).contains("tuition fees");
        assertThat(result.toLowerCase()).contains("admission fees");
    }

    @Test
    @DisplayName("Marathi 'vasatigrha' maps to hostel")
    void marathi_vasatigrha() {
        String result = rewriter.rewrite("vasatigrha rules", List.of());
        assertThat(result.toLowerCase()).contains("hostel");
    }

    @Test
    @DisplayName("Marathi 'pariksha' maps to examination")
    void marathi_pariksha() {
        String result = rewriter.rewrite("pariksha schedule", List.of());
        assertThat(result.toLowerCase()).contains("examination");
    }

    // ── Acronym expansion ────────────────────────────────────────────────────

    @Test
    @DisplayName("ATKT expanded to backlog term")
    void acronym_atkt() {
        String result = rewriter.rewrite("ATKT rules for BE", List.of());
        assertThat(result.toLowerCase()).contains("backlog");
        assertThat(result.toLowerCase()).contains("atkt"); // original preserved
    }

    @Test
    @DisplayName("TFWS expanded to tuition fee waiver scheme")
    void acronym_tfws() {
        String result = rewriter.rewrite("TFWS seats available?", List.of());
        assertThat(result.toLowerCase()).contains("tuition fee waiver");
    }

    @Test
    @DisplayName("CSE expanded to computer engineering")
    void acronym_cse() {
        String result = rewriter.rewrite("CSE department faculty", List.of());
        assertThat(result.toLowerCase()).contains("computer engineering");
    }

    @Test
    @DisplayName("CGPA expanded to cumulative grade point average")
    void acronym_cgpa() {
        String result = rewriter.rewrite("minimum CGPA for placement?", List.of());
        assertThat(result.toLowerCase()).contains("cumulative grade point average");
    }

    @Test
    @DisplayName("DSE expanded to direct second year lateral entry")
    void acronym_dse() {
        String result = rewriter.rewrite("DSE admission process", List.of());
        assertThat(result.toLowerCase()).contains("direct second year");
        assertThat(result.toLowerCase()).contains("lateral entry");
    }

    // ── Follow-up resolution ─────────────────────────────────────────────────

    @Test
    @DisplayName("Follow-up 'What about fees?' with prior CE question includes entity")
    void followUp_feesWithCeContext() {
        List<ChatRequest.ConversationTurn> history = List.of(
                new ChatRequest.ConversationTurn("user", "Tell me about CE department admission process")
        );
        String result = rewriter.rewrite("What about fees?", history);
        // Should prepend entity context from previous question
        assertThat(result.toLowerCase()).contains("fee");
        // Entity words like "department" or "admission" or "ce" should appear
        assertThat(result.toLowerCase()).satisfiesAnyOf(
                r -> assertThat(r).contains("department"),
                r -> assertThat(r).contains("admission"),
                r -> assertThat(r).contains("ce")
        );
    }

    @Test
    @DisplayName("'it' pronoun in follow-up resolved from prior question")
    void followUp_pronounIt() {
        List<ChatRequest.ConversationTurn> history = List.of(
                new ChatRequest.ConversationTurn("user", "Tell me about mechanical engineering placement")
        );
        String result = rewriter.rewrite("What is its fee structure?", history);
        assertThat(result.toLowerCase()).contains("mechanical");
    }

    @Test
    @DisplayName("No follow-up signals: standalone question unchanged (except expansions)")
    void noFollowUp_standaloneQuery() {
        String result = rewriter.rewrite(
                "What is the annual fee for CE B.Tech first year 2024-25?",
                List.of()
        );
        // Should NOT inject spurious context
        assertThat(result.toLowerCase()).contains("annual fee");
        assertThat(result.toLowerCase()).contains("ce");
        assertThat(result.toLowerCase()).contains("b.tech");
    }

    @Test
    @DisplayName("Empty history: follow-up signal but no prior context — query returned as-is (+ expansions)")
    void followUp_noHistory() {
        String result = rewriter.rewrite("What about hostel?", List.of());
        assertThat(result.toLowerCase()).contains("hostel");
        // No crash expected
    }

    // ── Mixed Marathi-English ────────────────────────────────────────────────

    @Test
    @DisplayName("Mixed query 'CSE shikshan shulk' expands both acronym and Marathi term")
    void mixed_marathiAndAcronym() {
        String result = rewriter.rewrite("CSE shikshan shulk 2024-25", List.of());
        assertThat(result.toLowerCase()).contains("computer engineering");  // CSE expanded
        assertThat(result.toLowerCase()).contains("tuition fees");          // Marathi expanded
    }

    // ── Ambiguity detection ──────────────────────────────────────────────────

    @Test
    @DisplayName("Ambiguous fee query without branch or year triggers clarification")
    void ambiguity_feesWithoutDetails() {
        QueryRewriter.AmbiguitySignal signal = rewriter.detectAmbiguity("What are the fees?");
        assertThat(signal.isAmbiguous()).isTrue();
        assertThat(signal.clarificationPrompt()).contains("clarify which branch");
    }

    @Test
    @DisplayName("Specific fee query with branch and year is not flagged ambiguous")
    void ambiguity_feesWithBranchAndYear() {
        QueryRewriter.AmbiguitySignal signal = rewriter.detectAmbiguity("What are the CSE first year fees for 2024?");
        assertThat(signal.isAmbiguous()).isFalse();
    }

    @Test
    @DisplayName("Ambiguous admission query without branch or category triggers clarification")
    void ambiguity_admissionWithoutDetails() {
        QueryRewriter.AmbiguitySignal signal = rewriter.detectAmbiguity("What is the cutoff for admission?");
        assertThat(signal.isAmbiguous()).isTrue();
        assertThat(signal.clarificationPrompt()).contains("specify the branch");
    }

    // ── Edge cases ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("Lowercase pronoun 'it' is NOT expanded to 'information technology'")
    void acronym_lowercaseItPronounNotExpanded() {
        String result = rewriter.rewrite("Is it an autonomous institute?", List.of());
        assertThat(result.toLowerCase()).doesNotContain("information technology");
    }

    @Test
    @DisplayName("Uppercase 'IT' IS expanded to 'information technology'")
    void acronym_uppercaseItExpanded() {
        String result = rewriter.rewrite("What are the IT department fees?", List.of());
        assertThat(result.toLowerCase()).contains("information technology");
    }

    @Test
    @DisplayName("Clarification reply merges topic from earlier short user turn")
    void followUp_clarificationReply() {
        List<ChatRequest.ConversationTurn> history = List.of(
                new ChatRequest.ConversationTurn("user", "Fees?"),
                new ChatRequest.ConversationTurn("assistant", "Could you please clarify which branch and academic year?")
        );
        String result = rewriter.rewrite("CSE 2026-27", history);
        assertThat(result.toLowerCase()).contains("fees");
        assertThat(result.toLowerCase()).contains("computer engineering");
        assertThat(result).contains("2026-27");
    }

    @Test
    @DisplayName("Null query handled gracefully")
    void edgeCase_nullQuery() {
        String result = rewriter.rewrite(null, List.of());
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("Blank query handled gracefully")
    void edgeCase_blankQuery() {
        String result = rewriter.rewrite("   ", List.of());
        assertThat(result).isBlank();
    }
}

