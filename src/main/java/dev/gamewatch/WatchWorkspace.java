package dev.gamewatch;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@DependsOnDatabaseInitialization
class WatchWorkspace {
    enum Mode { REPLAY, LIVE }

    private final Mode mode;

    WatchWorkspace(JdbcTemplate db, @Value("${watch.workspace}") Mode mode) {
        this.mode = mode;
        // Existing unclassified snapshots can be retained for rehearsal, never certified as live.
        db.update("""
                INSERT INTO watch_workspace(id,mode)
                SELECT 1,? FROM DUAL
                WHERE ?='REPLAY' OR NOT EXISTS(SELECT 1 FROM watch_jobs)
                ON DUPLICATE KEY UPDATE id=watch_workspace.id
                """, mode.name(), mode.name());
        var modes = db.queryForList("SELECT mode FROM watch_workspace WHERE id=1", String.class);
        if (modes.isEmpty()) {
            throw new IllegalStateException("含历史记录的库只能按 REPLAY 迁入；LIVE 必须使用独立的空库。");
        }
        if (!mode.name().equals(modes.get(0))) {
            throw new IllegalStateException("此数据库已绑定 " + modes.get(0) + "，无法用 " + mode + " 打开。");
        }
    }

    Mode mode() {
        return mode;
    }

    void allowUpload(String kind) {
        if (mode == Mode.LIVE && !"SOURCE".equals(kind)) {
            throw WatchError.invalid("真实监测工作区仅接受原始快照。");
        }
    }

    void allowReplay() {
        if (mode != Mode.REPLAY) {
            throw WatchError.conflict("请在演示工作区运行回放。");
        }
    }
}
