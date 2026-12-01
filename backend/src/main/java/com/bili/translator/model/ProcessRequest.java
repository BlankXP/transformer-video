package com.bili.translator.model;

public class ProcessRequest {
    public ProcessRequest() {}

    public ProcessRequest(ProcessRequest source) {
        url = source.url;
        targetLanguage = source.targetLanguage;
        translateSubtitles = source.translateSubtitles;
    }

    private String url;
    private String targetLanguage;
    private boolean translateSubtitles = true;

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getTargetLanguage() {
        return targetLanguage;
    }

    public void setTargetLanguage(String targetLanguage) {
        this.targetLanguage = targetLanguage;
    }

    public boolean isTranslateSubtitles() {
        return translateSubtitles;
    }

    public void setTranslateSubtitles(boolean translateSubtitles) {
        this.translateSubtitles = translateSubtitles;
    }
}
