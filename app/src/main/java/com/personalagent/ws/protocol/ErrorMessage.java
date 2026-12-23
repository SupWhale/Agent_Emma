package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 서버 → 클라이언트 {@code error}. */
public record ErrorMessage(
        @JsonProperty("code") String code,
        @JsonProperty("message") String message) {

    @JsonProperty("type")
    public String type() {
        return "error";
    }
}
