package com.bili.translator.model;

import java.util.List;

public record TaskPage(List<TaskSummary> items, String nextCursor) {}
