package com.bili.translator.pipeline;

import com.bili.translator.model.ProcessRequest;
import com.bili.translator.util.VideoUrlValidator;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

record TaskKey(String video, boolean translate, String language) {
    private static final Pattern BILI_VIDEO = Pattern.compile("^/video/((?i:BV)[A-Za-z0-9]{10}|(?i:av)\\d+)/?$");
    private static final Pattern YOUTUBE_ID = Pattern.compile("[A-Za-z0-9_-]{11}");

    static TaskKey of(ProcessRequest request) {
        if (request == null) return null;
        String video = normalizeUrl(request.getUrl());
        if (video.isEmpty()) return null;
        String language = request.getTargetLanguage();
        return new TaskKey(video, request.isTranslateSubtitles(), !request.isTranslateSubtitles() ? ""
                : language == null || language.isBlank() ? "auto" : language.strip().toLowerCase(Locale.ROOT));
    }

    static String normalizeUrl(String url) {
        if (url == null || url.isBlank()) return "";
        URI uri;
        try {
            uri = URI.create(VideoUrlValidator.validateAndNormalize(url));
        } catch (IllegalArgumentException e) {
            return "";
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getPath();
        if ((host.equals("bilibili.com") || host.endsWith(".bilibili.com")) && uri.getPort() < 0) {
            var match = BILI_VIDEO.matcher(path);
            if (match.matches()) {
                String id = match.group(1);
                String page = queryValue(uri, "p");
                String part = page == null ? "1" : page;
                return "bilibili:" + id.substring(0, 2).toLowerCase(Locale.ROOT) + id.substring(2) + ":" + part;
            }
        }
        if (uri.getPort() < 0 && queryValue(uri, "list") == null) {
            String id = null;
            if (host.equals("youtu.be") && path.startsWith("/")) {
                id = path.substring(1).replaceFirst("/$", "");
            } else if (host.equals("youtube.com") || host.endsWith(".youtube.com")) {
                if (path.equals("/watch")) {
                    id = queryValue(uri, "v");
                } else if (path.matches("/(shorts|live|embed)/[^/]+/?")) {
                    id = path.split("/")[2];
                }
            }
            if (id != null && YOUTUBE_ID.matcher(id).matches()) {
                return "youtube:" + id;
            }
        }
        return uri.toASCIIString().split("#", 2)[0];
    }

    private static String queryValue(URI uri, String name) {
        String query = uri.getRawQuery();
        if (query == null) return null;
        for (String field : query.split("&")) {
            String[] parts = field.split("=", 2);
            if (URLDecoder.decode(parts[0], StandardCharsets.UTF_8).equals(name)) {
                return parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            }
        }
        return null;
    }

}
