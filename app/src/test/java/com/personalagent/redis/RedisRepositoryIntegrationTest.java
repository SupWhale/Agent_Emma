package com.personalagent.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.entity.Chat;
import com.personalagent.chat.entity.ChatMessage;
import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.chat.repository.ChatRepository;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.dto.Role;
import com.personalagent.redis.repository.OrchestratorRepository;
import com.personalagent.redis.repository.SeqGenerator;
import com.personalagent.redis.repository.WorkerCallRepository;
import com.personalagent.redis.support.RedisKeys;

/** 21.2 Redis·DB 통합 테스트 (R1~R5). */
class RedisRepositoryIntegrationTest extends IntegrationTestSupport {

    @Autowired
    OrchestratorRepository orchestratorRepository;
    @Autowired
    WorkerCallRepository workerCallRepository;
    @Autowired
    SeqGenerator seqGenerator;
    @Autowired
    ChatRepository chatRepository;
    @Autowired
    ChatMessageRepository chatMessageRepository;
    @Autowired
    AgentProperties props;

    @Test
    void R1_add_worker_순서대로_추가() {
        orchestratorRepository.ensureExists();
        orchestratorRepository.addCallId("a");
        assertThat(orchestratorRepository.rawWorkersId()).isEqualTo("[\"a\"]");

        orchestratorRepository.addCallId("b");
        assertThat(orchestratorRepository.rawWorkersId()).isEqualTo("[\"a\",\"b\"]");
        assertThat(orchestratorRepository.getRunningCallIds()).containsExactly("a", "b");
    }

    @Test
    void R2_마지막_항목_제거시_빈_배열_저장() {
        orchestratorRepository.ensureExists();
        orchestratorRepository.addCallId("a");
        orchestratorRepository.removeCallId("a");

        assertThat(orchestratorRepository.rawWorkersId()).isEqualTo("[]");
        assertThat(orchestratorRepository.getRunningCallIds()).isEmpty();
    }

    @Test
    void R3_100개_스레드_동시_추가() throws Exception {
        orchestratorRepository.ensureExists();
        CountDownLatch ready = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(100)) {
            for (int i = 0; i < 100; i++) {
                String id = "call-" + i;
                futures.add(pool.submit(() -> {
                    ready.await();
                    orchestratorRepository.addCallId(id);
                    return null;
                }));
            }
            ready.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }
        assertThat(orchestratorRepository.getRunningCallIds()).hasSize(100).doesNotHaveDuplicates();
    }

    @Test
    void R4_seq_키가_없으면_MySQL_최대값_다음부터_발급() {
        Chat chat = chatRepository.save(new Chat("owner", null));
        chatMessageRepository.save(new ChatMessage(chat.getPid(), 7, Role.USER, "owner", "{\"text\": \"hi\"}"));

        assertThat(redis.hasKey(RedisKeys.chatSeq(chat.getPid()))).isFalse();
        assertThat(seqGenerator.nextSeq(chat.getPid())).isEqualTo(8);
        assertThat(seqGenerator.nextSeq(chat.getPid())).isEqualTo(9);
    }

    @Test
    void R5_worker_call_완료후에만_TTL_설정() {
        workerCallRepository.start("c1", "worker_file", "s1", "job");
        String key = RedisKeys.workerCall("c1");
        assertThat(redis.getExpire(key)).isEqualTo(-1L);
        assertThat(workerCallRepository.find("c1")).containsEntry("status", "RUNNING")
                .containsEntry("order_type", "DELEGATE");

        workerCallRepository.finish("c1", 123);
        Long ttl = redis.getExpire(key);
        assertThat(ttl).isPositive().isLessThanOrEqualTo(props.workerCall().ttlAfterFinish().toSeconds());
        assertThat(workerCallRepository.find("c1")).containsEntry("status", "DONE")
                .containsEntry("job_used_time", "123");
    }

    @Test
    void markFailed는_키가_없으면_새로_만들지_않음() {
        workerCallRepository.markFailed("missing", "reason", 0);
        assertThat(redis.hasKey(RedisKeys.workerCall("missing"))).isFalse();
    }
}
