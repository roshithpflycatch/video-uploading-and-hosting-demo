-- Schema owned by video-api (Flyway). The transcoder shares the same database and
-- relies on this schema; it never runs migrations itself.

CREATE TABLE video (
    id                uuid PRIMARY KEY,
    owner             varchar(64)      NOT NULL,
    title             varchar(255)     NOT NULL,
    original_filename varchar(255),
    content_type      varchar(127),
    status            varchar(16)      NOT NULL,
    raw_key           varchar(512),                 -- key inside the RAW bucket
    hls_path          varchar(512),                 -- key prefix inside the HLS bucket, e.g. "<id>/v1/"
    duration_sec      double precision,
    size_bytes        bigint           NOT NULL,
    file_fingerprint  varchar(512),
    upload_id         varchar(512),                 -- S3 multipart upload id (null once completed/aborted)
    part_size         integer          NOT NULL,
    width             integer,
    height            integer,
    ready_at          timestamptz,
    raw_deleted_at    timestamptz,
    created_at        timestamptz      NOT NULL DEFAULT now(),
    updated_at        timestamptz      NOT NULL DEFAULT now(),
    CONSTRAINT video_status_chk CHECK (status IN
        ('INITIATED','UPLOADING','UPLOADED','PROCESSING','READY','FAILED','ABANDONED'))
);
CREATE INDEX idx_video_owner_created ON video (owner, created_at DESC);
CREATE INDEX idx_video_status_updated ON video (status, updated_at);

CREATE TABLE rendition (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    video_id   uuid        NOT NULL REFERENCES video (id) ON DELETE CASCADE,
    name       varchar(32) NOT NULL,                -- 360p / 720p / 1080p
    resolution varchar(16) NOT NULL,                -- WIDTHxHEIGHT
    bandwidth  integer     NOT NULL,                -- bits per second advertised in master.m3u8
    CONSTRAINT uq_rendition_video_name UNIQUE (video_id, name)
);

CREATE TABLE transcode_job (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    video_id   uuid        NOT NULL REFERENCES video (id) ON DELETE CASCADE,
    status     varchar(16) NOT NULL DEFAULT 'QUEUED',   -- QUEUED | RUNNING | DONE | FAILED
    attempts   integer     NOT NULL DEFAULT 0,
    last_error text,
    locked_at  timestamptz,                              -- lease heartbeat of the running worker
    locked_by  varchar(128),
    run_after  timestamptz NOT NULL DEFAULT now(),       -- retry backoff
    progress   integer     NOT NULL DEFAULT 0,           -- 0..100, for the UI
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT job_status_chk CHECK (status IN ('QUEUED','RUNNING','DONE','FAILED'))
);
CREATE INDEX idx_job_claim ON transcode_job (status, run_after, created_at);
-- A video can have at most one active job (guards against double enqueue).
CREATE UNIQUE INDEX uq_job_active_per_video ON transcode_job (video_id) WHERE status IN ('QUEUED', 'RUNNING');
