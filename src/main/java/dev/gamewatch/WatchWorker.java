package dev.gamewatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;

@Component
class WatchWorker {
    private static final Logger LOG = LoggerFactory.getLogger(WatchWorker.class);
    private static final Duration LEASE = Duration.ofMinutes(10);
    private final WatchJobs jobs;
    private final WatchPublisher publisher;

    WatchWorker(WatchJobs jobs, WatchPublisher publisher) {
        this.jobs = jobs;
        this.publisher = publisher;
    }

    boolean runOne() {
        var claim = jobs.take();
        if (claim == null) {
            return false;
        }
        try {
            publisher.publish(claim);
        } catch (WatchError refusal) {
            jobs.fail(claim, refusal.getMessage());
        } catch (IOException fileError) {
            LOG.warn("Cannot read staged snapshot {}", claim.job().id(), fileError);
            jobs.fail(claim, "快照对象缺失、编码无效或指纹不一致，请检查源文件。");
        } catch (RuntimeException databaseError) {
            LOG.warn("Snapshot publication {} rolled back", claim.job().id(), databaseError);
            jobs.fail(claim, "发布失败，已回滚。可以重试并查看运行日志。");
        }
        return true;
    }

    @Component
    @ConditionalOnProperty(name = "watch.worker.enabled", havingValue = "true")
    static class Poller {
        private final WatchWorker worker;
        private final WatchJobs jobs;

        Poller(WatchWorker worker, WatchJobs jobs) {
            this.worker = worker;
            this.jobs = jobs;
        }

        @Scheduled(fixedDelay = 700)
        void process() {
            jobs.recover(System.currentTimeMillis() - LEASE.toMillis());
            worker.runOne();
        }
    }
}
