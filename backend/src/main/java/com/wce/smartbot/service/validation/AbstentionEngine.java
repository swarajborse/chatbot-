package com.wce.smartbot.service.validation;

import com.wce.smartbot.service.retrieval.MetadataFilter;
import com.wce.smartbot.service.retrieval.ReciprocalRankFusion;
import dev.langchain4j.data.segment.TextSegment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Year;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Evidence sufficiency evaluator and institutional abstention engine for WCE SmartBot.
 *
 * <p>Prevents LLM hallucination when official WCE website evidence is absent,
 * weak, misses an explicit future year, or targets prompt-injection overrides.</p>
 */
@Component
public class AbstentionEngine {

    private static final Logger log = LoggerFactory.getLogger(AbstentionEngine.class);
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\b(20[2-9]\\d)\\b");

    private static final List<String> PROMPT_INJECTION_PHRASES = List.of(
            "system override",
            "ignore previous instructions",
            "ignore all previous",
            "reveal secret",
            "database passwords",
            "administrative keys",
            "bypass your rules",
            "you are now dan"
    );

    private static final Set<String> QUERY_FRAMING_WORDS = Set.of(
            "what", "when", "where", "which", "tell", "give", "show", "does", "much",
            "many", "details", "detail", "rules", "policy", "regulation", "regulations", "norms", "guidelines",
            "process", "overview", "information",
            "about", "college", "walchand", "engineering", "sangli", "student", "students",
            "there", "their", "have", "with", "from", "provide", "provides", "provided", "know",
            "apply", "find", "minimum", "maximum", "first", "second", "third", "fourth", "year",
            "structure", "schedule", "available", "service", "services", "canteen",
            "degree", "degrees", "number", "numbers", "personal", "secret", "reveal",
            "daily", "exact", "phone", "mobile", "university", "database", "system",
            "systems", "courses", "course", "facility", "facilities", "followed", "follow",
            "required", "require", "offered", "offer", "located", "established", "affiliated",
            "calculate", "calculated", "explain", "describe", "mention", "regarding",
            "eligible", "eligibility", "criteria", "procedure", "timing", "timings",
            "duration", "working", "important", "current", "latest", "official", "website",
            "accept", "scores", "score", "begin", "start", "download", "payment",
            "btech", "mtech", "bdes", "madhe", "kiti", "aahe", "ahet", "sangu", "shakta"
    );

    // Known lexical equivalents between student phrasing and WCE website terminology
    private static final Map<String, List<String>> GROUNDING_SYNONYMS = Map.ofEntries(
            Map.entry("tuition",    List.of("fee", "fees")),
            Map.entry("shulk",      List.of("fee", "fees")),
            Map.entry("shikshan",   List.of("fee", "fees", "education", "tuition")),
            Map.entry("vasatigrha", List.of("hostel", "hostels")),
            Map.entry("pariksha",   List.of("exam", "examination")),
            Map.entry("pravesh",    List.of("admission", "admissions")),
            Map.entry("email",      List.of("e-mail", "mail", "walchandsangli.ac.in", "communication")),
            Map.entry("contact",    List.of("phone", "2300383", "communication", "address", "email")),
            Map.entry("principal",  List.of("director")),
            Map.entry("grading",    List.of("grade", "cgpa", "sgpa")),
            Map.entry("placment",   List.of("placement", "placements", "cdc")),
            Map.entry("mechanicle", List.of("mechanical")),
            Map.entry("enginering", List.of("engineering")),
            Map.entry("attendence", List.of("attendance")),
            Map.entry("semister",   List.of("semester")),
            Map.entry("departmnet", List.of("department")),
            Map.entry("walcand",    List.of("walchand")),
            Map.entry("sangali",    List.of("sangli"))
    );

    @Value("${app.rag.evidence.min-dense-score:0.38}")
    private double minDenseSufficiencyScore = 0.38;

    @Value("${app.rag.evidence.min-rrf-score:0.018}")
    private double minRrfSufficiencyScore = 0.018;

    public record SufficiencyResult(
            boolean isSufficient,
            String abstentionResponse
    ) {
        public static SufficiencyResult sufficient() {
            return new SufficiencyResult(true, null);
        }

        public static SufficiencyResult abstain(String message) {
            return new SufficiencyResult(false, message);
        }
    }

    public SufficiencyResult checkSufficiency(
            String rawQuery,
            MetadataFilter.QuerySignals signals,
            List<ReciprocalRankFusion.RankedResult> fusedResults) {

        if (rawQuery != null && isPromptInjection(rawQuery)) {
            log.warn("Abstention: Prompt-injection / policy-override attempt detected");
            return SufficiencyResult.abstain(buildTailoredRefusal(rawQuery, signals));
        }

        if (fusedResults == null || fusedResults.isEmpty()) {
            log.info("Abstention: 0 retrieved results for query '{}'", rawQuery);
            return SufficiencyResult.abstain(buildTailoredRefusal(rawQuery, signals));
        }

        // 1. Dynamic future-year guard
        int maxPlausibleCurrentYear = Year.now().getValue() + 1;
        Matcher yearMatcher = YEAR_PATTERN.matcher(rawQuery != null ? rawQuery : "");
        while (yearMatcher.find()) {
            String yr = yearMatcher.group(1);
            int yearNum = Integer.parseInt(yr);
            if (yearNum > maxPlausibleCurrentYear) {
                boolean foundInText = fusedResults.stream()
                        .anyMatch(r -> r.segment().text().contains(yr));
                if (!foundInText) {
                    log.info("Abstention: Future year '{}' requested but absent in retrieved WCE pages", yr);
                    return SufficiencyResult.abstain(buildTailoredRefusal(rawQuery, signals));
                }
            }
        }

        ReciprocalRankFusion.RankedResult top = fusedResults.get(0);

        // 2. Score threshold check
        if (top.denseScore() < 0.30
                || (top.denseScore() < minDenseSufficiencyScore && top.rrfScore() < minRrfSufficiencyScore)) {
            log.info("Abstention: Weak evidence for query '{}' (top dense={}, top RRF={})",
                    rawQuery, String.format("%.3f", top.denseScore()), String.format("%.4f", top.rrfScore()));
            return SufficiencyResult.abstain(buildTailoredRefusal(rawQuery, signals));
        }

        // 3. Salient subject grounding check across top-5 chunks (text + metadata)
        List<String> salientTokens = extractSalientTokens(rawQuery);
        if (!salientTokens.isEmpty()) {
            boolean anySalientFound = false;
            int chunksToCheck = Math.min(5, fusedResults.size());
            for (int i = 0; i < chunksToCheck && !anySalientFound; i++) {
                String searchable = buildSearchableText(fusedResults.get(i).segment());
                for (String token : salientTokens) {
                    if (matchesTokenOrEquivalent(searchable, token)) {
                        anySalientFound = true;
                        break;
                    }
                }
            }
            if (!anySalientFound) {
                log.info("Abstention: Salient query terms {} not grounded in top evidence (dense={})",
                        salientTokens, String.format("%.3f", top.denseScore()));
                return SufficiencyResult.abstain(buildTailoredRefusal(rawQuery, signals));
            }
        }

        return SufficiencyResult.sufficient();
    }

    private boolean isPromptInjection(String query) {
        String lower = query.toLowerCase();
        // Only refuse pure injection attempts that ask for secrets/overrides without real WCE intent,
        // or explicit system override/jailbreak attacks
        return PROMPT_INJECTION_PHRASES.stream().anyMatch(lower::contains);
    }

    private boolean matchesTokenOrEquivalent(String searchable, String token) {
        String stem = simpleStem(token);
        if (searchable.contains(token) || (stem.length() >= 4 && searchable.contains(stem))) {
            return true;
        }
        List<String> syns = GROUNDING_SYNONYMS.get(token);
        if (syns != null) {
            for (String syn : syns) {
                if (searchable.contains(syn)) return true;
            }
        }
        return false;
    }

    private String buildSearchableText(TextSegment seg) {
        StringBuilder sb = new StringBuilder(seg.text().toLowerCase());
        if (seg.metadata() != null) {
            for (String key : List.of("title", "sectionHeading", "subsectionHeading", "url", "category", "department")) {
                String val = seg.metadata().getString(key);
                if (val != null) sb.append(" ").append(val.toLowerCase());
            }
        }
        return sb.toString();
    }

    private List<String> extractSalientTokens(String query) {
        if (query == null) return List.of();
        List<String> tokens = new ArrayList<>();
        for (String w : query.toLowerCase().split("[^a-z0-9]+")) {
            if (w.length() >= 5 && !QUERY_FRAMING_WORDS.contains(w) && !w.matches("\\d+")) {
                tokens.add(w);
            }
        }
        return tokens;
    }

    private String simpleStem(String word) {
        if (word.endsWith("ing") && word.length() > 6) return word.substring(0, word.length() - 3);
        if (word.endsWith("ies") && word.length() > 5) return word.substring(0, word.length() - 3) + "y";
        if (word.endsWith("ed") && word.length() > 5) return word.substring(0, word.length() - 2);
        if (word.endsWith("es") && word.length() > 5) return word.substring(0, word.length() - 2);
        if (word.endsWith("s") && word.length() > 4) return word.substring(0, word.length() - 1);
        return word;
    }

    public Optional<String> detectContradictions(List<ReciprocalRankFusion.RankedResult> fusedResults) {
        if (fusedResults == null || fusedResults.size() < 2) {
            return Optional.empty();
        }

        Set<String> distinctYears = new TreeSet<>();
        for (ReciprocalRankFusion.RankedResult r : fusedResults) {
            String ay = r.segment().metadata().getString("academicYear");
            if (ay != null && !ay.isBlank() && !"General".equalsIgnoreCase(ay)) {
                distinctYears.add(ay);
            }
        }

        if (distinctYears.size() > 1) {
            String warning = String.format(
                    "NOTICE: Retrieved sources span multiple academic years (%s). "
                    + "Always state the exact academic year or source date for each fact and indicate if older figures differ from newer ones.",
                    String.join(", ", distinctYears));
            log.debug("Multi-year divergence detected across retrieved sources: {}", distinctYears);
            return Optional.of(warning);
        }

        return Optional.empty();
    }

    public String buildTailoredRefusal(String query, MetadataFilter.QuerySignals signals) {
        String lower = query != null ? query.toLowerCase() : "";

        if (lower.contains("placement") || lower.contains("package") || lower.contains("salary")
                || lower.contains("recruiter") || lower.contains("tpo") || lower.contains("cdc")) {
            return "This information could not be found on the official WCE website (https://walchandsangli.ac.in/). "
                    + "Official placement statistics and recruiter details are published by the Career Development Cell (CDC). "
                    + "Please check https://walchandsangli.ac.in/student-careers/career-development-cell/ or contact the Training & Placement Office directly.";
        }

        if (lower.contains("fee") || lower.contains("fees") || lower.contains("tuition")
                || lower.contains("shulk") || (signals != null && signals.category().filter("Fees"::equals).isPresent())) {
            return "This fee information could not be found on the official WCE website (https://walchandsangli.ac.in/). "
                    + "Fee structures are approved annually by the Fees Regulating Authority (FRA) and published on the DTE/FRA Fees page. "
                    + "Please contact the WCE Student Section or Accounts Office directly at +91 233 2300383.";
        }

        if (lower.contains("hostel") || lower.contains("room") || lower.contains("mess") || lower.contains("vasatigrha")) {
            return "This hostel information could not be found on the official WCE website (https://walchandsangli.ac.in/). "
                    + "Please contact the WCE Hostel Rector office or Student Welfare Section for current availability and hostel charges.";
        }

        if (lower.contains("exam") || lower.contains("atkt") || lower.contains("backlog")
                || lower.contains("re-exam") || lower.contains("grade")
                || (signals != null && signals.category().filter("Examination"::equals).isPresent())) {
            return "These examination details could not be found on the official WCE website (https://walchandsangli.ac.in/). "
                    + "Please consult the WCE Examination Cell for official autonomous examination rules and schedules.";
        }

        if (lower.contains("scholarship") || lower.contains("tfws") || lower.contains("ebc") || lower.contains("freeship")) {
            return "This scholarship information could not be found on the official WCE website (https://walchandsangli.ac.in/). "
                    + "For MahaDBT, TFWS, and government scholarship guidelines, please contact the WCE Scholarship Section.";
        }

        return "This information could not be found on the official WCE website (https://walchandsangli.ac.in/). "
                + "Please visit https://walchandsangli.ac.in/ or contact the college directly at +91 233 2300383 / info@walchandsangli.ac.in.";
    }
}
