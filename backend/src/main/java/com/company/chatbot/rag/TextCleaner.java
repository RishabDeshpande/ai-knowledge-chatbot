package com.company.chatbot.rag;

import com.company.chatbot.config.AppProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Normalises raw document text and strips configured boilerplate lines. */
@Component
public class TextCleaner {

    private final List<Pattern> boilerplate = new ArrayList<>();

    public TextCleaner(AppProperties properties) {
        for (String p : properties.getKnowledgeBase().getBoilerplatePatterns()) {
            boilerplate.add(Pattern.compile(p, Pattern.CASE_INSENSITIVE));
        }
    }

    public String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.replace("﻿", "")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replaceAll("[\\p{Cntrl}&&[^\n\t]]", "")
                .replace('\t', ' ');
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            String normalised = line.replaceAll(" {2,}", " ").strip();
            if (isBoilerplate(normalised)) {
                continue;
            }
            out.append(normalised).append('\n');
        }
        // collapse 3+ blank lines into a single paragraph break
        return out.toString().replaceAll("\n{3,}", "\n\n").strip();
    }

    boolean isBoilerplate(String line) {
        for (Pattern p : boilerplate) {
            if (p.matcher(line).find()) {
                return true;
            }
        }
        return false;
    }
}
