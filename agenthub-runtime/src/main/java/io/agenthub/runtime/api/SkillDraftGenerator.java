package io.agenthub.runtime.api;

import java.util.List;

@FunctionalInterface
public interface SkillDraftGenerator {
    String createDraft(String name, String goal, List<String> availableTools);
}
