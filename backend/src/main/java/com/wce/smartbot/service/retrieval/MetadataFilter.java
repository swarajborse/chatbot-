package com.wce.smartbot.service.retrieval;

import dev.langchain4j.data.segment.TextSegment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Metadata-based pre/post-filter for the retrieval pipeline.
 *
 * <p>Extracts academic year, department, and category signals from queries safely
 * (without mistaking English pronouns like lowercase {@code "it"} for Information
 * Technology) and soft-filters candidate segments with automatic fallback.</p>
 */
@Component
public class MetadataFilter {

    private static final Logger log = LoggerFactory.getLogger(MetadataFilter.class);
    private static final int MIN_FILTERED_RESULTS = 4;

    private static final Pattern AY_QUERY_PATTERN = Pattern.compile(
            "\\b(20[12]\\d)\\s*[-–/]\\s*(\\d{2,4})\\b");

    private static final Pattern IT_UPPER_OR_CONTEXT = Pattern.compile(
            "\\bIT\\b|\\b(?:it\\s+(?:department|dept|branch|engineering|engg|fees?|faculty|hod|cutoff|cut-off|intake|placements?|syllabus|labs?)|"
            + "(?:department|dept|branch|b\\.?tech|m\\.?tech|fees?|faculty|hod|cutoff|cut-off|intake|placements?|syllabus|in|for|of)\\s+it)\\b");

    private static final Map<String, String> DEPT_QUERY_MAP = new LinkedHashMap<>();
    static {
        DEPT_QUERY_MAP.put("computer engineering",    "CE");
        DEPT_QUERY_MAP.put("computer science",        "CE");
        DEPT_QUERY_MAP.put("cse",                     "CE");
        DEPT_QUERY_MAP.put("comps",                   "CE");
        DEPT_QUERY_MAP.put("information technology",  "IT");
        DEPT_QUERY_MAP.put("electrical engineering",  "Electrical");
        DEPT_QUERY_MAP.put("electrical",              "Electrical");
        DEPT_QUERY_MAP.put("elec",                    "Electrical");
        DEPT_QUERY_MAP.put("electronics engineering", "Electronics");
        DEPT_QUERY_MAP.put("electronics",             "Electronics");
        DEPT_QUERY_MAP.put("entc",                    "Electronics");
        DEPT_QUERY_MAP.put("etc",                     "Electronics");
        DEPT_QUERY_MAP.put("mechanical engineering",  "Mechanical");
        DEPT_QUERY_MAP.put("mechanical",              "Mechanical");
        DEPT_QUERY_MAP.put("mech",                    "Mechanical");
        DEPT_QUERY_MAP.put("civil engineering",       "Civil");
        DEPT_QUERY_MAP.put("civil",                   "Civil");
        DEPT_QUERY_MAP.put("ai and machine learning", "AI&ML");
        DEPT_QUERY_MAP.put("artificial intelligence", "AI&ML");
        DEPT_QUERY_MAP.put("aiml",                    "AI&ML");
        DEPT_QUERY_MAP.put("ai&ml",                   "AI&ML");
        DEPT_QUERY_MAP.put("mba",                     "MBA");
        DEPT_QUERY_MAP.put("b.des",                   "B.Des");
        DEPT_QUERY_MAP.put("bdes",                    "B.Des");
    }

    private static final Map<String, String> CATEGORY_QUERY_MAP = new LinkedHashMap<>();
    static {
        CATEGORY_QUERY_MAP.put("fee",              "Fees");
        CATEGORY_QUERY_MAP.put("fees",             "Fees");
        CATEGORY_QUERY_MAP.put("tuition",          "Fees");
        CATEGORY_QUERY_MAP.put("scholarship",      "Scholarships");
        CATEGORY_QUERY_MAP.put("hostel",           "Hostel");
        CATEGORY_QUERY_MAP.put("library",          "Library");
        CATEGORY_QUERY_MAP.put("placement",        "Placement");
        CATEGORY_QUERY_MAP.put("recruiter",        "Placement");
        CATEGORY_QUERY_MAP.put("internship",       "Placement");
        CATEGORY_QUERY_MAP.put("academic calendar","Academic Calendar");
        CATEGORY_QUERY_MAP.put("calendar",         "Academic Calendar");
        CATEGORY_QUERY_MAP.put("exam",             "Examination");
        CATEGORY_QUERY_MAP.put("atkt",             "Examination");
        CATEGORY_QUERY_MAP.put("backlog",          "Examination");
        CATEGORY_QUERY_MAP.put("admit card",       "Examination");
        CATEGORY_QUERY_MAP.put("notice",           "Notices");
        CATEGORY_QUERY_MAP.put("circular",         "Circulars");
        CATEGORY_QUERY_MAP.put("faculty",          "Faculty");
        CATEGORY_QUERY_MAP.put("club",             "Clubs & Events");
        CATEGORY_QUERY_MAP.put("research",         "Research");
    }

    public record QuerySignals(
            Optional<String> academicYear,
            Optional<String> department,
            Optional<String> category
    ) {}

    public QuerySignals extractSignals(String query) {
        if (query == null || query.isBlank()) {
            return new QuerySignals(Optional.empty(), Optional.empty(), Optional.empty());
        }
        String lower = " " + query.toLowerCase() + " ";

        // 1. Academic year
        Optional<String> year = Optional.empty();
        Matcher m = AY_QUERY_PATTERN.matcher(lower);
        if (m.find()) {
            String start = m.group(1);
            String end   = m.group(2);
            if (end.length() == 4) end = end.substring(2);
            year = Optional.of(start + "-" + end);
        }

        // 2. Department (check explicit phrases first, then case-aware IT check)
        Optional<String> dept = Optional.empty();
        for (Map.Entry<String, String> e : DEPT_QUERY_MAP.entrySet()) {
            if (lower.matches(".*\\b" + Pattern.quote(e.getKey()) + "\\b.*")) {
                dept = Optional.of(e.getValue());
                break;
            }
        }
        if (dept.isEmpty() && IT_UPPER_OR_CONTEXT.matcher(query).find()) {
            dept = Optional.of("IT");
        }

        // 3. Category
        Optional<String> cat = Optional.empty();
        for (Map.Entry<String, String> e : CATEGORY_QUERY_MAP.entrySet()) {
            if (lower.contains(e.getKey())) {
                cat = Optional.of(e.getValue());
                break;
            }
        }

        return new QuerySignals(year, dept, cat);
    }

    public List<TextSegment> filter(List<TextSegment> segments, QuerySignals signals) {
        if (segments == null || segments.isEmpty()) return List.of();
        boolean hasFilter = signals.academicYear().isPresent()
                || signals.department().isPresent();
        if (!hasFilter) return segments;

        List<TextSegment> filtered = new ArrayList<>();
        for (TextSegment seg : segments) {
            if (matches(seg, signals)) {
                filtered.add(seg);
            }
        }

        if (filtered.size() < MIN_FILTERED_RESULTS) {
            log.debug("MetadataFilter: only {} results after filter (AY={}, Dept={}, Cat={}); falling back to unfiltered",
                    filtered.size(), signals.academicYear(), signals.department(), signals.category());
            return segments;
        }

        log.debug("MetadataFilter: {} -> {} segments (AY={}, Dept={}, Cat={})",
                segments.size(), filtered.size(),
                signals.academicYear(), signals.department(), signals.category());
        return filtered;
    }

    public boolean matches(TextSegment seg, QuerySignals signals) {
        if (signals.academicYear().isPresent()) {
            String segYear = seg.metadata().getString("academicYear");
            if (segYear != null && !"General".equals(segYear) && !segYear.equals(signals.academicYear().get())) {
                return false;
            }
        }

        if (signals.department().isPresent()) {
            String segDept = seg.metadata().getString("department");
            if (segDept != null && !"General".equals(segDept) && !segDept.equals(signals.department().get())) {
                return false;
            }
        }

        // Category is used by ResultReranker for scoring boost rather than hard-dropping
        // cross-category pages (e.g., "hostel fee structure" may live under Hostel or Fees).
        return true;
    }
}
