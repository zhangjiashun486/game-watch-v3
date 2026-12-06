package dev.gamewatch;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;

@RestController
@RequestMapping("/api")
class WatchApi {
    private static final Instant BASE = Instant.parse("2026-09-01T00:00:00Z");
    private static final Instant FOLLOW = Instant.parse("2026-09-08T00:00:00Z");
    private static final Instant LATE = Instant.parse("2026-08-28T00:00:00Z");
    private static final String BASE_LABEL = "回放基线";
    private static final String FOLLOW_LABEL = "模拟变化";
    private final WatchJobs jobs;
    private final WatchQueries query;
    private final WatchWorkspace workspace;
    private final String baselineFile;

    WatchApi(WatchJobs jobs, WatchQueries query, WatchWorkspace workspace,
             @Value("${watch.baseline-file}") String baselineFile) {
        this.jobs = jobs;
        this.query = query;
        this.workspace = workspace;
        this.baselineFile = baselineFile;
    }

    record ReviewForm(String reviewer, String note) {}

    @GetMapping("/overview")
    WatchQueries.Overview overview() {
        return query.overview();
    }

    @GetMapping("/imports")
    List<WatchJobs.Job> imports() {
        return jobs.list();
    }

    @GetMapping("/imports/{id}")
    WatchJobs.Job job(@PathVariable String id) {
        return jobs.get(id);
    }

    @GetMapping("/imports/{id}/rejects")
    List<WatchJobs.Rejection> rejects(@PathVariable String id) {
        return jobs.rejects(id);
    }

    @PostMapping("/imports")
    @ResponseStatus(HttpStatus.ACCEPTED)
    WatchJobs.Job upload(@RequestParam("file") MultipartFile file, @RequestParam String asOf,
                         @RequestParam String label, @RequestParam String sourceKind) throws IOException {
        try (var input = file.getInputStream()) {
            return jobs.submit(input, file.getOriginalFilename(), isoTime(asOf), label, sourceKind);
        }
    }

    @PostMapping("/imports/{id}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    WatchJobs.Job retry(@PathVariable String id) {
        return jobs.retry(id);
    }

    @PostMapping("/demo/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    WatchJobs.Job replay(@RequestParam String step) throws IOException {
        workspace.allowReplay();
        return switch (step) {
            case "baseline" -> baseline();
            case "followup" -> {
                if (!jobs.hasAppliedTime(BASE, BASE_LABEL)) {
                    throw WatchError.conflict("请等回放基线成功后再导入变化批次。");
                }
                yield demoFile("followup.jsonl", FOLLOW, FOLLOW_LABEL);
            }
            case "late" -> {
                if (!jobs.hasAppliedTime(FOLLOW, FOLLOW_LABEL)) {
                    throw WatchError.conflict("请等模拟变化批次成功后再演示晚到。");
                }
                yield demoFile("late.jsonl", LATE, "模拟晚到");
            }
            default -> throw WatchError.invalid("请选择基线、变化或晚到批次。");
        };
    }

    private WatchJobs.Job baseline() throws IOException {
        Path source = baselineFile.isBlank()
                ? Path.of("..", "HunuProjec2", "data", "raw", "taptap_details.jsonl")
                : Path.of(baselineFile);
        if (Files.isRegularFile(source)) {
            try (var input = Files.newInputStream(source)) {
                return jobs.submit(input, source.getFileName().toString(), BASE, BASE_LABEL, "SOURCE");
            }
        }
        if (!baselineFile.isBlank()) {
            throw WatchError.invalid("找不到配置的回放基线文件。请检查 WATCH_BASELINE_FILE。");
        }
        return demoFile("baseline.jsonl", BASE, BASE_LABEL);
    }

    private WatchJobs.Job demoFile(String file, Instant at, String name) throws IOException {
        try (var input = new ClassPathResource("fixtures/" + file).getInputStream()) {
            return jobs.submit(input, file, at, name, "SIMULATED");
        }
    }

    @GetMapping("/alerts")
    List<WatchQueries.Alert> alerts(@RequestParam(defaultValue = "OPEN") String state,
                                    @RequestParam(required = false) String beforeAsOf,
                                    @RequestParam(required = false) Long beforeId) {
        return query.alerts(state, beforeAsOf == null ? null : isoTime(beforeAsOf), beforeId);
    }

    @GetMapping("/alerts/{id}")
    WatchQueries.Detail alert(@PathVariable long id) {
        return query.detail(id);
    }

    @PostMapping("/alerts/{id}/review")
    WatchQueries.Detail review(@PathVariable long id, @RequestBody ReviewForm form) {
        return query.review(id, form.reviewer(), form.note());
    }

    @GetMapping("/games/{id}/timeline")
    List<WatchQueries.Snapshot> timeline(@PathVariable long id) {
        return query.timeline(id);
    }

    private Instant isoTime(String input) {
        try {
            return Instant.parse(input);
        } catch (DateTimeParseException invalid) {
            throw WatchError.invalid("时点须为带时区的 ISO 时间。");
        }
    }
}
