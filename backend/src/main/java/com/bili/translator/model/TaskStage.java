package com.bili.translator.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

public enum TaskStage {
    DOWNLOADING, EXTRACTING_AUDIO, RECOGNIZING, TRANSLATING, GENERATING_SUBTITLE, BURNING_SUBTITLE,
    COMPLETED, PARTIAL, NO_SPEECH, FAILED;

    @JsonValue
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    @JsonCreator
    public static TaskStage fromWireName(String value) {
        return valueOf(value.toUpperCase(Locale.ROOT));
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == NO_SPEECH || isRetryable();
    }

    public boolean isRetryable() {
        return this == FAILED || this == PARTIAL;
    }
}
