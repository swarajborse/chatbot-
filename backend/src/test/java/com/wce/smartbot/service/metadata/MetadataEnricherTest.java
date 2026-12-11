package com.wce.smartbot.service.metadata;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MetadataEnricherTest {

    private final MetadataEnricher enricher = new MetadataEnricher();

    @Test
    @DisplayName("Infers academic year from various text formats")
    void inferAcademicYear() {
        assertEquals("2024-25", enricher.inferAcademicYear("Fee Structure AY 2024-25", "", ""));
        assertEquals("2026-27", enricher.inferAcademicYear("AGAINST CAP FEE STRUCTURE AY 2026-27", "", ""));
        assertEquals("2023-24", enricher.inferAcademicYear("Admissions", "Rules for Academic Year 2023 - 2024 approved by DTE", ""));
        assertEquals("2025-26", enricher.inferAcademicYear("M.Tech", "", "https://walchandsangli.ac.in/fees-2025-26.pdf"));
        assertEquals("General", enricher.inferAcademicYear("Home", "CAP 1, 2, 3 & 4 (AY 2026-27) Established in 1947", "https://walchandsangli.ac.in/"));
        assertEquals("General", enricher.inferAcademicYear("General Campus Life", "Welcome to WCE Sangli", ""));
    }

    @Test
    @DisplayName("Infers department from URL and title")
    void inferDepartment() {
        assertEquals("CE", enricher.inferDepartment("https://walchandsangli.ac.in/department-of-computer-engineering/", "Overview"));
        assertEquals("IT", enricher.inferDepartment("", "Information Technology Faculty"));
        assertEquals("AI&ML", enricher.inferDepartment("/department-of-artificial-intelligence-and-machine-learning/", ""));
        assertEquals("Electrical", enricher.inferDepartment("/department-of-electrical-engg/", ""));
        assertEquals("General", enricher.inferDepartment("/campus-life/hostels/", "Hostel Information"));
    }

    @Test
    @DisplayName("Infers category from URL and title")
    void inferCategory() {
        assertEquals("Admissions", enricher.inferCategory("https://walchandsangli.ac.in/admissions/first-year-btech/", ""));
        assertEquals("Fees", enricher.inferCategory("https://walchandsangli.ac.in/fees-structure/", "Fee Schedule"));
        assertEquals("Department", enricher.inferCategory("/department-of-mechanical-engineering/", "Overview"));
        assertEquals("Examination", enricher.inferCategory("/exam/schedule/", "Exam Timetable"));
        assertEquals("Placement", enricher.inferCategory("/student-careers/placements/", "CDC Overview"));
    }

    @Test
    @DisplayName("Computes deterministic SHA-256 content hash")
    void computeContentHash() {
        String hash1 = enricher.computeContentHash("Walchand College of Engineering");
        String hash2 = enricher.computeContentHash("Walchand College of Engineering");
        String hash3 = enricher.computeContentHash("Different Content");

        assertNotNull(hash1);
        assertEquals(hash1, hash2);
        assertNotEquals(hash1, hash3);
        assertEquals(64, hash1.length()); // 256 bits = 64 hex chars
    }
}

