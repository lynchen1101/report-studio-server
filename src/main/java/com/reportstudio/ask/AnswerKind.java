package com.reportstudio.ask;

public enum AnswerKind {
    CERTIFIED("certified"),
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
