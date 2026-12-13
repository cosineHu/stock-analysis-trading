package com.cosine.stock.app.pipeline;

import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class PipelineJobRunnerTest {

    @Test
    void failedForcedClaimReportsRunningAndDoesNotExecutePipelineAgain() {
        LocalDate today = LocalDate.now(Clock.systemUTC().withZone(ZoneId.of("Asia/Shanghai")));
        PipelineJobStore jobs = new PipelineJobStore(null) {
            @Override
            public boolean claim(String name, LocalDate date, boolean forced) {
                return false;
            }

            @Override
            public Optional<PipelineJob> find(String name, LocalDate date) {
                return Optional.of(new PipelineJob(7L, name, date, STATUS_RUNNING,
                        Instant.now(), null, null, null));
            }
        };
        AtomicInteger executions = new AtomicInteger();
        MarketPipeline pipeline = new MarketPipeline() {
            @Override
            public String name() { return "post-market"; }

            @Override
            public void execute() { executions.incrementAndGet(); }
        };
        PipelineJobRunner runner = new PipelineJobRunner(
                jobs, null, List.of(pipeline), Clock.systemUTC(), List.of());

        PipelineJobRunner.RunResult result = runner.run("post-market", true);

        assertThat(result.skipped()).isTrue();
        assertThat(result.status()).isEqualTo(PipelineJobStore.STATUS_RUNNING);
        assertThat(executions).hasValue(0);
    }
}
