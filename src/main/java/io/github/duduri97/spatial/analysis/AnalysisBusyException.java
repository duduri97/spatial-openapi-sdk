package io.github.duduri97.spatial.analysis;

import org.springframework.http.HttpStatus;

/** Too many analyses at once. The caller may try again a little later. */
public class AnalysisBusyException extends RuntimeException {

    private final HttpStatus status;

    AnalysisBusyException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
