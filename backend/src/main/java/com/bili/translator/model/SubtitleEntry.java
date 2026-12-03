package com.bili.translator.model;

import java.util.Objects;

public class SubtitleEntry {
    public SubtitleEntry() {}

    public SubtitleEntry(SubtitleEntry source) {
        index = source.index;
        startTime = source.startTime;
        endTime = source.endTime;
        sourceText = source.sourceText;
        translatedText = source.translatedText;
    }

    private int index;
    private String startTime;
    private String endTime;
    private String sourceText;
    private String translatedText;

    public int getIndex() {
        return index;
    }

    public void setIndex(int index) {
        this.index = index;
    }

    public String getStartTime() {
        return startTime;
    }

    public void setStartTime(String startTime) {
        this.startTime = startTime;
    }

    public String getEndTime() {
        return endTime;
    }

    public void setEndTime(String endTime) {
        this.endTime = endTime;
    }

    public String getSourceText() {
        return sourceText;
    }

    public void setSourceText(String sourceText) {
        this.sourceText = sourceText;
    }

    public String getTranslatedText() {
        return translatedText;
    }

    public void setTranslatedText(String translatedText) {
        this.translatedText = translatedText;
    }

    public boolean hasSameContent(SubtitleEntry other) {
        return other != null && index == other.index && Objects.equals(startTime, other.startTime)
                && Objects.equals(endTime, other.endTime) && Objects.equals(sourceText, other.sourceText)
                && Objects.equals(translatedText, other.translatedText);
    }
}
