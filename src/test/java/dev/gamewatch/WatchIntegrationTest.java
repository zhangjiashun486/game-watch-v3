package dev.gamewatch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=${WATCH_TEST_JDBC_URL:jdbc:mysql://127.0.0.1:13319/game_watch_test}",
        "watch.worker.enabled=false",
        "watch.store=.runtime/test-objects"
})
class WatchIntegrationTest {
    private static final Instant BASE = Instant.parse("2026-09-01T00:00:00Z");
    private static final Instant NEXT = Instant.parse("2026-09-08T00:00:00Z");
    private static final Instant LATE = Instant.parse("2026-08-28T00:00:00Z");
    @Autowired WatchJobs jobs;
    @Autowired WatchWorker worker;
    @Autowired WatchPublisher publisher;
    @Autowired WatchQueries query;
    @Autowired JdbcTemplate db;
    @Autowired WebApplicationContext context;
    MockMvc api;

    @BeforeEach
    void resetTestTables() {
        for (String table : List.of("watch_reviews", "watch_alerts", "watch_latest", "watch_observations",
                "watch_rejects", "watch_batches", "watch_jobs")) {
            db.update("DELETE FROM " + table);
        }
        api = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    void detectsThreeRulesAndPreservesBothEvidenceVersions() throws Exception {
        seedBase();
        var next = enqueue(NEXT, game(100289, "8.1", 132, "动作", "漫画"));
        assertThat(worker.runOne()).isTrue();
        var result = jobs.get(next.id());
        assertThat(result.status()).isEqualTo("APPLIED");
        assertThat(result.createdAlerts()).isEqualTo(3);
        assertThat(query.alerts("OPEN")).extracting(WatchQueries.Alert::rule)
                .containsExactlyInAnyOrder("RATING_DROP", "REVIEW_SURGE", "TAGS_CHANGED");

        var alert = query.alerts("OPEN").get(0);
        var detail = query.detail(alert.id());
        assertThat(detail.previous().rating()).isEqualByComparingTo("8.9");
        assertThat(detail.current().rating()).isEqualByComparingTo("8.1");
        assertThat(detail.previous().reviewCount()).isEqualTo(98);
        assertThat(detail.current().reviewCount()).isEqualTo(132);
        assertThat(detail.current().tags()).containsExactly("动作", "漫画");
        assertThat(query.overview().games()).isEqualTo(2);
    }

    @Test
    void replaysSameContentAtSameTimeAndRejectsConflictingContents() throws Exception {
        String raw = game(100289, "8.9", 98, "漫画");
        var first = enqueue(BASE, raw);
        assertThat(enqueue(BASE, raw).id()).isEqualTo(first.id());
        worker.runOne();
        assertThat(enqueue(BASE, raw).id()).isEqualTo(first.id());
        var conflict = enqueue(BASE, game(100289, "8.0", 12, "剧情"));
        worker.runOne();
        assertThat(jobs.get(conflict.id()).status()).isEqualTo("FAILED");
        assertThat(query.overview().batches()).isEqualTo(1);
        var next = enqueue(NEXT, raw);
        worker.runOne();
        assertThat(jobs.get(next.id()).status()).isEqualTo("APPLIED");
        assertThat(query.overview().batches()).isEqualTo(2);
        assertThat(query.alerts("ALL")).isEmpty();
    }

    @Test
    void lateDataRemainsQueryableWithoutReplacingLatestOrCreatingAlerts() throws Exception {
        seedBase();
        enqueue(NEXT, game(100289, "8.1", 132, "漫画", "动作"));
        worker.runOne();
        var late = enqueue(LATE, game(100289, "9.9", 10, "旧"));
        worker.runOne();
        assertThat(jobs.get(late.id()).lateGames()).isEqualTo(1);
        assertThat(jobs.get(late.id()).createdAlerts()).isZero();
        assertThat(query.timeline(100289)).extracting(WatchQueries.Snapshot::asOf)
                .containsExactly(NEXT, BASE, LATE);
        assertThat(db.queryForObject("SELECT observed_ms FROM watch_latest WHERE game_id=100289", Long.class))
                .isEqualTo(NEXT.toEpochMilli());
        assertThat(query.alerts("ALL")).hasSize(3);
    }

    @Test
    void failedPublicationRollsBackAndCanRetrySameJob() throws Exception {
        seedBase();
        var next = enqueue(NEXT, game(100289, "8.0", 140, "动作"));
        db.execute("ALTER TABLE watch_alerts ADD CONSTRAINT ck_injected CHECK (game_id<>100289)");
        try {
            worker.runOne();
            assertThat(jobs.get(next.id()).status()).isEqualTo("FAILED");
            assertThat(query.timeline(100289)).hasSize(1);
            assertThat(query.overview().batches()).isEqualTo(1);
            assertThat(query.alerts("ALL")).isEmpty();
        } finally {
            db.execute("ALTER TABLE watch_alerts DROP CHECK ck_injected");
        }
        assertThat(jobs.retry(next.id()).status()).isEqualTo("QUEUED");
        worker.runOne();
        assertThat(jobs.get(next.id()).attempts()).isEqualTo(2);
        assertThat(jobs.get(next.id()).status()).isEqualTo("APPLIED");
        assertThat(query.alerts("ALL")).hasSize(3);
    }

    @Test
    void concurrentReviewsMaterializeOnlyOneAuditRecord() throws Exception {
        seedBase();
        enqueue(NEXT, game(100289, "8.0", 98, "漫画"));
        worker.runOne();
        long id = query.alerts("OPEN").get(0).id();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var tasks = List.<Callable<WatchQueries.Detail>>of(
                    () -> query.review(id, "运营甲", "查过两期数据"),
                    () -> query.review(id, "运营甲", "查过两期数据"));
            for (var future : pool.invokeAll(tasks, 8, TimeUnit.SECONDS)) {
                assertThat(future.get().alert().state()).isEqualTo("REVIEWED");
            }
        } finally {
            pool.shutdownNow();
        }
        assertThatThrownBy(() -> query.review(id, "运营乙", "不同说明"))
                .isInstanceOf(WatchError.class);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM watch_reviews WHERE alert_id=?", Integer.class, id))
                .isEqualTo(1);
    }

    @Test
    void multipartUploadReportsQuarantineAndFirstValidRecordWins() throws Exception {
        var input = game(100289, "8.9", 98, "漫画") + "{bad json}\n"
                + game(100289, "1.1", 999, "覆盖") + "\n"
                + game(715, "7.9", 12).strip() + " {}\n";
        var file = new MockMultipartFile("file", "demo.jsonl", "application/x-ndjson",
                input.getBytes(StandardCharsets.UTF_8));
        api.perform(multipart("/api/imports").file(file).param("asOf", BASE.toString())
                        .param("label", "测试批次").param("sourceKind", "SIMULATED"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.asOf").value(BASE.toString()))
                .andExpect(jsonPath("$.status").value("QUEUED"));
        worker.runOne();
        var job = jobs.list().get(0);
        assertThat(job.rows()).isEqualTo(5);
        assertThat(job.accepted()).isEqualTo(1);
        assertThat(job.duplicates()).isEqualTo(1);
        assertThat(job.rejected()).isEqualTo(3);
        assertThat(query.timeline(100289).get(0).rating()).isEqualByComparingTo("8.9");
        api.perform(get("/api/imports/" + job.id())).andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(1));
        api.perform(get("/api/imports/" + job.id() + "/rejects")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));
    }

    @Test
    void recoveredClaimCannotPublishAfterJobHasBeenReclaimed() throws Exception {
        var job = enqueue(BASE, game(100289, "8.9", 98, "漫画"));
        var lost = jobs.take();
        jobs.recover(System.currentTimeMillis() + 1);
        assertThat(jobs.get(job.id()).status()).isEqualTo("FAILED");
        jobs.retry(job.id());
        var active = jobs.take();
        publisher.publish(lost);
        assertThat(query.overview().batches()).isZero();
        publisher.publish(active);
        assertThat(jobs.get(job.id()).attempts()).isEqualTo(2);
        assertThat(jobs.get(job.id()).status()).isEqualTo("APPLIED");
    }

    @Test
    void missingMetricDoesNotBecomeAnAlertAndTagsAreOrderIndependent() throws Exception {
        enqueue(BASE, "{\"app\":{\"id\":100289,\"title\":\"未知评论\"}}\n"
                + game(4, "6.9", 14387, "跑酷", "街机"));
        worker.runOne();
        enqueue(NEXT, game(100289, "8.9", 98, "漫画")
                + game(4, "6.9", 14387, "街机", "跑酷"));
        worker.runOne();
        assertThat(query.alerts("ALL")).isEmpty();
        var unknown = query.timeline(100289).get(1);
        assertThat(unknown.reviewCount()).isNull();
        assertThat(unknown.tagsKnown()).isFalse();
    }

    @Test
    void replayDatabaseCannotBeOpenedInLiveMode() throws Exception {
        seedBase();
        assertThatThrownBy(() -> new WatchWorkspace(db, WatchWorkspace.Mode.LIVE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("REPLAY");
        api.perform(get("/api/overview")).andExpect(status().isOk())
                .andExpect(jsonPath("$.workspace").value("REPLAY"))
                .andExpect(jsonPath("$.batches").value(1));
    }

    @Test
    void nonemptyLegacyDatabaseCannotBeClaimedAsLive() throws Exception {
        seedBase();
        db.update("DELETE FROM watch_workspace WHERE id=1");
        try {
            assertThatThrownBy(() -> new WatchWorkspace(db, WatchWorkspace.Mode.LIVE))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("历史");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM watch_workspace", Integer.class)).isZero();
        } finally {
            new WatchWorkspace(db, WatchWorkspace.Mode.REPLAY);
        }
    }

    @Test
    void fractionalScoresAndMalformedTagsDoNotInventChanges() throws Exception {
        enqueue(BASE, game(100289, "8.895", 98, "漫画"));
        worker.runOne();
        var malformed = game(100289, "8.399", 98, "漫画").replace("\"value\":\"漫画\"", "\"value\":null");
        enqueue(NEXT, malformed);
        worker.runOne();
        assertThat(query.alerts("ALL")).isEmpty();
        var latest = query.timeline(100289).get(0);
        assertThat(latest.rating()).isEqualByComparingTo("8.399");
        assertThat(latest.tagsKnown()).isFalse();
    }

    @Test
    void longAlertQueueUsesPerStateFilteringAndStableKeyset() throws Exception {
        var base = new StringBuilder();
        var next = new StringBuilder();
        for (int id = 1; id <= 102; id++) {
            base.append(game(id, "8.9", 98, "漫画"));
            next.append(game(id, "8.1", 98, "漫画"));
        }
        enqueue(BASE, base.toString());
        worker.runOne();
        enqueue(NEXT, next.toString());
        worker.runOne();
        var page = query.alerts("ALL");
        assertThat(page).hasSize(100);
        var last = page.get(page.size() - 1);
        api.perform(get("/api/alerts").param("state", "ALL").param("beforeAsOf", last.asOf().toString())
                        .param("beforeId", Long.toString(last.id())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        api.perform(get("/api/alerts").param("beforeId", Long.toString(last.id())))
                .andExpect(status().isBadRequest());
        db.update("UPDATE watch_alerts SET state='REVIEWED' ORDER BY id DESC LIMIT 100");
        assertThat(query.alerts("OPEN")).hasSize(2);
        assertThat(query.overview().openAlerts()).isEqualTo(2);
    }

    @Test
    void reviewHttpResponseIsAuditableAndInvalidInputHasProblemDetail() throws Exception {
        seedBase();
        enqueue(NEXT, game(100289, "8.0", 98, "漫画"));
        worker.runOne();
        long alert = query.alerts("OPEN").get(0).id();
        api.perform(post("/api/alerts/" + alert + "/review").contentType("application/json")
                        .content("{\"reviewer\":\"小张\",\"note\":\"已核对\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.review.note").value("已核对"))
                .andExpect(jsonPath("$.alert.state").value("REVIEWED"));
        api.perform(get("/api/alerts").param("state", "invalid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").isString());
    }


    @Test
    void ratingDropIncludesExactThresholdWithoutRounding() throws Exception {
        enqueue(BASE, game(1, "8.895", 10) + game(2, "8.895", 10) + game(3, "8.895", 10));
        worker.runOne();
        enqueue(NEXT, game(1, "8.396", 10) + game(2, "8.395", 10) + game(3, "8.394", 10));
        worker.runOne();
        assertThat(query.alerts("OPEN")).extracting(WatchQueries.Alert::rule)
                .containsExactly("RATING_DROP", "RATING_DROP");
        assertThat(db.queryForList("SELECT game_id FROM watch_alerts ORDER BY game_id", Long.class))
                .containsExactly(2L, 3L);
    }

    @Test
    void simultaneousImportRequestsShareOnePublication() throws Exception {
        seedBase();
        var start = new java.util.concurrent.CyclicBarrier(4);
        var pool = Executors.newFixedThreadPool(4);
        try {
            Callable<String> request = () -> {
                start.await(10, TimeUnit.SECONDS);
                return enqueue(NEXT, game(100289, "8.9", 118, "漫画")).id();
            };
            var tasks = List.of(pool.submit(request), pool.submit(request),
                    pool.submit(request), pool.submit(request));
            String jobId = tasks.get(0).get(20, TimeUnit.SECONDS);
            for (var task : tasks) {
                assertThat(task.get(20, TimeUnit.SECONDS)).isEqualTo(jobId);
            }
            assertThat(worker.runOne()).isTrue();
            assertThat(worker.runOne()).isFalse();
            assertThat(jobs.get(jobId).attempts()).isEqualTo(1);
            assertThat(query.alerts("OPEN")).extracting(WatchQueries.Alert::rule)
                    .containsExactly("REVIEW_SURGE");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lateSnapshotCannotBecomeNextAlertBaseline() throws Exception {
        seedBase();
        enqueue(LATE, game(100289, "6.0", 30, "漫画"));
        worker.runOne();
        enqueue(NEXT, game(100289, "8.3", 117, "漫画"));
        worker.runOne();
        var open = query.alerts("OPEN");
        assertThat(open).extracting(WatchQueries.Alert::rule).containsExactly("RATING_DROP");
        var evidence = query.detail(open.get(0).id());
        assertThat(evidence.previous().rating()).isEqualByComparingTo("8.9");
        assertThat(evidence.current().rating()).isEqualByComparingTo("8.3");
        assertThat(query.timeline(100289)).hasSize(3);
    }

    private void seedBase() throws Exception {
        enqueue(BASE, game(100289, "8.9", 98, "漫画") + game(4, "6.9", 14387, "街机"));
        assertThat(worker.runOne()).isTrue();
    }

    private WatchJobs.Job enqueue(Instant asOf, String input) throws Exception {
        return jobs.submit(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                "test.jsonl", asOf, "测试", "SIMULATED");
    }

    private String game(long id, String rating, long reviews, String... tags) {
        String tagObjects = String.join(",", java.util.Arrays.stream(tags)
                .map(value -> "{\"value\":\"" + value + "\"}").toList());
        return String.format("{\"app\":{\"id\":%d,\"title\":\"游戏%d\",\"stat\":{\"rating\":{\"score\":\"%s\"},\"review_count\":%d},\"tags\":[%s]}}%n",
                id, id, rating, reviews, tagObjects);
    }
}
