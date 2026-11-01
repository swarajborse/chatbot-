package com.wce.smartbot.dto;

public record SourceInfo(
        String title,
        String url,
        double relevanceScore,
        /** "HTML" or "PDF" */
        String documentType,
        /** Non-null for PDF sources; null for HTML. */
        Integer pageNumber
) {}
