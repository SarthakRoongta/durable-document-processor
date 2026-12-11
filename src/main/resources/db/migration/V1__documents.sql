CREATE TABLE document_jobs (
    id uuid PRIMARY KEY,
    idempotency_key varchar(128) NOT NULL UNIQUE,
    content_type text NOT NULL,
    input_sha256 char(64) NOT NULL,
    input_bytes bytea NOT NULL,
    status text NOT NULL DEFAULT 'QUEUED'
        CHECK (status IN ('QUEUED', 'PROCESSING', 'SUCCEEDED', 'FAILED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    error_code text,
    CHECK ((status = 'PROCESSING') = (lease_until IS NOT NULL)),
    CHECK ((status IN ('SUCCEEDED', 'FAILED')) = (finished_at IS NOT NULL))
);

CREATE INDEX document_jobs_queued_idx ON document_jobs (available_at, created_at)
    WHERE status = 'QUEUED';
CREATE INDEX document_jobs_leased_idx ON document_jobs (lease_until)
    WHERE status = 'PROCESSING';

CREATE TABLE document_results (
    job_id uuid PRIMARY KEY REFERENCES document_jobs (id),
    extracted_text text NOT NULL,
    word_count integer NOT NULL CHECK (word_count >= 0),
    character_count integer NOT NULL CHECK (character_count >= 0),
    page_count integer CHECK (page_count > 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
