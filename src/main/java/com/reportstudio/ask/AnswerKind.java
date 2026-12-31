package com.reportstudio.ask;

public enum AnswerKind {
    CERTIFIED("certified"),
    REPORT_QUERY("report_query"),
    WORKBENCH_QUERY("workbench_query"),
    EXPLORATORY("exploratory"),
    CLARIFICATION("clarification"),
    CAPABILITY("capability"),
    NOT_FOUND("not_found"),
    GENERAL("general"),
    UNRESOLVED("unresolved");

    private final String value;

    AnswerKind(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
