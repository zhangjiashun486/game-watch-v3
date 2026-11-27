package dev.gamewatch;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.io.IOException;

final class WatchError extends RuntimeException {
    private final HttpStatus status;

    private WatchError(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    static WatchError invalid(String text) {
        return new WatchError(HttpStatus.BAD_REQUEST, text);
    }

    static WatchError notFound(String text) {
        return new WatchError(HttpStatus.NOT_FOUND, text);
    }

    static WatchError conflict(String text) {
        return new WatchError(HttpStatus.CONFLICT, text);
    }

    @RestControllerAdvice
    static class Advice {
        @ExceptionHandler(WatchError.class)
        ProblemDetail business(WatchError error) {
            return ProblemDetail.forStatusAndDetail(error.status, error.getMessage());
        }

        @ExceptionHandler(IOException.class)
        ProblemDetail io() {
            return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                    "无法在本地保存输入文件，请检查磁盘空间和目录权限。");
        }

        @ExceptionHandler(MaxUploadSizeExceededException.class)
        ProblemDetail tooLarge() {
            return ProblemDetail.forStatusAndDetail(HttpStatus.PAYLOAD_TOO_LARGE, "文件不能超过 250 MiB。");
        }
    }
}
