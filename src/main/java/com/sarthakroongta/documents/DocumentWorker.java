package com.sarthakroongta.documents;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "processor.role", havingValue = "worker")
class DocumentWorker {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentWorker.class);
    private final DocumentJobs jobs;
    private final DocumentProcessor processor;
    private final ProcessorSettings settings;

    DocumentWorker(DocumentJobs jobs, DocumentProcessor processor, ProcessorSettings settings) {
        this.jobs = jobs;
        this.processor = processor;
        this.settings = settings;
    }

    @Scheduled(fixedDelayString = "${processor.poll-delay}")
    void poll() {
        try {
            jobs.failExpiredFinalAttempts();
            jobs.claim().ifPresent(this::process);
        } catch (DataAccessException unavailable) {
            LOG.warn("Database operation failed; any outstanding lease remains recoverable");
        }
    }

    private void process(DocumentJobs.Claim claim) {
        LOG.info("Claimed job {} on attempt {}", claim.jobId(), claim.attempt());
        DocumentProcessor.Output output;
        try {
            if (claim.attempt() == 1 && !settings.demoFirstAttemptDelay().isZero()) {
                Thread.sleep(settings.demoFirstAttemptDelay());
            }
            output = processor.process(claim.contentType(), claim.input());
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            return;
        } catch (DocumentProcessor.RejectedDocument invalid) {
            jobs.fail(claim, invalid.getMessage(), true);
            LOG.info("Rejected job {} ({})", claim.jobId(), invalid.getMessage());
            return;
        } catch (RuntimeException failure) {
            jobs.fail(claim, "PROCESSING_ERROR", false);
            LOG.warn("Processing failed for job {} on attempt {} ({})",
                    claim.jobId(), claim.attempt(), failure.getClass().getSimpleName());
            return;
        }
        if (jobs.complete(claim, output)) {
            LOG.info("Committed output for job {} on attempt {}", claim.jobId(), claim.attempt());
        } else {
            LOG.info("Discarded expired result for job {} on attempt {}", claim.jobId(), claim.attempt());
        }
    }
}
