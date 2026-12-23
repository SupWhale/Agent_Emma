package com.personalagent.common.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/** S5·S6: 승인 대기 동안 멈추는 제한 시간 시계 (docs/design/approval-safety-design.md 5장). */
class RequestClockTest {

    final AtomicLong now = new AtomicLong();

    RequestClock clock(long budgetMillis) {
        return new RequestClock(Duration.ofMillis(budgetMillis), now::get);
    }

    void advance(long millis) {
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
    }

    @Test
    void S5_멈춘_동안에는_남은_시간이_줄지_않음() {
        RequestClock c = clock(1000);
        advance(300);
        assertThat(c.remainingMillis()).isEqualTo(700);
        c.pause();
        advance(5000);
        assertThat(c.isPaused()).isTrue();
        assertThat(c.remainingMillis()).isEqualTo(700);
        c.resume();
        advance(200);
        assertThat(c.isPaused()).isFalse();
        assertThat(c.remainingMillis()).isEqualTo(500);
    }

    @Test
    void S5_겹친_멈춤은_모두_풀려야_움직이고_짝이_없는_resume은_무시() {
        RequestClock c = clock(1000);
        c.resume();
        c.pause();
        c.pause();
        advance(400);
        c.resume();
        advance(400);
        assertThat(c.isPaused()).isTrue();
        assertThat(c.remainingMillis()).isEqualTo(1000);
        c.resume();
        advance(100);
        assertThat(c.remainingMillis()).isEqualTo(900);
    }

    @Test
    void S6_예산보다_오래_멈췄다_끝난_작업은_시간_초과가_아님() throws Exception {
        RequestClocks clocks = new RequestClocks();
        CompletableFuture<String> work = new CompletableFuture<>();
        CompletableFuture<String> waiting = CompletableFuture.supplyAsync(() -> {
            try {
                return clocks.await("s1", Duration.ofMillis(300), work);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        for (int i = 0; i < 50 && !clocks.isPaused("s1"); i++) {
            clocks.pause("s1");    // await가 시계를 등록할 때까지
            TimeUnit.MILLISECONDS.sleep(10);
        }
        assertThat(clocks.isPaused("s1")).isTrue();
        TimeUnit.MILLISECONDS.sleep(700);
        work.complete("done");
        assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo("done");
        assertThat(clocks.isPaused("s1")).isFalse();   // 끝나면 시계를 뺀다
    }

    @Test
    void S6_멈추지_않으면_예산이_지나_시간_초과이고_paused는_끝나면_풀림() {
        RequestClocks clocks = new RequestClocks();
        assertThatThrownBy(() -> clocks.await("s1", Duration.ofMillis(100), new CompletableFuture<>()))
                .isInstanceOf(TimeoutException.class);
        assertThat(clocks.paused("s1", () -> "없는 세션도 그대로 실행")).isEqualTo("없는 세션도 그대로 실행");
    }
}
