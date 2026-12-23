package com.personalagent.ws;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.ws.service.WsSender;

import tools.jackson.databind.JsonNode;

/**
 * 요청 취소는 에이전트 스레드를 인터럽트한다. Tomcat은 인터럽트된 스레드가 보내면 연결을 닫으므로(sendInterrupt),
 * WsSender는 보내는 스레드의 인터럽트와 무관하게 전송하고 연결을 유지해야 한다.
 */
class WsSenderInterruptIntegrationTest extends IntegrationTestSupport {

    @LocalServerPort
    int port;
    @Autowired
    WsSender wsSender;

    @Test
    void 인터럽트된_스레드가_보내도_전달되고_연결이_유지되며_인터럽트_상태는_남음() throws Exception {
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            client.send("{\"type\":\"session.start\",\"chat_id\":null}");
            String sessionId = client.await("session.started").get("session_id").asString();

            AtomicBoolean stillInterrupted = new AtomicBoolean();
            CountDownLatch done = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> {
                Thread.currentThread().interrupt();
                wsSender.status(sessionId, AgentStatus.THINKING, "인터럽트 상태에서 보냄");
                stillInterrupted.set(Thread.currentThread().isInterrupted());
                done.countDown();
            });
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();

            JsonNode status = client.poll("agent.status", Duration.ofSeconds(5));
            assertThat(status).isNotNull();
            assertThat(status.get("detail").asString()).isEqualTo("인터럽트 상태에서 보냄");
            assertThat(stillInterrupted).isTrue();

            // 연결이 살아 있어 다음 메시지도 오감
            client.send("{\"type\":\"chat.history\",\"limit\":1}");
            assertThat(client.await("chat.history.result")).isNotNull();
            assertThat(client.isOpen()).isTrue();
        }
    }

    @Test
    void 보내는_도중_인터럽트되어도_연결이_유지됨() throws Exception {
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            client.send("{\"type\":\"session.start\",\"chat_id\":null}");
            String sessionId = client.await("session.started").get("session_id").asString();

            // 메시지를 여러 번 보내는 동안 계속 인터럽트한다 (테스트 클라이언트의 수신 버퍼 8KB 안의 크기)
            String big = "x".repeat(4_000);
            int count = 300;
            Thread sender = Thread.ofVirtual().start(() -> {
                for (int i = 0; i < count; i++) {
                    wsSender.status(sessionId, AgentStatus.THINKING, big + i);
                }
            });
            while (sender.isAlive()) {
                sender.interrupt();
                Thread.onSpinWait();
            }
            for (int i = 0; i < count; i++) {
                JsonNode status = client.poll("agent.status", Duration.ofSeconds(5));
                assertThat(status).as("메시지 %d", i).isNotNull();
                assertThat(status.get("detail").asString()).endsWith(String.valueOf(i));
            }
            assertThat(client.isOpen()).isTrue();
        }
    }
}
