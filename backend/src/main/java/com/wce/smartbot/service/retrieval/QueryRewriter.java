package com.wce.smartbot.service.retrieval;

import com.wce.smartbot.dto.ChatRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Context-aware query rewriter for WCE SmartBot.
 *
 * <h3>Responsibilities</h3>
 * <ol>
 *   <li><b>Follow-up &amp; Clarification Resolution</b>: Resolves pronoun follow-ups,
 *       short multi-turn topic chains, and clarification replies using prior user
 *       and assistant turns cleanly.</li>
 *   <li><b>Safe Acronym &amp; Synonym Expansion</b>: Expands WCE-specific acronyms
 *       (ATKT, TFWS, CAP, DSE, CDC, NIRF, etc.) without misinterpreting English
 *       pronouns like lowercase {@code "it"} as Information Technology.</li>
 *   <li><b>Word-Boundary Typo Correction &amp; Marathi Mapping</b>: Normalizes common
 *       misspellings and Marathi transliterations.</li>
 * </ol>
 */
@Component
public class QueryRewriter {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriter.class);

    private static final Set<String> FOLLOWUP_SIGNALS = Set.of(
            "what about", "how about", "and fees", "and the fees", "its fees",
            "their fees", "same for", "that too", "what else", "anything else",
            "tell me more", "explain more", "more details", "and hostel",
            "and placement", "and admission", "for that", "for this", "in that"
    );

    private static final Pattern PRONOUN_PATTERN = Pattern.compile(
            "\\b(it|its|they|their|that department|this department|same|same branch|that branch|this branch)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern IT_DEPT_CONTEXT_PATTERN = Pattern.compile(
            "\\b(?:it\\s+(?:department|dept|branch|engineering|engg|fees?|faculty|hod|cutoff|cut-off|intake|placements?|syllabus|labs?)|"
            + "(?:department|dept|branch|b\\.?tech|m\\.?tech|fees?|faculty|hod|cutoff|cut-off|intake|placements?|syllabus|in|for|of)\\s+it)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern AI_DEPT_CONTEXT_PATTERN = Pattern.compile(
            "\\b(?:ai\\s+(?:department|dept|branch|ml|and\\s+ml|engineering|fees?|faculty|hod|cutoff|intake|syllabus)|"
            + "(?:department|dept|branch|b\\.?tech|m\\.?tech|in|for|of)\\s+ai)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CS_DEPT_CONTEXT_PATTERN = Pattern.compile(
            "\\b(?:cs\\s+(?:department|dept|branch|engineering|fees?|faculty|hod|cutoff|intake|placements?|syllabus)|"
            + "(?:department|dept|branch|b\\.?tech|m\\.?tech|in|for|of)\\s+cs)\\b",
            Pattern.CASE_INSENSITIVE);

    // Acronyms safe to expand case-insensitively (unambiguous institutional terms)
    private static final Map<String, String> ACRONYM_MAP = Map.ofEntries(
            Map.entry("cse",      "computer engineering"),
            Map.entry("comps",    "computer engineering"),
            Map.entry("mech",     "mechanical engineering"),
            Map.entry("civil",    "civil engineering"),
            Map.entry("elec",     "electrical engineering"),
            Map.entry("entc",     "electronics engineering"),
            Map.entry("etc",      "electronics engineering"),
            Map.entry("aiml",     "artificial intelligence machine learning"),
            Map.entry("dse",      "direct second year lateral entry"),
            Map.entry("atkt",     "backlog allowed to keep term"),
            Map.entry("tpo",      "training placement officer"),
            Map.entry("cdc",      "career development cell placement"),
            Map.entry("tfws",     "tuition fee waiver scheme"),
            Map.entry("cap",      "centralized admission process dte maharashtra"),
            Map.entry("ise",      "in-semester evaluation"),
            Map.entry("mse",      "mid-semester examination"),
            Map.entry("ese",      "end-semester examination"),
            Map.entry("fra",      "fees regulating authority"),
            Map.entry("dte",      "directorate of technical education maharashtra"),
            Map.entry("nirf",     "national institutional ranking framework"),
            Map.entry("naac",     "national assessment accreditation council"),
            Map.entry("nba",      "national board of accreditation"),
            Map.entry("ugc",      "university grants commission"),
            Map.entry("mhtcet",   "maharashtra health technical common entrance test"),
            Map.entry("jee",      "joint entrance examination"),
            Map.entry("gate",     "graduate aptitude test engineering"),
            Map.entry("cgpa",     "cumulative grade point average"),
            Map.entry("sgpa",     "semester grade point average"),
            Map.entry("coe",      "controller of examinations"),
            Map.entry("hod",      "head of department"),
            Map.entry("btech",    "bachelor of technology"),
            Map.entry("mtech",    "master of technology"),
            Map.entry("bdes",     "bachelor of design"),
            Map.entry("suk",      "shivaji university kolhapur"),
            Map.entry("ebc",      "economically backward class scholarship"),
            Map.entry("mahadbt",  "mahadbt direct benefit transfer scholarship"),
            Map.entry("principal","director")
    );

    private static final Map<String, String> TYPO_MAP = Map.ofEntries(
            Map.entry("walcand",     "walchand"),
            Map.entry("walchnad",    "walchand"),
            Map.entry("walcahnd",    "walchand"),
            Map.entry("sangali",     "sangli"),
            Map.entry("sangly",      "sangli"),
            Map.entry("mechanicle",  "mechanical"),
            Map.entry("electonics",  "electronics"),
            Map.entry("electroncis", "electronics"),
            Map.entry("informtion",  "information"),
            Map.entry("technolgy",   "technology"),
            Map.entry("engneering",  "engineering"),
            Map.entry("enginering",  "engineering"),
            Map.entry("enginerring", "engineering"),
            Map.entry("admision",    "admission"),
            Map.entry("admissions",  "admission"),
            Map.entry("scolarship",  "scholarship"),
            Map.entry("scholership", "scholarship"),
            Map.entry("scholrship",  "scholarship"),
            Map.entry("placment",    "placement"),
            Map.entry("placmant",    "placement"),
            Map.entry("placements",  "placement"),
            Map.entry("hostle",      "hostel"),
            Map.entry("faculity",    "faculty"),
            Map.entry("faculti",     "faculty"),
            Map.entry("departmnet",  "department"),
            Map.entry("deparment",   "department"),
            Map.entry("cutoff",      "cut-off"),
            Map.entry("cutoffs",     "cut-off"),
            Map.entry("cuttoff",     "cut-off"),
            Map.entry("syllbus",     "syllabus"),
            Map.entry("sylabbus",    "syllabus"),
            Map.entry("attendence",  "attendance"),
            Map.entry("attandance",  "attendance"),
            Map.entry("certificte",  "certificate"),
            Map.entry("certifcate",  "certificate"),
            Map.entry("semister",    "semester"),
            Map.entry("btexh",       "b.tech")
    );

    private static final Map<String, String> MARATHI_MAP = Map.ofEntries(
            Map.entry("shikshan shulk",   "tuition fees admission fees"),
            Map.entry("shulk",            "fees charges"),
            Map.entry("shikshan",         "education tuition"),
            Map.entry("vasuli",           "fee payment collection"),
            Map.entry("pravesh",          "admission"),
            Map.entry("pravesh prakriya", "admission process"),
            Map.entry("pravesh niyam",    "admission rules"),
            Map.entry("vasatigrha",       "hostel"),
            Map.entry("vasati",           "hostel accommodation"),
            Map.entry("khanpan",          "mess food"),
            Map.entry("vibhag",           "department"),
            Map.entry("pariksha",         "examination"),
            Map.entry("pariksha ank",     "marks grade"),
            Map.entry("pariksha niyam",   "examination rules regulation"),
            Map.entry("shikshak",         "faculty teacher"),
            Map.entry("shikshana",        "education"),
            Map.entry("vidyarthi",        "student"),
            Map.entry("mahavidyalay",     "college"),
            Map.entry("abhiyantiki",      "engineering"),
            Map.entry("prasakhan",        "placement"),
            Map.entry("naukri",           "job placement career"),
            Map.entry("snatar",           "degree"),
            Map.entry("manapatra",        "mark sheet result"),
            Map.entry("gunavatta",        "grade rank"),
            Map.entry("nikal",            "result"),
            Map.entry("sandesh",          "contact information"),
            Map.entry("patya",            "address location"),
            Map.entry("vidyapith",        "university"),
            Map.entry("sarvochch",        "topper rank highest"),
            Map.entry("shishyavrutti",    "scholarship")
    );

    private static final int FOLLOWUP_LOOKBACK_USER_TURNS = 3;

    /* ─── Public API ─────────────────────────────────────────────────────── */

    public String rewrite(String question, List<ChatRequest.ConversationTurn> history) {
        if (question == null || question.isBlank()) return question;

        String corrected = correctTypos(question);
        String translated = applyMarathiMap(corrected);
        String resolved = resolveFollowUp(translated, history);
        String expanded = expandAcronyms(resolved);

        if (!expanded.equals(question)) {
            log.debug("Query rewritten: [{}] -> [{}]", question, expanded);
        }
        return expanded;
    }

    public AmbiguitySignal detectAmbiguity(String question) {
        return detectAmbiguity(question, List.of());
    }

    /**
     * Detects when a standalone question (or rewritten query without prior context)
     * lacks crucial disambiguating details (branch/year/category) for fee, cutoff,
     * scholarship, or HoD queries.
     */
    public AmbiguitySignal detectAmbiguity(String question, List<ChatRequest.ConversationTurn> history) {
        if (question == null || question.isBlank()) {
            return AmbiguitySignal.none();
        }
        if (history != null && !history.isEmpty()) {
            // If conversation history already exists, allow follow-up resolution & retrieval
            return AmbiguitySignal.none();
        }

        String lower = question.toLowerCase().trim();
        int wordCount = lower.split("\\s+").length;
        if (wordCount > 7) {
            return AmbiguitySignal.none();
        }
        // Location/directory questions ("Where can I find the fee structure?") should retrieve directly
        if (lower.startsWith("where ") || lower.contains("link") || lower.contains("website") || lower.contains("portal")) {
            return AmbiguitySignal.none();
        }

        boolean asksFees        = containsAny(lower, "fee", "fees", "tuition", "shulk", "शुल्क");
        boolean asksAdmission   = containsAny(lower, "cutoff", "cut-off")
                                  || (containsAny(lower, "admission", "pravesh") && wordCount <= 5 && !lower.contains("process") && !lower.contains("how"));
        boolean asksScholarship = containsAny(lower, "scholarship", "scholarships", "tfws", "ebc", "freeship", "shishyavrutti");
        boolean asksHod         = lower.matches(".*\\bhod\\b.*") || lower.contains("head of department");

        boolean hasBranch = containsAny(lower, "cse", "ce", "it", "mech", "mechanical",
                "civil", "electrical", "elec", "entc", "electronics", "aiml",
                "computer", "information technology", "mba", "b.des", "bdes", "b.tech", "m.tech", "phd", "diploma", "hostel");
        boolean hasYear   = lower.matches(".*\\b20[12]\\d\\b.*")
                            || lower.matches(".*\\b(first|second|third|fourth|final)\\s+year\\b.*")
                            || lower.matches(".*\\b(fy|sy|ty|ly|dse)\\b.*");
        boolean hasCategory = lower.matches(".*\\b(general|obc|sc|st|ews|vjnt|open|aided|unaided|category)\\b.*");

        if (asksFees && !hasBranch && !hasYear) {
            return AmbiguitySignal.of(
                    "Could you please clarify which branch or programme (e.g., CSE, IT, Mechanical, M.Tech, MBA) "
                    + "and academic year (e.g., 2026-27) you are asking about? Fee structures vary by programme, aided/unaided status, and year.");
        }
        if (asksAdmission && !hasBranch && !hasCategory) {
            return AmbiguitySignal.of(
                    "To give you accurate admission information, could you please specify the branch/programme "
                    + "(e.g., CSE, IT, Mechanical, M.Tech) and your admission category (e.g., Open, OBC, SC, ST, EWS)?");
        }
        if (asksScholarship && !hasCategory) {
            return AmbiguitySignal.of(
                    "Scholarship eligibility and benefits depend on your category and programme. "
                    + "Could you please share your category (e.g., Open/EBC, OBC, SC/ST, EWS) and programme (B.Tech / M.Tech / MBA)?");
        }
        if (asksHod && !hasBranch) {
            return AmbiguitySignal.of(
                    "Which department's Head of Department (HoD) are you asking about (e.g., Computer Engineering, IT, Mechanical, Civil, Electrical, Electronics, or AI & ML)?");
        }

        return AmbiguitySignal.none();
    }

    public record AmbiguitySignal(boolean isAmbiguous, String clarificationPrompt) {
        public static AmbiguitySignal none() { return new AmbiguitySignal(false, null); }
        public static AmbiguitySignal of(String prompt) { return new AmbiguitySignal(true, prompt); }
    }

    /* ─── Internals ──────────────────────────────────────────────────────── */

    private boolean containsAny(String lower, String... terms) {
        for (String t : terms) {
            if (lower.contains(t)) return true;
        }
        return false;
    }

    private String correctTypos(String text) {
        String updated = text;
        for (Map.Entry<String, String> e : TYPO_MAP.entrySet()) {
            updated = updated.replaceAll("(?i)\\b" + Pattern.quote(e.getKey()) + "\\b", e.getValue());
        }
        return updated;
    }

    private String applyMarathiMap(String text) {
        String lower = text.toLowerCase();
        StringBuilder sb = new StringBuilder(text);
        for (Map.Entry<String, String> e : MARATHI_MAP.entrySet()) {
            if (lower.contains(e.getKey())) {
                sb.append(" ").append(e.getValue());
            }
        }
        return sb.toString().trim();
    }

    private String resolveFollowUp(String question, List<ChatRequest.ConversationTurn> history) {
        if (history == null || history.isEmpty()) return question;

        String lower = question.toLowerCase();
        boolean isFollowUp = FOLLOWUP_SIGNALS.stream().anyMatch(lower::contains);
        boolean hasPronouns = PRONOUN_PATTERN.matcher(lower).find();
        boolean isShort = question.trim().split("\\s+").length <= 5;
        boolean answeredClarification = wasLastAssistantClarification(history);

        if (!isFollowUp && !hasPronouns && !isShort && !answeredClarification) {
            return question;
        }

        List<String> recentUserTurns = new ArrayList<>();
        for (ChatRequest.ConversationTurn turn : history) {
            if (turn != null && "user".equalsIgnoreCase(turn.role())
                    && turn.content() != null && !turn.content().isBlank()) {
                recentUserTurns.add(turn.content().trim());
            }
        }
        if (recentUserTurns.isEmpty()) return question;

        // Collect entity context from up to the last FOLLOWUP_LOOKBACK_USER_TURNS user turns
        // (fixing the previous <=3 word cutoff that dropped short anchor topics like "Fees?" or "CSE dept")
        LinkedHashSet<String> contextTokens = new LinkedHashSet<>();
        int checked = 0;
        for (int idx = recentUserTurns.size() - 1; idx >= 0 && checked < FOLLOWUP_LOOKBACK_USER_TURNS; idx--) {
            String prev = recentUserTurns.get(idx);
            checked++;
            for (String tok : extractEntityTokens(prev)) {
                contextTokens.add(tok);
            }
            if (contextTokens.size() >= 6) break;
        }

        if (contextTokens.isEmpty()) return question;

        // Only prepend tokens not already present in the current question
        Set<String> currentTokens = new HashSet<>(Arrays.asList(lower.split("[^a-z0-9]+")));
        StringBuilder prefix = new StringBuilder();
        for (String tok : contextTokens) {
            if (!currentTokens.contains(tok)) {
                if (prefix.length() > 0) prefix.append(" ");
                prefix.append(tok);
            }
        }
        return prefix.isEmpty() ? question : prefix + " " + question;
    }

    private boolean wasLastAssistantClarification(List<ChatRequest.ConversationTurn> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatRequest.ConversationTurn turn = history.get(i);
            if (turn != null && "assistant".equalsIgnoreCase(turn.role()) && turn.content() != null) {
                String lower = turn.content().toLowerCase();
                return lower.contains("clarify") || lower.contains("specify") || lower.contains("please share");
            }
        }
        return false;
    }

    private List<String> extractEntityTokens(String question) {
        Set<String> skip = Set.of(
                "what", "which", "who", "how", "when", "where", "why", "is", "are",
                "was", "were", "does", "did", "can", "about", "tell", "me", "the",
                "a", "an", "of", "at", "in", "on", "for", "and", "or", "give", "show",
                "it", "its", "they", "their", "this", "that", "more", "details", "please"
        );
        List<String> tokens = new ArrayList<>();
        for (String token : question.toLowerCase().split("[^a-z0-9]+")) {
            if (token.length() >= 2 && !skip.contains(token)) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    private String expandAcronyms(String query) {
        if (query == null || query.isBlank()) return query;
        String lowerQuery = query.toLowerCase();
        StringBuilder expansions = new StringBuilder();
        Set<String> added = new HashSet<>();

        // Context-safe expansion for ambiguous short acronyms: IT, AI, CS
        if (containsUppercaseWord(query, "IT") || query.contains("I.T.") || IT_DEPT_CONTEXT_PATTERN.matcher(query).find()) {
            appendIfMissing(lowerQuery, expansions, added, "information technology");
        }
        if (containsUppercaseWord(query, "AI") || AI_DEPT_CONTEXT_PATTERN.matcher(query).find()) {
            appendIfMissing(lowerQuery, expansions, added, "artificial intelligence");
        }
        if (containsUppercaseWord(query, "CS") || CS_DEPT_CONTEXT_PATTERN.matcher(query).find()) {
            appendIfMissing(lowerQuery, expansions, added, "computer engineering");
        }

        for (String token : lowerQuery.split("[^a-z0-9]+")) {
            String exp = ACRONYM_MAP.get(token);
            if (exp != null) {
                appendIfMissing(lowerQuery, expansions, added, exp);
            }
        }
        return expansions.length() > 0 ? query + expansions : query;
    }

    private boolean containsUppercaseWord(String text, String target) {
        Matcher m = Pattern.compile("\\b" + Pattern.quote(target) + "\\b").matcher(text);
        return m.find();
    }

    private void appendIfMissing(String lowerQuery, StringBuilder expansions, Set<String> added, String phrase) {
        if (!lowerQuery.contains(phrase) && added.add(phrase)) {
            expansions.append(" ").append(phrase);
        }
    }
}
