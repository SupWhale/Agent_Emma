package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 서버 → 호스트 {@code host.task}: 이 호스트에서 실행하는 MCP 작업의 시작·끝.
 * instruction은 started에만, status·error_code는 finished에만 넣는다.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record HostTaskMessage(
        @JsonProperty("event") String event,
        @JsonProperty("task_id") String taskId,
        @JsonProperty("chat_id") Long chatId,
        @JsonProperty("instruction") String instruction,
        @JsonProperty("status") String status,
        @JsonProperty("error_code") String errorCode) {

    @JsonProperty("type")
    public String type() {
        return "host.task";
    }

    public static HostTaskMessage started(String taskId, Long chatId, String instruction) {
        String head = instruction.length() <= 200 ? instruction : instruction.substring(0, 200);
        return new HostTaskMessage("started", taskId, chatId, head, null, null);
    }

    public static HostTaskMessage finished(String taskId, Long chatId, String status, String errorCode) {
        return new HostTaskMessage("finished", taskId, chatId, null, status, errorCode);
    }
}
