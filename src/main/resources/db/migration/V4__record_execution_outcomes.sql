CREATE TABLE execution_outcomes (
    attempt_id text PRIMARY KEY,
    job_id text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('completed', 'failed')),
    recorded_at timestamptz NOT NULL,
    result_video_id text,
    archive_bucket text,
    archive_key text,
    archive_version_id text,
    frame_count bigint,
    archive_size_bytes bigint,
    duration_seconds bigint,
    duration_nanos integer,
    failure_code text,
    failure_message text,
    FOREIGN KEY (job_id, attempt_id) REFERENCES execution_reservations(job_id, id),
    CHECK (
        (kind = 'completed' AND result_video_id IS NOT NULL AND length(result_video_id) > 0
            AND archive_bucket IS NOT NULL AND length(archive_bucket) > 0
            AND archive_key IS NOT NULL AND length(archive_key) > 0
            AND frame_count IS NOT NULL AND frame_count > 0
            AND archive_size_bytes IS NOT NULL AND archive_size_bytes > 0
            AND duration_seconds IS NOT NULL AND duration_seconds >= 0
            AND duration_nanos IS NOT NULL AND duration_nanos BETWEEN 0 AND 999999999
            AND failure_code IS NULL AND failure_message IS NULL)
        OR (kind = 'failed' AND failure_code IS NOT NULL AND length(failure_code) > 0
            AND failure_message IS NOT NULL AND length(failure_message) > 0
            AND result_video_id IS NULL AND archive_bucket IS NULL AND archive_key IS NULL
            AND archive_version_id IS NULL AND frame_count IS NULL AND archive_size_bytes IS NULL
            AND duration_seconds IS NULL AND duration_nanos IS NULL)
    )
);

CREATE UNIQUE INDEX execution_outcomes_completed_job ON execution_outcomes(job_id) WHERE kind = 'completed';
