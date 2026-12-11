package com.sarthakroongta.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.datasource.url=${TEST_DATABASE_URL}",
        "spring.datasource.username=${TEST_DATABASE_USER:documents}",
        "spring.datasource.password=${TEST_DATABASE_PASSWORD:documents}"
})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")
class DocumentJobsTest {
    private static final byte[] INPUT = "one durable result".getBytes(StandardCharsets.UTF_8);
    private static final DocumentProcessor.Output OUTPUT = new DocumentProcessor.Output(
            "one durable result", 3, 18, null);

    @Autowired DocumentJobs jobs;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    @BeforeEach
    void clearJobs() {
        jdbc.execute("TRUNCATE document_results, document_jobs");
    }

    @Test
    void concurrentSubmissionsCreateOneJob() throws Exception {
        var submissions = IntStream.range(0, 8)
                .<Callable<DocumentJobs.Submission>>mapToObj(i -> () -> jobs.submit("same", "text/plain", INPUT))
                .toList();

        try (var pool = Executors.newFixedThreadPool(8)) {
            var results = pool.invokeAll(submissions);
            var created = results.stream().map(DocumentJobsTest::value).toList();
            assertThat(created).filteredOn(DocumentJobs.Submission::created).hasSize(1);
            assertThat(created).extracting(result -> result.job().id()).containsOnly(created.getFirst().job().id());
        }
    }

    @Test
    void changedPayloadIsRejectedAndByteLimitIsEnforced() throws Exception {
        mvc.perform(post("/jobs").contentType("text/plain").header("Idempotency-Key", "same").content(INPUT))
                .andExpect(status().isAccepted());
        mvc.perform(post("/jobs").contentType("text/plain").header("Idempotency-Key", "same").content(INPUT))
                .andExpect(status().isOk());
        mvc.perform(post("/jobs").contentType("text/plain").header("Idempotency-Key", "same").content("changed"))
                .andExpect(status().isConflict());
        mvc.perform(post("/jobs").contentType("text/plain").header("Idempotency-Key", "oversize")
                        .content(new byte[DocumentProcessor.MAX_INPUT_BYTES + 1]))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void expiredWorkersCannotCommitBeforeOrAfterTheNextClaim() {
        var id = jobs.submit("retry", "text/plain", INPUT).job().id();
        var first = jobs.claim().orElseThrow();
        expire(id);
        assertThat(jobs.complete(first, OUTPUT)).isFalse();

        var second = jobs.claim().orElseThrow();
        assertThat(second.attempt()).isEqualTo(2);
        assertThat(jobs.complete(first, OUTPUT)).isFalse();
        assertThat(jobs.complete(second, OUTPUT)).isTrue();
        assertThat(jobs.complete(second, OUTPUT)).isFalse();

        var result = jobs.find(id).orElseThrow();
        assertThat(result.status()).isEqualTo("SUCCEEDED");
        assertThat(result.result()).isEqualTo(OUTPUT);
        assertThat(resultCount(id)).isEqualTo(1);
    }

    @Test
    void failedResultInsertRollsBackJobCompletion() {
        var id = jobs.submit("rollback", "text/plain", INPUT).job().id();
        var claim = jobs.claim().orElseThrow();
        var invalid = new DocumentProcessor.Output("invalid", -1, 7, null);

        assertThatThrownBy(() -> jobs.complete(claim, invalid)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jobs.find(id).orElseThrow().status()).isEqualTo("PROCESSING");
        assertThat(resultCount(id)).isZero();
        assertThat(jobs.complete(claim, OUTPUT)).isTrue();
    }

    @Test
    void crashedFinalAttemptEventuallyBecomesTerminal() {
        var id = jobs.submit("exhausted", "text/plain", INPUT).job().id();
        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(jobs.claim().orElseThrow().attempt()).isEqualTo(attempt);
            expire(id);
        }
        jobs.failExpiredFinalAttempts();
        var job = jobs.find(id).orElseThrow();
        assertThat(job.status()).isEqualTo("FAILED");
        assertThat(job.errorCode()).isEqualTo("ATTEMPTS_EXHAUSTED");
        assertThat(resultCount(id)).isZero();
    }

    private void expire(UUID id) {
        jdbc.update("UPDATE document_jobs SET lease_until = clock_timestamp() - interval '1 second' WHERE id = ?", id);
    }

    private int resultCount(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM document_results WHERE job_id = ?", Integer.class, id);
    }

    private static DocumentJobs.Submission value(Future<DocumentJobs.Submission> result) {
        try {
            return result.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        } catch (java.util.concurrent.ExecutionException failure) {
            throw new AssertionError(failure.getCause());
        }
    }
}
