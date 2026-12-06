package dev.gamewatch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Service
class WatchQueries {
    private static final String ALERTS = """
            SELECT a.id,a.game_id,o.title,a.rule,a.state,j.observed_ms,j.source_kind,a.previous_batch,a.current_batch
            FROM watch_alerts a
            JOIN watch_observations o ON o.batch_id=a.current_batch AND o.game_id=a.game_id
            JOIN watch_jobs j ON j.id=a.current_batch
            """;
    private static final String SNAPSHOTS = """
            SELECT o.batch_id,j.label,j.observed_ms,j.source_kind,o.rating,o.review_count,o.tags
            FROM watch_observations o JOIN watch_jobs j ON j.id=o.batch_id
            """;
    private static final RowMapper<Alert> ALERT = (r, row) -> new Alert(r.getLong("id"),
            r.getLong("game_id"), r.getString("title"), r.getString("rule"), r.getString("state"),
            Instant.ofEpochMilli(r.getLong("observed_ms")), r.getString("source_kind"));
    private static final TypeReference<List<String>> TAG_LIST = new TypeReference<>() {};
    private final JdbcTemplate db;
    private final JsonMapper json;
    private final WatchWorkspace workspace;

    WatchQueries(JdbcTemplate db, JsonMapper json, WatchWorkspace workspace) {
        this.db = db;
        this.json = json;
        this.workspace = workspace;
    }

    record Overview(WatchWorkspace.Mode workspace, int games, int batches, int openAlerts,
                    int reviewedAlerts, int failedJobs) {}
    record Alert(long id, long gameId, String title, String rule, String state, Instant asOf, String sourceKind) {}
    record Snapshot(String batchId, String label, Instant asOf, String sourceKind, BigDecimal rating,
                    Long reviewCount, List<String> tags, boolean tagsKnown) {}
    record Review(String reviewer, String note, Instant reviewedAt) {}
    record Detail(Alert alert, Snapshot previous, Snapshot current, Review review) {}
    private record EvidencePair(Alert alert, String previous, String current) {}

    Overview overview() {
        return db.queryForObject("""
                SELECT (SELECT COUNT(*) FROM watch_latest),(SELECT COUNT(*) FROM watch_batches),
                       (SELECT COUNT(*) FROM watch_alerts WHERE state='OPEN'),
                       (SELECT COUNT(*) FROM watch_alerts WHERE state='REVIEWED'),
                       (SELECT COUNT(*) FROM watch_jobs WHERE status='FAILED')
                """, (r, row) -> new Overview(workspace.mode(), r.getInt(1), r.getInt(2), r.getInt(3),
                r.getInt(4), r.getInt(5)));
    }

    List<Alert> alerts(String filter) {
        return alerts(filter, null, null);
    }

    List<Alert> alerts(String filter, Instant before, Long beforeId) {
        String state = filter.toUpperCase(Locale.ROOT);
        var sql = new StringBuilder(ALERTS + " WHERE 1=1");
        var args = new ArrayList<>();
        if (state.equals("OPEN") || state.equals("REVIEWED")) {
            sql.append(" AND a.state=?");
            args.add(state);
        } else if (!state.equals("ALL")) {
            throw WatchError.invalid("请选择待复核、已复核或全部告警。");
        }
        if ((before == null) != (beforeId == null) || (beforeId != null && beforeId < 1)) {
            throw WatchError.invalid("分页参数需要同时给出最后一条告警的时间和编号。");
        }
        if (before != null) {
            long millis;
            try {
                millis = before.toEpochMilli();
            } catch (ArithmeticException invalid) {
                throw WatchError.invalid("分页时点超出范围。");
            }
            sql.append(" AND (j.observed_ms<? OR (j.observed_ms=? AND a.id<?))");
            args.add(millis);
            args.add(millis);
            args.add(beforeId);
        }
        sql.append(" ORDER BY j.observed_ms DESC,a.id DESC LIMIT 100");
        return db.query(sql.toString(), ALERT, args.toArray());
    }

    @Transactional(readOnly = true)
    public Detail detail(long id) {
        List<EvidencePair> matches = db.query(ALERTS + " WHERE a.id=?", (r, row) ->
                new EvidencePair(ALERT.mapRow(r, row), r.getString("previous_batch"), r.getString("current_batch")), id);
        if (matches.isEmpty()) {
            throw WatchError.notFound("未找到这个告警。");
        }
        var pair = matches.get(0);
        long game = pair.alert().gameId();
        return new Detail(pair.alert(), snapshot(game, pair.previous()), snapshot(game, pair.current()), readReview(id));
    }

    List<Snapshot> timeline(long gameId) {
        var snapshots = db.query(SNAPSHOTS + " WHERE o.game_id=? ORDER BY j.observed_ms DESC LIMIT 40",
                this::readSnapshot, gameId);
        if (snapshots.isEmpty()) {
            throw WatchError.notFound("该游戏暂无快照。");
        }
        return snapshots;
    }

    @Transactional
    public Detail review(long id, String submittedReviewer, String submittedNote) {
        String reviewer = submittedReviewer == null ? "" : submittedReviewer.strip();
        String note = submittedNote == null ? "" : submittedNote.strip();
        if (reviewer.isEmpty() || reviewer.length() > 60 || note.length() > 500) {
            throw WatchError.invalid("复核人须为 1 至 60 个字符，备注最多 500 个字符。");
        }
        if (db.queryForList("SELECT id FROM watch_alerts WHERE id=? FOR UPDATE", Long.class, id).isEmpty()) {
            throw WatchError.notFound("未找到这个告警。");
        }
        Review existing = readReview(id);
        if (existing != null) {
            if (existing.reviewer().equals(reviewer) && existing.note().equals(note)) {
                return detail(id);
            }
            throw WatchError.conflict("此告警已复核，不能覆盖原有的复核记录。");
        }
        db.update("INSERT INTO watch_reviews(alert_id,reviewer,note,reviewed_ms) VALUES(?,?,?,?)",
                id, reviewer, note, System.currentTimeMillis());
        db.update("UPDATE watch_alerts SET state='REVIEWED' WHERE id=?", id);
        return detail(id);
    }

    private Snapshot snapshot(long gameId, String batch) {
        return db.queryForObject(SNAPSHOTS + " WHERE o.game_id=? AND o.batch_id=?", this::readSnapshot, gameId, batch);
    }

    private Snapshot readSnapshot(java.sql.ResultSet r, int row) throws java.sql.SQLException {
        String tags = r.getString("tags");
        return new Snapshot(r.getString("batch_id"), r.getString("label"),
                Instant.ofEpochMilli(r.getLong("observed_ms")), r.getString("source_kind"), r.getBigDecimal("rating"),
                r.getObject("review_count", Long.class), tags == null ? List.of() : json.readValue(tags, TAG_LIST), tags != null);
    }

    private Review readReview(long alert) {
        var rows = db.query("SELECT reviewer,note,reviewed_ms FROM watch_reviews WHERE alert_id=?",
                (r, row) -> new Review(r.getString(1), r.getString(2), Instant.ofEpochMilli(r.getLong(3))), alert);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
