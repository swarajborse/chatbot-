package com.wce.smartbot.service.metadata;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Enriches documents and chunks with domain-specific metadata:
 * academic year, department, category, publication/source date, and content hash.
 */
@Component
public class MetadataEnricher {

    private static final Pattern AY_EXPLICIT_PATTERN = Pattern.compile(
            "(?i)(?:A\\.?Y\\.?|Academic\\s+Year|AY|Session)\\s*[:\\-–]?\\s*(20\\d{2}\\s*[-–/]\\s*\\d{2,4})");
    private static final Pattern AY_STANDALONE_PATTERN = Pattern.compile(
            "\\b(20[12]\\d\\s*[-–/]\\s*(?:20[12]\\d|\\d{2}))\\b");

    private static final Pattern DATE_PATTERN = Pattern.compile(
            "(?i)(?:Date|Dated|w\\.?e\\.?f\\.?|effective)\\s*[:\\-–]?\\s*(\\d{1,2}[./\\-]\\d{1,2}[./\\-]\\d{2,4})");

    private static final Set<String> YEAR_SCOPED_CATEGORIES = Set.of(
            "Fees", "Admissions", "Notices", "Circulars", "Examination", "Academic Calendar", "Scholarships"
    );

    // Ordered from most specific to broader so fee/faculty/hostel URLs don't collapse to generic categories
    private static final Map<String, String> CATEGORY_MAP = new LinkedHashMap<>();
    static {
        CATEGORY_MAP.put("fee",              "Fees");
        CATEGORY_MAP.put("fra",              "Fees");
        CATEGORY_MAP.put("scholarship",      "Scholarships");
        CATEGORY_MAP.put("faculty",          "Faculty");
        CATEGORY_MAP.put("director",         "Faculty");
        CATEGORY_MAP.put("academic-calendar","Academic Calendar");
        CATEGORY_MAP.put("calendar",         "Academic Calendar");
        CATEGORY_MAP.put("timetable",        "Examination");
        CATEGORY_MAP.put("exam",             "Examination");
        CATEGORY_MAP.put("notice",           "Notices");
        CATEGORY_MAP.put("notification",     "Notices");
        CATEGORY_MAP.put("circular",         "Circulars");
        CATEGORY_MAP.put("hostel",           "Hostel");
        CATEGORY_MAP.put("library",          "Library");
        CATEGORY_MAP.put("club",             "Clubs & Events");
        CATEGORY_MAP.put("event",            "Clubs & Events");
        CATEGORY_MAP.put("sports",           "Campus Life");
        CATEGORY_MAP.put("campus-life",      "Campus Life");
        CATEGORY_MAP.put("placement",        "Placement");
        CATEGORY_MAP.put("student-careers",  "Placement");
        CATEGORY_MAP.put("career-development","Placement");
        CATEGORY_MAP.put("internship",       "Placement");
        CATEGORY_MAP.put("research",         "Research");
        CATEGORY_MAP.put("admission",        "Admissions");
        CATEGORY_MAP.put("btech",            "Admissions");
        CATEGORY_MAP.put("mtech",            "Admissions");
        CATEGORY_MAP.put("phd",              "Admissions");
        CATEGORY_MAP.put("post-graduate",    "Admissions");
        CATEGORY_MAP.put("department",       "Department");
        CATEGORY_MAP.put("curriculum",       "Academics");
        CATEGORY_MAP.put("syllabus",         "Academics");
        CATEGORY_MAP.put("academic",         "Academics");
        CATEGORY_MAP.put("anti-ragging",     "Policy");
        CATEGORY_MAP.put("grievance",        "Policy");
        CATEGORY_MAP.put("alumni",           "Alumni");
        CATEGORY_MAP.put("master-of-business","Programme");
        CATEGORY_MAP.put("bachelor-of-design","Programme");
        CATEGORY_MAP.put("integrated-b-tech","Programme");
        CATEGORY_MAP.put("about",            "About");
        CATEGORY_MAP.put("nirf",             "About");
        CATEGORY_MAP.put("contact",          "Contact");
        CATEGORY_MAP.put("communication",    "Contact");
    }

    private static final Map<String, String> DEPT_MAP = new LinkedHashMap<>();
    static {
        DEPT_MAP.put("computer-engineering",                      "CE");
        DEPT_MAP.put("computer engineering",                      "CE");
        DEPT_MAP.put("computer science",                          "CE");
        DEPT_MAP.put("information-technology",                    "IT");
        DEPT_MAP.put("information technology",                    "IT");
        DEPT_MAP.put("electrical-engg",                           "Electrical");
        DEPT_MAP.put("electrical engineering",                    "Electrical");
        DEPT_MAP.put("electronics-engg",                          "Electronics");
        DEPT_MAP.put("electronics engineering",                   "Electronics");
        DEPT_MAP.put("mechanical-engineering",                    "Mechanical");
        DEPT_MAP.put("mechanical engineering",                    "Mechanical");
        DEPT_MAP.put("civil-engineering",                         "Civil");
        DEPT_MAP.put("civil engineering",                         "Civil");
        DEPT_MAP.put("artificial-intelligence-and-machine-learning", "AI&ML");
        DEPT_MAP.put("artificial intelligence",                   "AI&ML");
        DEPT_MAP.put("aiml",                                      "AI&ML");
        DEPT_MAP.put("master-of-business",                        "MBA");
        DEPT_MAP.put("bachelor-of-design",                        "B.Des");
    }

    /**
     * Infers academic year at document level.
     * Always checks title and URL first. Body scanning is restricted to time-scoped
     * categories (Fees, Admissions, Notices, etc.) or PDFs so a ticker banner on a
     * general page like Home does not poison the entire page with a single year.
     */
    public String inferAcademicYear(String title, String content, String url) {
        String combined = (title != null ? title : "") + " " + (url != null ? url : "");

        Matcher m = AY_EXPLICIT_PATTERN.matcher(combined);
        if (m.find()) {
            return normalizeAcademicYear(m.group(1));
        }

        m = AY_STANDALONE_PATTERN.matcher(combined);
        if (m.find()) {
            return normalizeAcademicYear(m.group(1));
        }

        String category = inferCategory(url, title);
        boolean isPdf = url != null && url.toLowerCase().contains(".pdf");
        if ((isPdf || YEAR_SCOPED_CATEGORIES.contains(category)) && content != null && !content.isEmpty()) {
            String sample = content.substring(0, Math.min(content.length(), 2000));
            m = AY_EXPLICIT_PATTERN.matcher(sample);
            if (m.find()) {
                return normalizeAcademicYear(m.group(1));
            }
            m = AY_STANDALONE_PATTERN.matcher(sample);
            if (m.find()) {
                return normalizeAcademicYear(m.group(1));
            }
        }

        return "General";
    }

    /**
     * Extracts an academic year mentioned directly in a section heading or short snippet.
     * Returns {@code null} when no explicit year range is present.
     */
    public String inferAcademicYearFromHeading(String heading) {
        if (heading == null || heading.isBlank()) return null;
        Matcher m = AY_EXPLICIT_PATTERN.matcher(heading);
        if (m.find()) return normalizeAcademicYear(m.group(1));
        m = AY_STANDALONE_PATTERN.matcher(heading);
        if (m.find()) return normalizeAcademicYear(m.group(1));
        return null;
    }

    /** Normalizes "2024 - 2025" or "2024/25" -> "2024-25". */
    public String normalizeAcademicYear(String raw) {
        if (raw == null) return "General";
        String clean = raw.replaceAll("[\\s–/\\-]+", "-").trim();
        String[] parts = clean.split("-");
        if (parts.length == 2) {
            String start = parts[0].trim();
            String end = parts[1].trim();
            if (end.length() == 4) {
                end = end.substring(2);
            }
            return start + "-" + end;
        }
        return clean;
    }

    /**
     * Extracts publication or source date from HTTP/HTML metadata first, then title/URL/body.
     */
    public String inferPublicationDate(String title, String content, String url, String explicitSourceDate) {
        if (explicitSourceDate != null && !explicitSourceDate.isBlank()) {
            return explicitSourceDate.trim();
        }
        return inferPublicationDate(title, content, url);
    }

    public String inferPublicationDate(String title, String content, String url) {
        String combined = (title != null ? title : "") + " " + (url != null ? url : "");
        Matcher m = DATE_PATTERN.matcher(combined);
        if (m.find()) {
            return m.group(1);
        }
        if (content != null && !content.isEmpty()) {
            String sample = content.substring(0, Math.min(content.length(), 1500));
            m = DATE_PATTERN.matcher(sample);
            if (m.find()) {
                return m.group(1);
            }
        }
        return "Unknown";
    }

    public String inferCategory(String url, String title) {
        String combined = ((url != null ? url : "") + " " + (title != null ? title : "")).toLowerCase();
        for (Map.Entry<String, String> entry : CATEGORY_MAP.entrySet()) {
            if (combined.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return "General";
    }

    public String inferDepartment(String url, String title) {
        String combined = ((url != null ? url : "") + " " + (title != null ? title : "")).toLowerCase();
        for (Map.Entry<String, String> entry : DEPT_MAP.entrySet()) {
            if (combined.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return "General";
    }

    public String computeContentHash(String content) {
        if (content == null || content.isEmpty()) return "";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 digest unavailable", e);
        }
    }
}
