package com.personalagent.tool.dto;

import java.nio.file.Path;

/**
 * 도구 실행 문맥.
 *
 * @param chatId        요청을 처리 중인 대화 (chat_search가 지금 대화의 결과에 current를 붙임). 대화 없이 실행하면 null
 * @param filesOnServer 이 세션의 file_read가 서버 작업 공간에서 실행되는지. 잘린 ssh_exec 출력을 저장할지 정한다
 */
public record ToolContext(String sessionId, Path workspaceRoot, Long chatId, boolean filesOnServer) {

    public ToolContext(String sessionId, Path workspaceRoot, Long chatId) {
        this(sessionId, workspaceRoot, chatId, false);
    }

    /** 대화 정보 없이. */
    public ToolContext(String sessionId, Path workspaceRoot) {
        this(sessionId, workspaceRoot, null);
    }
}
