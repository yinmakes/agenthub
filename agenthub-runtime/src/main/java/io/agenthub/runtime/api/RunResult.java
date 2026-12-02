package io.agenthub.runtime.api;

public record RunResult(String model, String output, boolean complete) {}
