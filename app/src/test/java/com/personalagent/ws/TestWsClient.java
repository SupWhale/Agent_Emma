package com.personalagent.ws;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 테스트용 WebSocket 클라이언트. 수신 메시지를 순서대로 큐에 쌓는다. */
public class TestWsClient implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final BlockingQueue<JsonNode> received;
    private final List<JsonNode> history = new ArrayList<>();
    private final WebSocketSession session;

    private TestWsClient(BlockingQueue<JsonNode> received, WebSocketSession session) {
        this.received = received;
        this.session = session;
    }

    /** 연결. 핸드셰이크 실패 시 예외. */
    public static TestWsClient connect(int port, String token) throws Exception {
        BlockingQueue<JsonNode> queue = new LinkedBlockingQueue<>();
        WebSocketSession s = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                queue.add(JSON.readTree(message.getPayload()));
            }
        }, "ws://localhost:" + port + "/ws/agent?token=" + token).get(5, TimeUnit.SECONDS);
        return new TestWsClient(queue, s);
    }

    /** JSON 문자열 전송. */
    public void send(String json) throws IOException {
        session.sendMessage(new TextMessage(json));
    }

    /** 다음 메시지 (최대 10초 대기). */
    public JsonNode next() throws InterruptedException {
        JsonNode n = received.poll(10, TimeUnit.SECONDS);
        if (n == null) {
            throw new AssertionError("메시지를 받지 못했습니다. 지금까지: " + history);
        }
        history.add(n);
        return n;
    }

    /** 지정 type 메시지가 올 때까지 대기 (다른 메시지는 건너뛰고 history에 남는다). */
    public JsonNode await(String type) throws InterruptedException {
        while (true) {
            JsonNode n = next();
            if (type.equals(n.get("type").asString())) {
                return n;
            }
        }
    }

    /** 지정 type 메시지를 최대 wait 동안 기다린다. 오지 않으면 null (다른 메시지는 history에 남는다). */
    public JsonNode poll(String type, java.time.Duration wait) throws InterruptedException {
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return null;
            }
            JsonNode n = received.poll(left, TimeUnit.NANOSECONDS);
            if (n == null) {
                return null;
            }
            history.add(n);
            if (type.equals(n.get("type").asString())) {
                return n;
            }
        }
    }

    /** 연결이 열려 있는지. */
    public boolean isOpen() {
        return session.isOpen();
    }

    /** 지금까지 받은 메시지. */
    public List<JsonNode> history() {
        return List.copyOf(history);
    }

    @Override
    public void close() throws IOException {
        session.close();
    }
}
