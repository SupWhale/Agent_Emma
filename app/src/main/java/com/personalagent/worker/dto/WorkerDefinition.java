package com.personalagent.worker.dto;

import java.time.Duration;
import java.util.List;

/** Worker(하위 에이전트) 정의. systemPrompt는 리소스에서 읽은 본문. */
public record WorkerDefinition(String name, String description, String systemPrompt,
                               List<String> tools, int maxSteps, Duration timeout) {
}
