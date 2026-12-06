package dev.gamewatch;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
class WatchJobs {
    private static final long BYTE_LIMIT = 250L * 1024 * 1024;
    private static final Instant MIN_DATE = Instant.parse("2000-01-01T00:00:00Z");
    private static final Instant MAX_DATE = Instant.parse("2100-01-01T00:00:00Z");
    private static final String READ = """
            SELECT j.id,j.label,j.filename,j.source_kind,j.sha,j.observed_ms,j.submitted_ms,j.status,
                   j.attempts,j.error,b.rows_total,b.accepted,b.duplicates,b.rejected,b.late_games,b.created_alerts
            FROM watch_jobs j LEFT JOIN watch_batches b ON b.id=j.id
            """;
    private static final RowMapper<Job> JOB = (rs, row) -> new Job(rs.getString("id"), rs.getString("label"),
            rs.getString("filename"), rs.getString("source_kind"), rs.getString("sha"),
            Instant.ofEpochMilli(rs.getLong("observed_ms")), Instant.ofEpochMilli(rs.getLong("submitted_ms")),
            rs.getString("status"), rs.getInt("attempts"), rs.getString("error"),
            rs.getInt("rows_total"), rs.getInt("accepted"), rs.getInt("duplicates"),
            rs.getInt("rejected"), rs.getInt("late_games"), rs.getInt("created_alerts"));

    private final JdbcTemplate db;
    private final Path store;
    private final WatchWorkspace workspace;

    WatchJobs(JdbcTemplate db, WatchWorkspace workspace, @Value("${watch.store}") String directory) {
        this.db = db;
        this.workspace = workspace;
        Path root = Path.of(directory).toAbsolutePath().normalize();
        this.store = workspace.mode() == WatchWorkspace.Mode.LIVE ? root.resolve("live") : root;
    }

    record Job(String id, String label, String filename, String sourceKind, String sha256, Instant asOf,
               Instant submittedAt, String status, int attempts, String error, int rows, int accepted,
               int duplicates, int rejected, int lateGames, int createdAlerts) {}
    record Claim(Job job, String token) {}
    record Rejection(int line, String reason) {}

    Job submit(InputStream source, String rawName, Instant asOf, String label, String kind) throws IOException {
        String file = rawName == null ? "" : rawName.replace('\\','/').replaceFirst("^.*/", "");
        if (!file.toLowerCase(Locale.ROOT).endsWith(".jsonl") || file.length() > 255) {
            throw WatchError.invalid("请选择扩展名为 .jsonl 的文件。");
        }
        String cleanLabel = label == null ? "" : label.strip();
        if (cleanLabel.isEmpty() || cleanLabel.length() > 120) {
            throw WatchError.invalid("快照名称须为 1 至 120 个字符。");
        }
        if (asOf == null || asOf.isBefore(MIN_DATE) || !asOf.isBefore(MAX_DATE)) {
            throw WatchError.invalid("请选择 2000 至 2099 年的快照时点。");
        }
        if (!"SOURCE".equals(kind) && !"SIMULATED".equals(kind)) {
            throw WatchError.invalid("请选择原始文件或模拟数据。");
        }
        workspace.allowUpload(kind);

        String sha = stash(source);
        db.update("""
                INSERT INTO watch_jobs(id,label,filename,source_kind,sha,observed_ms,submitted_ms,status)
                VALUES(?,?,?,?,?,?,?,'QUEUED') ON DUPLICATE KEY UPDATE id=watch_jobs.id
                """, UUID.randomUUID().toString(), cleanLabel, file, kind, sha,
                asOf.toEpochMilli(), System.currentTimeMillis());
        return db.queryForObject(READ + " WHERE j.observed_ms=? AND j.sha=? AND j.source_kind=?",
                JOB, asOf.toEpochMilli(), sha, kind);
    }

    List<Job> list() {
        return db.query(READ + " ORDER BY j.submitted_ms DESC,j.id DESC LIMIT 100", JOB);
    }

    Job get(String id) {
        var rows = db.query(READ + " WHERE j.id=?", JOB, id);
        if (rows.isEmpty()) {
            throw WatchError.notFound("未找到这个导入任务。");
        }
        return rows.get(0);
    }

    List<Rejection> rejects(String id) {
        get(id);
        return db.query("SELECT line_no,reason FROM watch_rejects WHERE batch_id=? ORDER BY line_no",
                (rs, row) -> new Rejection(rs.getInt(1), rs.getString(2)), id);
    }

    Job retry(String id) {
        int changed = db.update("""
                UPDATE watch_jobs SET status='QUEUED',started_ms=NULL,run_token=NULL,error=NULL
                WHERE id=? AND status='FAILED'
                """, id);
        Job current = get(id);
        if (changed == 0 && !("QUEUED".equals(current.status()) || "RUNNING".equals(current.status()))) {
            throw WatchError.conflict("只有失败的任务可以重试。");
        }
        return current;
    }

    Claim take() {
        var ids = db.queryForList("""
                SELECT id FROM watch_jobs WHERE status='QUEUED' ORDER BY submitted_ms,id LIMIT 1
                """, String.class);
        if (ids.isEmpty()) {
            return null;
        }
        String id = ids.get(0);
        String token = UUID.randomUUID().toString();
        int updated = db.update("""
                UPDATE watch_jobs SET status='RUNNING',attempts=attempts+1,run_token=?,started_ms=?
                WHERE id=? AND status='QUEUED'
                """, token, System.currentTimeMillis(), id);
        return updated == 1 ? new Claim(get(id), token) : null;
    }

    void recover(long startedBefore) {
        db.update("""
                UPDATE watch_jobs SET status='FAILED',run_token=NULL,error='上次处理中断，可安全重试。'
                WHERE status='RUNNING' AND started_ms<?
                """, startedBefore);
    }

    void fail(Claim claim, String error) {
        db.update("""
                UPDATE watch_jobs SET status='FAILED',run_token=NULL,error=?
                WHERE id=? AND status='RUNNING' AND run_token=?
                """, error, claim.job().id(), claim.token());
    }

    boolean hasAppliedTime(Instant time, String label) {
        return db.queryForObject("""
                SELECT COUNT(*) FROM watch_jobs WHERE observed_ms=? AND label=? AND status='APPLIED'
                """, Integer.class, time.toEpochMilli(), label) == 1;
    }

    Path objectPath(String sha) {
        return store.resolve(sha + ".jsonl");
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String stash(InputStream input) throws IOException {
        Files.createDirectories(store);
        Path temp = Files.createTempFile(store, "upload-", ".part");
        try {
            var digest = sha256();
            long size = 0;
            try (var out = new DigestOutputStream(Files.newOutputStream(temp), digest)) {
                byte[] buffer = new byte[64 * 1024];
                for (int read; (read = input.read(buffer)) != -1; ) {
                    size += read;
                    if (size > BYTE_LIMIT) {
                        throw WatchError.invalid("文件不能超过 250 MiB。");
                    }
                    out.write(buffer, 0, read);
                }
            }
            if (size == 0) {
                throw WatchError.invalid("文件为空。");
            }
            String sha = HexFormat.of().formatHex(digest.digest());
            try {
                Files.move(temp, objectPath(sha));
            } catch (FileAlreadyExistsException alreadyStored) {
                // The destination is immutable and named by the same digest we just computed.
            }
            return sha;
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
