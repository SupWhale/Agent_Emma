package com.personalagent.model.openai;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * 테스트용 llama-server: /v1/chat/completions에 정해 둔 응답(SSE 스크립트 또는 HTTP 오류)을 돌려주고 요청 본문을 기록한다.
 * 스크립트는 SSE 이벤트와 지연(ms)을 섞어 정할 수 있다.
 */
final class FakeLlamaServer implements AutoCloseable {

    /** 스크립트 한 단계: data 이벤트 또는 지연. */
    sealed interface Step permits Data, Pause {}

    record Data(String json) implements Step {}

    record Pause(long millis) implements Step {}

    private final HttpServer server;
    private final List<String> requests = new ArrayList<>();
    private volatile int status = 200;
    private volatile String errorBody;
    private volatile String plainBody;
    private volatile List<Step> script = List.of();
    /** 응답을 쓰다가 연결이 끊긴 것을 감지하면 완료된다. */
    final CompletableFuture<Void> clientClosed = new CompletableFuture<>();

    FakeLlamaServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    synchronized List<String> requests() {
        return List.copyOf(requests);
    }

    /** SSE 스크립트로 응답. 마지막에 data: [DONE]을 보낸다. */
    FakeLlamaServer sse(Step... steps) {
        this.status = 200;
        this.plainBody = null;
        this.script = List.of(steps);
        return this;
    }

    /** HTTP 오류로 응답. */
    FakeLlamaServer error(int status, String body) {
        this.status = status;
        this.errorBody = body;
        return this;
    }

    /** 스트리밍이 아닌 JSON 본문으로 응답 (비스트리밍 어댑터 요청 기록용). */
    FakeLlamaServer plain(String body) {
        this.status = 200;
        this.plainBody = body;
        return this;
    }

    private void handle(HttpExchange ex) throws IOException {
        synchronized (this) {
            requests.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        }
        if (status != 200 || plainBody != null) {
            byte[] body = (status != 200 ? errorBody : plainBody).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, body.length);
            ex.getResponseBody().write(body);
            ex.close();
            return;
        }
        ex.getResponseHeaders().add("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        try {
            for (Step step : script) {
                if (step instanceof Pause p) {
                    TimeUnit.MILLISECONDS.sleep(p.millis());
                } else if (step instanceof Data d) {
                    out.write(("data: " + d.json() + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            clientClosed.complete(null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                ex.close();
            } catch (RuntimeException ignored) {
                // 이미 닫힌 연결
            }
        }
    }

    // --- 청크 JSON ---

    static Data text(String content) {
        return chunk("{\"content\":" + q(content) + "}", null);
    }

    static Data reasoning(String content) {
        return chunk("{\"reasoning_content\":" + q(content) + "}", null);
    }

    static Data toolStart(int index, String id, String name) {
        return chunk("{\"tool_calls\":[{\"index\":" + index + ",\"id\":" + q(id) + ",\"type\":\"function\","
                + "\"function\":{\"name\":" + q(name) + ",\"arguments\":\"\"}}]}", null);
    }

    static Data toolArgs(int index, String part) {
        return chunk("{\"tool_calls\":[{\"index\":" + index + ",\"function\":{\"arguments\":" + q(part) + "}}]}", null);
    }

    static Data finish(String reason) {
        return chunk("{}", reason);
    }

    static Data usage(int prompt, int completion) {
        return new Data("{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[],"
                + "\"usage\":{\"prompt_tokens\":" + prompt + ",\"completion_tokens\":" + completion
                + ",\"total_tokens\":" + (prompt + completion) + "}}");
    }

    static Data sseError(String type, String message) {
        return new Data("{\"error\":{\"code\":500,\"type\":" + q(type) + ",\"message\":" + q(message) + "}}");
    }

    static Pause pause(long millis) {
        return new Pause(millis);
    }

    private static Data chunk(String delta, String finish) {
        return new Data("{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                + "\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":"
                + (finish == null ? "null" : q(finish)) + "}]}");
    }

    static String q(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
