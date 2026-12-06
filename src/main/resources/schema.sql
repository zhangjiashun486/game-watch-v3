CREATE TABLE IF NOT EXISTS watch_workspace (
    id INT PRIMARY KEY,
    mode VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    CHECK (id=1),
    CHECK (mode IN ('LIVE','REPLAY'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS watch_publish_lock (
    id INT PRIMARY KEY
) ENGINE=InnoDB;
INSERT INTO watch_publish_lock (id) VALUES (1) ON DUPLICATE KEY UPDATE id=id;

CREATE TABLE IF NOT EXISTS watch_jobs (
    id CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    label VARCHAR(120) NOT NULL,
    filename VARCHAR(255) NOT NULL,
    source_kind VARCHAR(12) CHARACTER SET ascii NOT NULL,
    sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    observed_ms BIGINT NOT NULL,
    submitted_ms BIGINT NOT NULL,
    status VARCHAR(10) CHARACTER SET ascii NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    started_ms BIGINT,
    run_token CHAR(36) CHARACTER SET ascii,
    error VARCHAR(500),
    UNIQUE KEY uq_ingest_request (observed_ms,sha,source_kind),
    KEY ix_ingest_queue (status,submitted_ms,id),
    CHECK (source_kind IN ('SOURCE','SIMULATED')),
    CHECK (status IN ('QUEUED','RUNNING','APPLIED','FAILED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS watch_batches (
    id CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    observed_ms BIGINT NOT NULL UNIQUE,
    rows_total INT NOT NULL DEFAULT 0,
    accepted INT NOT NULL DEFAULT 0,
    duplicates INT NOT NULL DEFAULT 0,
    rejected INT NOT NULL DEFAULT 0,
    late_games INT NOT NULL DEFAULT 0,
    created_alerts INT NOT NULL DEFAULT 0,
    FOREIGN KEY (id) REFERENCES watch_jobs(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS watch_observations (
    batch_id CHAR(36) CHARACTER SET ascii NOT NULL,
    game_id BIGINT NOT NULL,
    title VARCHAR(255) NOT NULL,
    rating DECIMAL(6,4),
    review_count BIGINT,
    tags JSON,
    PRIMARY KEY (batch_id,game_id),
    KEY ix_game_timeline (game_id,batch_id),
    FOREIGN KEY (batch_id) REFERENCES watch_batches(id),
    CHECK (game_id BETWEEN 1 AND 9007199254740991),
    CHECK (rating IS NULL OR rating BETWEEN 0 AND 10),
    CHECK (review_count BETWEEN 0 AND 1000000000000)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS watch_rejects (
    batch_id CHAR(36) CHARACTER SET ascii NOT NULL,
    line_no INT NOT NULL,
    reason VARCHAR(64) NOT NULL,
    PRIMARY KEY (batch_id,line_no),
    FOREIGN KEY (batch_id) REFERENCES watch_batches(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS watch_latest (
    game_id BIGINT PRIMARY KEY,
    batch_id CHAR(36) CHARACTER SET ascii NOT NULL,
    observed_ms BIGINT NOT NULL,
    FOREIGN KEY (batch_id,game_id) REFERENCES watch_observations(batch_id,game_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS watch_alerts (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    game_id BIGINT NOT NULL,
    previous_batch CHAR(36) CHARACTER SET ascii NOT NULL,
    current_batch CHAR(36) CHARACTER SET ascii NOT NULL,
    rule VARCHAR(20) CHARACTER SET ascii NOT NULL,
    state VARCHAR(10) CHARACTER SET ascii NOT NULL DEFAULT 'OPEN',
    UNIQUE KEY uq_alert (current_batch,game_id,rule),
    KEY ix_alert_state (state,id),
    FOREIGN KEY (previous_batch,game_id) REFERENCES watch_observations(batch_id,game_id),
    FOREIGN KEY (current_batch,game_id) REFERENCES watch_observations(batch_id,game_id),
    CHECK (rule IN ('RATING_DROP','REVIEW_SURGE','TAGS_CHANGED')),
    CHECK (state IN ('OPEN','REVIEWED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS watch_reviews (
    alert_id BIGINT PRIMARY KEY,
    reviewer VARCHAR(60) NOT NULL,
    note VARCHAR(500) NOT NULL,
    reviewed_ms BIGINT NOT NULL,
    FOREIGN KEY (alert_id) REFERENCES watch_alerts(id)
) ENGINE=InnoDB;
