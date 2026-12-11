package com.sarthakroongta.documents;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class DocumentJobs {
    private final JdbcTemplate jdbc;
    private final ProcessorSettings settings;

    DocumentJobs(JdbcTemplate jdbc, ProcessorSettings settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    @Transactional
    public Submission submit(String key, String contentType, byte[] content) {
        String digest = digest(content);
        UUID proposedId = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO document_jobs (id, idempotency_key, content_type, input_sha256, input_bytes)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (idempotency_key) DO NOTHING
                """, proposedId, key, contentType, digest, content);

        // A separate statement sees the winner after its concurrent insert commits.
        UUID id = jdbc.queryForObject("""
                SELECT id, content_type, input_sha256
                FROM document_jobs WHERE idempotency_key = ?
                """, (rs, row) -> {
            if (!contentType.equals(rs.getString("content_type"))
                    || !digest.equals(rs.getString("input_sha256"))) {
                throw new ConflictingSubmission();
            }
            return rs.getObject("id", UUID.class);
        }, key);
        return new Submission(find(id).orElseThrow(), inserted == 1);
    }

    Optional<JobView> find(UUID id) {
        return jdbc.query("""
                SELECT j.id, j.status, j.attempts, j.input_sha256, j.error_code,
                       j.created_at, j.finished_at, r.job_id AS result_id,
                       r.extracted_text, r.word_count, r.character_count, r.page_count
                FROM document_jobs j LEFT JOIN document_results r ON r.job_id = j.id
                WHERE j.id = ?
                """, (rs, row) -> {
            var output = rs.getObject("result_id") == null ? null : new DocumentProcessor.Output(
                    rs.getString("extracted_text"), rs.getInt("word_count"),
                    rs.getInt("character_count"), rs.getObject("page_count", Integer.class));
            return new JobView(rs.getObject("id", UUID.class), rs.getString("status"),
                    rs.getInt("attempts"), rs.getString("input_sha256"), rs.getString("error_code"),
                    time(rs, "created_at"), time(rs, "finished_at"), output);
        }, id).stream().findFirst();
    }

    Optional<Claim> claim() {
        return jdbc.query("""
                WITH next_job AS (
                    SELECT id FROM document_jobs
                    WHERE attempts < ?
                      AND ((status = 'QUEUED' AND available_at <= clock_timestamp())
                        OR (status = 'PROCESSING' AND lease_until <= clock_timestamp()))
                    ORDER BY created_at, id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE document_jobs j
                SET status = 'PROCESSING', attempts = j.attempts + 1, error_code = NULL,
                    lease_until = clock_timestamp() + ? * interval '1 millisecond'
                FROM next_job WHERE j.id = next_job.id
                RETURNING j.id, j.attempts, j.content_type, j.input_bytes
                """, (rs, row) -> new Claim(rs.getObject("id", UUID.class), rs.getInt("attempts"),
                rs.getString("content_type"), rs.getBytes("input_bytes")),
                settings.maxAttempts(), settings.lease().toMillis()).stream().findFirst();
    }

    @Transactional
    public boolean complete(Claim claim, DocumentProcessor.Output output) {
        int updated = jdbc.update("""
                UPDATE document_jobs
                SET status = 'SUCCEEDED', lease_until = NULL, finished_at = clock_timestamp()
                WHERE id = ? AND status = 'PROCESSING' AND attempts = ? AND lease_until > clock_timestamp()
                """, claim.jobId(), claim.attempt());
        if (updated == 0) {
            return false;
        }
        // The status and the single result become visible together when this transaction commits.
        jdbc.update("""
                INSERT INTO document_results (job_id, extracted_text, word_count, character_count, page_count)
                VALUES (?, ?, ?, ?, ?)
                """, claim.jobId(), output.text(), output.wordCount(), output.characterCount(),
                output.pageCount());
        return true;
    }

    void fail(Claim claim, String errorCode, boolean permanent) {
        boolean terminal = permanent || claim.attempt() >= settings.maxAttempts();
        jdbc.update("""
                UPDATE document_jobs
                SET status = ?, lease_until = NULL, error_code = ?,
                    available_at = clock_timestamp() + ? * interval '1 second',
                    finished_at = CASE WHEN ? THEN clock_timestamp() ELSE NULL END
                WHERE id = ? AND status = 'PROCESSING' AND attempts = ? AND lease_until > clock_timestamp()
                """, terminal ? "FAILED" : "QUEUED", errorCode, 2 * claim.attempt(), terminal,
                claim.jobId(), claim.attempt());
    }

    void failExpiredFinalAttempts() {
        jdbc.update("""
                UPDATE document_jobs
                SET status = 'FAILED', lease_until = NULL, finished_at = clock_timestamp(),
                    error_code = 'ATTEMPTS_EXHAUSTED'
                WHERE status = 'PROCESSING' AND lease_until <= clock_timestamp() AND attempts >= ?
                """, settings.maxAttempts());
    }

    private static Instant time(ResultSet rs, String column) throws SQLException {
        var instant = rs.getObject(column, OffsetDateTime.class);
        return instant == null ? null : instant.toInstant();
    }

    private static String digest(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    record Submission(JobView job, boolean created) {}
    record Claim(UUID jobId, int attempt, String contentType, byte[] input) {}
    record JobView(UUID id, String status, int attempts, String inputSha256, String errorCode,
                   Instant createdAt, Instant finishedAt, DocumentProcessor.Output result) {}
    static final class ConflictingSubmission extends RuntimeException {}
}
