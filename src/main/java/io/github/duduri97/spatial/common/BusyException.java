package io.github.duduri97.spatial.common;

import org.springframework.http.HttpStatus;

/** Too much is going on at once. The caller may try again a little later. */
public class BusyException extends RuntimeException {

    private final String code;
    private final HttpStatus status;

    public BusyException(String code, HttpStatus status, String message) {
        super(message);
        this.code = code;
        this.status = status;
    }

    public String getCode() {
        return code;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
