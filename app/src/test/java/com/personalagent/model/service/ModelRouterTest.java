package com.personalagent.model.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.model.FakeModelStrategy;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.exception.ModelTimeoutException;
import com.personalagent.model.exception.ModelUnavailableException;

/** 21.1 M1, M2. */
class ModelRouterTest {

    @Test
    void M1_등록되지_않은_모델은_MODEL_NOT_FOUND() {
        ModelRouter router = new ModelRouter(List.of(new FakeModelStrategy("local")), 2, Duration.ofMillis(1));

        assertThatThrownBy(() -> router.call("unknown", "sys", List.of(), List.of()))
                .isInstanceOf(AgentException.class)
                .extracting(e -> ((AgentException) e).code())
                .isEqualTo(ErrorCode.MODEL_NOT_FOUND);
    }

    @Test
    void M2_2회_실패후_성공하면_결과_반환() {
        AtomicInteger calls = new AtomicInteger();
        FakeModelStrategy fake = new FakeModelStrategy("local")
                .reply(() -> { calls.incrementAndGet(); throw new ModelUnavailableException("down"); })
                .reply(() -> { calls.incrementAndGet(); throw new ModelUnavailableException("down"); })
                .reply(() -> { calls.incrementAndGet(); return ModelReply.text("ok"); });
        ModelRouter router = new ModelRouter(List.of(fake), 2, Duration.ofMillis(1));

        assertThat(router.call("local", "sys", List.of(), List.of()).text()).isEqualTo("ok");
        assertThat(calls).hasValue(3);
    }

    @Test
    void M2_3회_연속_실패하면_예외() {
        FakeModelStrategy fake = new FakeModelStrategy("local")
                .otherwise(() -> { throw new ModelUnavailableException("down"); });
        ModelRouter router = new ModelRouter(List.of(fake), 2, Duration.ofMillis(1));

        assertThatThrownBy(() -> router.call("local", "sys", List.of(), List.of()))
                .isInstanceOf(ModelUnavailableException.class);
        assertThat(fake.invocations()).hasSize(3);
    }

    @Test
    void 타임아웃은_재시도하지_않음() {
        FakeModelStrategy fake = new FakeModelStrategy("local")
                .otherwise(() -> { throw new ModelTimeoutException("timeout", null); });
        ModelRouter router = new ModelRouter(List.of(fake), 2, Duration.ofMillis(1));

        assertThatThrownBy(() -> router.call("local", "sys", List.of(), List.of()))
                .isInstanceOf(ModelTimeoutException.class);
        assertThat(fake.invocations()).hasSize(1);
    }

    @Test
    void L1_동시_호출_수를_넘으면_기다리고_WAITING을_알림() throws Exception {
        java.util.concurrent.CountDownLatch inFirst = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        FakeModelStrategy fake = new FakeModelStrategy("local")
                .reply(() -> {
                    inFirst.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return ModelReply.text("first");
                })
                .reply(ModelReply.text("second"));
        ModelRouter router = new ModelRouter(List.of(fake), 0, Duration.ofMillis(1), 1);
        var first = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> router.call("local", "sys", List.of(), List.of()).text());
        inFirst.await();
        List<ModelProgress> progress = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        var second = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> router.call("local", "sys", List.of(), List.of(), progress::add).text());

        Thread.sleep(200);
        assertThat(second).isNotDone();
        assertThat(progress).containsExactly(ModelProgress.of(ModelProgress.Phase.WAITING));
        release.countDown();
        assertThat(first.get()).isEqualTo("first");
        assertThat(second.get()).isEqualTo("second");
    }

    @Test
    void L2_허가를_기다리다_인터럽트되면_REQUEST_TIMEOUT이고_허가는_그대로() throws Exception {
        java.util.concurrent.CountDownLatch inFirst = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        FakeModelStrategy fake = new FakeModelStrategy("local")
                .reply(() -> {
                    inFirst.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return ModelReply.text("first");
                })
                .otherwise(() -> ModelReply.text("later"));
        ModelRouter router = new ModelRouter(List.of(fake), 0, Duration.ofMillis(1), 1);
        var first = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> router.call("local", "sys", List.of(), List.of()).text());
        inFirst.await();
        java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
        Thread waiter = Thread.ofVirtual().start(() -> {
            try {
                router.call("local", "sys", List.of(), List.of());
            } catch (Throwable t) {
                error.set(t);
            }
        });
        Thread.sleep(100);
        waiter.interrupt();
        waiter.join(1000);

        assertThat(error.get()).isInstanceOf(AgentException.class)
                .extracting(e -> ((AgentException) e).code()).isEqualTo(ErrorCode.REQUEST_TIMEOUT);
        release.countDown();
        first.get();
        assertThat(router.call("local", "sys", List.of(), List.of()).text()).isEqualTo("later");
    }

    @Test
    void L3_재시도_백오프_동안에는_허가를_반납() throws Exception {
        java.util.concurrent.CountDownLatch failed = new java.util.concurrent.CountDownLatch(1);
        FakeModelStrategy fake = new FakeModelStrategy("local")
                .reply(() -> {
                    failed.countDown();
                    throw new ModelUnavailableException("down");
                })
                .reply(ModelReply.text("other"))
                .reply(ModelReply.text("retried"));
        ModelRouter router = new ModelRouter(List.of(fake), 1, Duration.ofMillis(500), 1);
        var retrying = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> router.call("local", "sys", List.of(), List.of()).text());
        failed.await();
        Thread.sleep(50);

        long start = System.nanoTime();
        assertThat(router.call("local", "sys", List.of(), List.of()).text()).isEqualTo("other");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(300));
        assertThat(retrying.get()).isEqualTo("retried");
    }

    @Test
    void L4_시간_초과는_재시도하지_않고_MODEL_TIMEOUT_메시지는_그대로_전달() {
        FakeModelStrategy fake = new FakeModelStrategy("local")
                .otherwise(() -> { throw new ModelTimeoutException("모델 응답이 180초 동안 멈춰 중단했습니다", null); });
        ModelRouter router = new ModelRouter(List.of(fake), 2, Duration.ofMillis(1));

        Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                () -> router.call("local", "sys", List.of(), List.of()));

        assertThat(fake.invocations()).hasSize(1);
        assertThat(ErrorCode.of(t)).isEqualTo(ErrorCode.MODEL_TIMEOUT);
        assertThat(ErrorCode.messageOf(t)).isEqualTo("모델 응답이 180초 동안 멈춰 중단했습니다");
    }

    @Test
    void L7_오류_메시지는_내부_오류와_연결_실패면_기본_문구() {
        assertThat(ErrorCode.messageOf(new ModelUnavailableException("모델 서버 연결 실패: Request failed")))
                .isEqualTo(ErrorCode.MODEL_UNAVAILABLE.defaultMessage());
        assertThat(ErrorCode.messageOf(new AgentException(ErrorCode.INTERNAL_ERROR, "모델 호출 실패: secret")))
                .isEqualTo(ErrorCode.INTERNAL_ERROR.defaultMessage());
        assertThat(ErrorCode.messageOf(new AgentException(ErrorCode.MODEL_OUTPUT_LIMIT, "나눠서 하세요")))
                .isEqualTo("나눠서 하세요");
    }

    @Test
    void 재시도_간격은_backoff_곱하기_시도횟수() {
        FakeModelStrategy fake = new FakeModelStrategy("local")
                .otherwise(() -> { throw new ModelUnavailableException("down"); });
        ModelRouter router = new ModelRouter(List.of(fake), 2, Duration.ofMillis(100));

        long start = System.nanoTime();
        assertThatThrownBy(() -> router.call("local", "sys", List.of(), List.of()));
        long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
        assertThat(elapsedMs).isGreaterThanOrEqualTo(300);   // 100ms + 200ms
    }

    @Test
    void 재시도_대기중_인터럽트되면_즉시_중단() {
        FakeModelStrategy fake = new FakeModelStrategy("local")
                .otherwise(() -> { throw new ModelUnavailableException("down"); });
        ModelRouter router = new ModelRouter(List.of(fake), 2, Duration.ofSeconds(10));

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> router.call("local", "sys", List.of(), List.of()))
                    .isInstanceOf(AgentException.class)
                    .extracting(e -> ((AgentException) e).code())
                    .isEqualTo(ErrorCode.REQUEST_TIMEOUT);
            assertThat(fake.invocations()).hasSize(1);
        } finally {
            Thread.interrupted();
        }
    }
}
