package dev.weft.executor;

public interface LlmProvider {

    LlmResponse complete(LlmRequest request);
}
