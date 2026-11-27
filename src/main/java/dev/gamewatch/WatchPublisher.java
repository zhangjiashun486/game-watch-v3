package dev.gamewatch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;

@Component
class WatchPublisher {
    private static final String RULE_INSERT = """
            INSERT INTO watch_alerts(game_id,previous_batch,current_batch,rule)
            SELECT n.game_id,p.batch_id,n.batch_id,?
            FROM watch_observations n
            JOIN watch_latest l ON l.game_id=n.game_id
            JOIN watch_observations p ON p.batch_id=l.batch_id AND p.game_id=l.game_id
            WHERE n.batch_id=? AND l.observed_ms<? AND
            """;
    private final JdbcTemplate db;
    private final WatchRows rows;
    private final WatchJobs jobs;

    WatchPublisher(JdbcTemplate db, WatchRows rows, WatchJobs jobs) {
        this.db = db;
        this.rows = rows;
        this.jobs = jobs;
    }

    @Transactional(rollbackFor = IOException.class)
    public void publish(WatchJobs.Claim claim) throws IOException {
        db.queryForObject("SELECT id FROM watch_publish_lock WHERE id=1 FOR UPDATE", Integer.class);
        var job = claim.job();
        String batch = job.id();
        var held = db.queryForList("""
                SELECT id FROM watch_jobs
                WHERE id=? AND status='RUNNING' AND run_token=? FOR UPDATE
                """, String.class, batch, claim.token());
        if (held.isEmpty()) {
            return;
        }
        long at = job.asOf().toEpochMilli();
        if (db.queryForObject("SELECT COUNT(*) FROM watch_batches WHERE observed_ms=?", Integer.class, at) != 0) {
            throw WatchError.conflict("这个时点已有其他快照，请核对数据后使用不同的时点。");
        }
        db.update("INSERT INTO watch_batches(id,observed_ms) VALUES(?,?)", batch, at);
        WatchRows.Counts counts = rows.load(batch, job.sha256(), jobs.objectPath(job.sha256()));
        int late = db.queryForObject("""
                SELECT COUNT(*) FROM watch_observations n JOIN watch_latest l ON l.game_id=n.game_id
                WHERE n.batch_id=? AND l.observed_ms>?
                """, Integer.class, batch, at);
        int alerts = db.update(RULE_INSERT + " n.rating IS NOT NULL AND p.rating-n.rating>=0.50",
                "RATING_DROP", batch, at);
        alerts += db.update(RULE_INSERT + " n.review_count-p.review_count>=20", "REVIEW_SURGE", batch, at);
        alerts += db.update(RULE_INSERT + " n.tags IS NOT NULL AND p.tags IS NOT NULL AND n.tags<>p.tags",
                "TAGS_CHANGED", batch, at);
        db.update("""
                UPDATE watch_latest l JOIN watch_observations n ON n.game_id=l.game_id AND n.batch_id=?
                SET l.batch_id=n.batch_id,l.observed_ms=? WHERE l.observed_ms<?
                """, batch, at, at);
        db.update("""
                INSERT INTO watch_latest(game_id,batch_id,observed_ms)
                SELECT n.game_id,n.batch_id,? FROM watch_observations n
                LEFT JOIN watch_latest l ON l.game_id=n.game_id
                WHERE n.batch_id=? AND l.game_id IS NULL
                """, at, batch);
        db.update("""
                UPDATE watch_batches SET rows_total=?,accepted=?,duplicates=?,rejected=?,late_games=?,created_alerts=?
                WHERE id=?
                """, counts.total(), counts.accepted(), counts.duplicates(), counts.rejected(), late, alerts, batch);
        int changed = db.update("""
                UPDATE watch_jobs SET status='APPLIED',run_token=NULL,error=NULL
                WHERE id=? AND run_token=? AND status='RUNNING'
                """, batch, claim.token());
        if (changed != 1) {
            throw new IllegalStateException("Import job lost its claim");
        }
    }
}
