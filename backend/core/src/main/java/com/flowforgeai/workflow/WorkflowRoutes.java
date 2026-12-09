package com.flowforgeai.workflow;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import com.flowforgeai.workflow.ExecutionStore.Progress;
import com.flowforgeai.workflow.ExecutionStore.StepStatus;
import com.flowforgeai.workflow.WorkflowDefinition.Edge;
import com.flowforgeai.workflow.WorkflowDefinition.Outcome;

/** Resolves the branch requirements of an approved, acyclic workflow. */
final class WorkflowRoutes {
    private final Map<UUID, Map<UUID, List<Edge>>> incoming;
    private final Map<UUID, Map<UUID, Outcome>> requirements = new HashMap<>();

    WorkflowRoutes(WorkflowDefinition definition) {
        incoming = definition.edges().stream().collect(Collectors.groupingBy(Edge::to, Collectors.groupingBy(Edge::from)));
    }

    Map<UUID, List<Edge>> incoming(UUID step) { return incoming.getOrDefault(step, Map.of()); }

    boolean selected(UUID step, Map<UUID, Progress> progress) {
        return selected(requirements(step), progress);
    }

    boolean selected(UUID parent, List<Edge> edges, Map<UUID, Progress> progress) {
        return selected(requirements(parent, edges), progress);
    }

    boolean sourceAvailable(UUID step, UUID source) {
        return requirements(step).entrySet().containsAll(requirements(source).entrySet());
    }

    private Map<UUID, Outcome> requirements(UUID step) {
        var known = requirements.get(step);
        if (known != null) return known;
        var alternatives = new HashMap<UUID, EnumSet<Outcome>>();
        incoming(step).forEach((parent, edges) -> requirements(parent, edges).forEach((condition, outcome) ->
                alternatives.computeIfAbsent(condition, unused -> EnumSet.noneOf(Outcome.class)).add(outcome)));
        var required = new HashMap<UUID, Outcome>();
        // A step reached by both routes no longer requires that condition to choose a particular route.
        alternatives.forEach((condition, outcomes) -> {
            if (outcomes.size() == 1) required.put(condition, outcomes.iterator().next());
        });
        requirements.put(step, required);
        return required;
    }

    private Map<UUID, Outcome> requirements(UUID parent, List<Edge> edges) {
        var required = requirements(parent);
        if (edges.size() != 1 || !edges.getFirst().outcome().decision()) return required;
        var direct = new HashMap<>(required);
        direct.put(parent, edges.getFirst().outcome());
        return direct;
    }

    private static boolean selected(Map<UUID, Outcome> required, Map<UUID, Progress> progress) {
        return required.entrySet().stream().noneMatch(requirement -> {
            Outcome decision = decision(progress.get(requirement.getKey()));
            return decision != null && decision != requirement.getValue();
        });
    }

    static boolean matches(Progress result, Outcome outcome) {
        return switch (outcome) {
            case SUCCESS -> result.status() == StepStatus.SUCCEEDED;
            case FAILURE -> result.status() == StepStatus.FAILED;
            case TRUE, FALSE -> decision(result) == outcome;
        };
    }

    private static Outcome decision(Progress result) {
        if (result == null || result.status() != StepStatus.SUCCEEDED) return null;
        if ("true".equals(result.output())) return Outcome.TRUE;
        if ("false".equals(result.output())) return Outcome.FALSE;
        return null;
    }
}
