CREATE TABLE execution_reservations (
    id text PRIMARY KEY CHECK (length(id) > 0),
    job_id text NOT NULL REFERENCES extraction_jobs(id),
    acquisition_key text NOT NULL CHECK (length(acquisition_key) > 0),
    executor_id text NOT NULL CHECK (length(executor_id) > 0),
    source_bucket text NOT NULL,
    source_key text NOT NULL,
    source_version_id text,
    destination_bucket text NOT NULL,
    destination_key text NOT NULL,
    destination_version_id text,
    created_at timestamptz NOT NULL,
    lease_expires_at timestamptz NOT NULL,
    UNIQUE (job_id, acquisition_key),
    UNIQUE (job_id, id),
    UNIQUE (destination_bucket, destination_key),
    CHECK (lease_expires_at > created_at),
    CHECK (source_bucket <> destination_bucket OR source_key <> destination_key)
);

ALTER TABLE extraction_jobs ADD COLUMN current_attempt_id text;
ALTER TABLE extraction_jobs ADD CONSTRAINT extraction_jobs_current_attempt_fk
    FOREIGN KEY (id, current_attempt_id) REFERENCES execution_reservations(job_id, id);
