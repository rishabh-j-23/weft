package dev.weft.executor;

public class HttpStepException extends RuntimeException {

    private final boolean retryable;

    public HttpStepException(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
