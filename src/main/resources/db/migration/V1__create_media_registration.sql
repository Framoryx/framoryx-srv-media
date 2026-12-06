CREATE TABLE media_videos (
    id text PRIMARY KEY,
    owner_id text NOT NULL,
    source_bucket text NOT NULL,
    source_key text NOT NULL,
    source_version_id text,
    uploaded_at_seconds bigint NOT NULL,
    uploaded_at_nanos integer NOT NULL CHECK (uploaded_at_nanos BETWEEN 0 AND 999999999),
    retention_seconds bigint NOT NULL CHECK (retention_seconds >= 0),
    retention_nanos integer NOT NULL CHECK (retention_nanos BETWEEN 0 AND 999999999)
);

CREATE TABLE extraction_jobs (
    id text PRIMARY KEY,
    video_id text NOT NULL REFERENCES media_videos(id),
    requested_by text NOT NULL,
    requested_at_seconds bigint NOT NULL,
    requested_at_nanos integer NOT NULL CHECK (requested_at_nanos BETWEEN 0 AND 999999999),
    mode text NOT NULL CHECK (mode IN ('sampling', 'all_frames')),
    image_format text NOT NULL CHECK (image_format IN ('png', 'jpeg')),
    frame_interval_seconds bigint NOT NULL CHECK (frame_interval_seconds >= 0),
    frame_interval_nanos integer NOT NULL CHECK (frame_interval_nanos BETWEEN 0 AND 999999999),
    CHECK (
        (mode = 'sampling' AND (frame_interval_seconds > 0 OR frame_interval_nanos > 0)) OR
        (mode = 'all_frames' AND frame_interval_seconds = 0 AND frame_interval_nanos = 0)
    )
);
CREATE INDEX extraction_jobs_video_id_idx ON extraction_jobs(video_id);

CREATE TABLE extraction_segments (
    job_id text NOT NULL REFERENCES extraction_jobs(id),
    position integer NOT NULL CHECK (position >= 0),
    start_seconds bigint NOT NULL CHECK (start_seconds >= 0),
    start_nanos integer NOT NULL CHECK (start_nanos BETWEEN 0 AND 999999999),
    end_seconds bigint NOT NULL CHECK (end_seconds >= 0),
    end_nanos integer NOT NULL CHECK (end_nanos BETWEEN 0 AND 999999999),
    PRIMARY KEY (job_id, position),
    CHECK ((end_seconds, end_nanos) > (start_seconds, start_nanos))
);

CREATE TABLE extraction_dispatch_intents (
    message_id text PRIMARY KEY CHECK (octet_length(message_id) BETWEEN 1 AND 255),
    job_id text NOT NULL REFERENCES extraction_jobs(id),
    created_at_seconds bigint NOT NULL,
    created_at_nanos integer NOT NULL CHECK (created_at_nanos BETWEEN 0 AND 999999999)
);
CREATE INDEX extraction_dispatch_intents_job_id_idx ON extraction_dispatch_intents(job_id);
