package com.personalagent.config;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.DeserializationFeature;

/**
 * Jackson 3 설정. ObjectMapper(JsonMapper) 빈은 Spring Boot 자동 구성이 만들고, 여기서는 동작만 조정한다.
 */
@Configuration(proxyBeanMethods = false)
public class JsonConfig {

    /** 알 수 없는 필드는 무시한다 (클라이언트 메시지 호환성). */
    @Bean
    public JsonMapperBuilderCustomizer agentJsonMapperCustomizer() {
        return builder -> builder.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }
}
