package com.rikkei.academy.hr.extraction;

import java.util.List;

/**
 * DTO do LLM trả về qua BeanOutputConverter.
 * Tên field khớp với key JSON sinh từ formatInstructions.
 */
public record CandidateExtraction(
        String fullName,
        String phone,
        String email,
        List<String> skills,
        double yearsExperience
) {}