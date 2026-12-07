ALTER TABLE extraction_dispatch_intents
    ADD COLUMN context_version integer,
    ADD COLUMN correlation_id text,
    ADD COLUMN journal_id text,
    ADD COLUMN session_id text,
    ADD COLUMN traceparent text,
    ADD COLUMN tracestate text,
    ADD COLUMN available_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ADD COLUMN claim_token uuid,
    ADD COLUMN lease_until timestamptz,
    ADD COLUMN delivery_attempts bigint NOT NULL DEFAULT 0 CHECK (delivery_attempts >= 0),
    ADD COLUMN published_at timestamptz,
    ADD COLUMN last_failure text CHECK (last_failure IN ('NOT_SENT', 'UNROUTABLE', 'REJECTED', 'UNKNOWN')),
    ADD CONSTRAINT extraction_dispatch_context_check CHECK (
        (context_version IS NULL AND correlation_id IS NULL AND journal_id IS NULL AND session_id IS NULL
            AND traceparent IS NULL AND tracestate IS NULL)
        OR
        (context_version IS NOT NULL AND context_version = 1
            AND correlation_id IS NOT NULL
            AND correlation_id !~ U&'[\0001-\001F\007F-\009F]'
            AND correlation_id !~ U&'^[\0020\00A0\1680\2000-\200A\2028\2029\202F\205F\3000]*$'
            AND journal_id IS NOT NULL
            AND journal_id !~ U&'[\0001-\001F\007F-\009F]'
            AND journal_id !~ U&'^[\0020\00A0\1680\2000-\200A\2028\2029\202F\205F\3000]*$'
            AND session_id IS NOT NULL
            AND session_id !~ U&'[\0001-\001F\007F-\009F]'
            AND session_id !~ U&'^[\0020\00A0\1680\2000-\200A\2028\2029\202F\205F\3000]*$'
            AND (traceparent IS NULL OR (
                traceparent ~ '^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$'
                AND substring(traceparent FROM 4 FOR 32) <> repeat('0', 32)
                AND substring(traceparent FROM 37 FOR 16) <> repeat('0', 16)
            ))
            AND (tracestate IS NULL OR (traceparent IS NOT NULL
                AND length(tracestate) BETWEEN 1 AND 512 AND length(btrim(tracestate)) > 0
                AND tracestate ~ '^[ -~]+$')))
    ),
    ADD CONSTRAINT extraction_dispatch_claim_check CHECK (
        (claim_token IS NULL AND lease_until IS NULL) OR
        (claim_token IS NOT NULL AND lease_until IS NOT NULL)
    ),
    ADD CONSTRAINT extraction_dispatch_published_check CHECK (
        published_at IS NULL OR (claim_token IS NULL AND lease_until IS NULL AND last_failure IS NULL)
    );

CREATE INDEX extraction_dispatch_ready_idx
    ON extraction_dispatch_intents (available_at, created_at_seconds, created_at_nanos, message_id)
    WHERE context_version = 1 AND published_at IS NULL;
