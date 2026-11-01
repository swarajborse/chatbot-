package com.wce.smartbot.dto;

import java.util.List;

public record ChatResponse(
        String answer,
        List<SourceInfo> sources,
        long responseTimeMs
) {}
