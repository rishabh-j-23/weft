package dev.weft.tool;

/**
 * A tool failure. {@code retryable} tells the engine whether a later attempt has a
 * chance to succeed: transient I/O, timeouts, 429 and 5xx are usually retryable,
 * while validation errors and other 4xx responses are not.
 */
public class ToolException extends RuntimeException {

    private final boolean retryable;

    public ToolException(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    public ToolException(String message, boolean retryable, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }

    public static ToolException retryable(String message) {
        return new ToolException(message, true);
    }

    public static ToolException permanent(String message) {
        return new ToolException(message, false);
    }
}
