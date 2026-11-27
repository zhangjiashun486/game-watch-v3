package dev.gamewatch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.TreeSet;
import java.util.regex.Pattern;

@Component
class WatchRows {
    private static final int CHUNK_SIZE = 300;
    private static final int REJECT_PREVIEW = 100;
    private static final long MAX_ID = 9_007_199_254_740_991L;
    private static final Pattern SCORE = Pattern.compile("[0-9]{1,2}(?:\\.[0-9]{1,4})?");
    private final JdbcTemplate db;
    private final JsonMapper json;

    WatchRows(JdbcTemplate db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    record Counts(int total, int accepted, int duplicates, int rejected) {}

    Counts load(String batch, String expectedSha, Path source) throws IOException {
        var ids = new HashSet<Long>();
        var pending = new ArrayList<Object[]>(CHUNK_SIZE);
        var rejects = new ArrayList<Object[]>(REJECT_PREVIEW);
        int rows = 0;
        int duplicates = 0;
        int rejected = 0;
        try (var bytes = new DigestInputStream(Files.newInputStream(source), WatchJobs.sha256());
             var lines = new BufferedReader(new InputStreamReader(bytes, StandardCharsets.UTF_8.newDecoder()))) {
            for (String line; (line = lines.readLine()) != null; ) {
                rows++;
                String issue = null;
                try {
                    if (rows == 1 && line.startsWith("\uFEFF")) {
                        line = line.substring(1);
                    }
                    Object[] observation = parse(batch, line);
                    if (ids.add((Long) observation[1])) {
                        pending.add(observation);
                    } else {
                        duplicates++;
                    }
                } catch (JacksonException invalid) {
                    issue = "invalid_json";
                } catch (BadRow invalid) {
                    issue = invalid.getMessage();
                }
                if (issue != null) {
                    rejected++;
                    if (rejects.size() < REJECT_PREVIEW) {
                        rejects.add(new Object[]{batch, rows, issue});
                    }
                }
                if (pending.size() == CHUNK_SIZE) {
                    write(pending);
                }
            }
            if (!expectedSha.equals(HexFormat.of().formatHex(bytes.getMessageDigest().digest()))) {
                throw new IOException("Staged file fingerprint mismatch");
            }
        }
        if (ids.isEmpty()) {
            throw WatchError.invalid("文件没有可用的游戏记录，请核对 JSONL 的结构。");
        }
        write(pending);
        if (!rejects.isEmpty()) {
            db.batchUpdate("INSERT INTO watch_rejects(batch_id,line_no,reason) VALUES(?,?,?)", rejects);
        }
        return new Counts(rows, ids.size(), duplicates, rejected);
    }

    private Object[] parse(String batch, String line) {
        if (line.isBlank()) {
            throw new BadRow("empty_line");
        }
        var root = json.readTree(line);
        var app = root == null ? json.createObjectNode() : root.path("app");
        var id = app.path("id");
        var name = app.path("title");
        long gameId = id.asLong(0);
        String title = name.asText("").strip();
        if (!id.isIntegralNumber() || !id.canConvertToLong() || gameId < 1 || gameId > MAX_ID) {
            throw new BadRow("invalid_game_id");
        }
        if (!name.isTextual() || title.isEmpty() || title.codePointCount(0, title.length()) > 255) {
            throw new BadRow("invalid_title");
        }
        var stat = app.path("stat");
        var reviews = stat.path("review_count");
        Long reviewCount = reviews.isIntegralNumber() && reviews.canConvertToLong() ? reviews.asLong() : null;
        if (reviewCount != null && (reviewCount < 0 || reviewCount > 1_000_000_000_000L)) {
            throw new BadRow("invalid_review_count");
        }
        String score = stat.path("rating").path("score").asText("");
        return new Object[]{batch, gameId, title, rating(score), reviewCount, knownTags(app.path("tags"))};
    }

    private String knownTags(JsonNode tags) {
        if (!tags.isArray()) {
            return null;
        }
        var distinct = new TreeSet<String>();
        for (var item : tags) {
            var value = item.path("value");
            if (!value.isTextual()) {
                return null;
            }
            String tag = Normalizer.normalize(value.asText("").strip().toLowerCase(Locale.ROOT),
                    Normalizer.Form.NFC);
            if (tag.isEmpty() || tag.codePointCount(0, tag.length()) > 96) {
                return null;
            }
            distinct.add(tag);
        }
        return json.writeValueAsString(distinct);
    }

    private BigDecimal rating(String raw) {
        if (!SCORE.matcher(raw).matches()) {
            return null;
        }
        BigDecimal rating = new BigDecimal(raw);
        return rating.signum() > 0 && rating.compareTo(BigDecimal.TEN) <= 0 ? rating : null;
    }

    private void write(ArrayList<Object[]> values) {
        if (!values.isEmpty()) {
            db.batchUpdate("""
                    INSERT INTO watch_observations(batch_id,game_id,title,rating,review_count,tags)
                    VALUES (?,?,?,?,?,?)
                    """, values);
            values.clear();
        }
    }

    private static final class BadRow extends RuntimeException {
        BadRow(String reason) {
            super(reason);
        }
    }
}
