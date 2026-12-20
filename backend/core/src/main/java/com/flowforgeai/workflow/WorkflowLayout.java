package com.flowforgeai.workflow;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.flowforgeai.workflow.WorkflowDefinition.Edge;
import com.flowforgeai.workflow.WorkflowDefinition.Node;
import com.flowforgeai.workflow.WorkflowDefinition.Outcome;

/** Places a valid workflow on left-to-right dependency layers without changing its configuration. */
final class WorkflowLayout {
    private static final int LEFT_MARGIN = 40;
    private static final int TOP_MARGIN = 56;
    private static final int COLUMN_SPACING = 248;
    private static final int ROW_SPACING = 136;

    private WorkflowLayout() {}

    static WorkflowDefinition arrange(WorkflowDefinition definition) {
        var issues = definition.structureIssues();
        if (!issues.isEmpty()) throw new WorkflowBuilder.InvalidDefinition(issues);
        if (definition.nodes().isEmpty()) return definition;

        Map<UUID, List<Edge>> incoming = new HashMap<>();
        Map<UUID, List<Edge>> outgoing = new HashMap<>();
        Map<UUID, Integer> rank = new HashMap<>();
        Map<UUID, Integer> remaining = new HashMap<>();
        for (Node node : definition.nodes()) {
            incoming.put(node.id(), new ArrayList<>());
            outgoing.put(node.id(), new ArrayList<>());
            rank.put(node.id(), 0);
        }
        for (Edge edge : definition.edges()) {
            incoming.get(edge.to()).add(edge);
            outgoing.get(edge.from()).add(edge);
        }

        var ready = new ArrayDeque<UUID>();
        for (Node node : definition.nodes()) {
            int count = incoming.get(node.id()).size();
            remaining.put(node.id(), count);
            if (count == 0) ready.addLast(node.id());
        }
        while (!ready.isEmpty()) {
            UUID id = ready.removeFirst();
            for (Edge edge : outgoing.get(id)) {
                rank.merge(edge.to(), rank.get(id) + 1, Math::max);
                if (remaining.merge(edge.to(), -1, Integer::sum) == 0) ready.addLast(edge.to());
            }
        }

        int deepest = rank.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        int columnSpacing = deepest == 0 ? COLUMN_SPACING
                : Math.min(COLUMN_SPACING, (WorkflowDefinition.MAX_COORDINATE - LEFT_MARGIN) / deepest);
        var layers = new ArrayList<List<Node>>();
        for (int layer = 0; layer <= deepest; layer++) layers.add(new ArrayList<>());
        for (Node node : definition.nodes()) layers.get(rank.get(node.id())).add(node);

        Map<UUID, Double> y = new HashMap<>();
        for (var layer : layers) {
            var slots = layer.stream().map(node -> new Slot(node.id(), preferredY(incoming.get(node.id()), outgoing, y)))
                    .sorted(Comparator.comparingDouble(Slot::preferred)).toList();
            // Keep nearby branches in their natural vertical order and spread overlapping cards.
            double displacement = 0;
            double previous = Double.NEGATIVE_INFINITY;
            for (var slot : slots) {
                double position = Math.max(slot.preferred(), previous + ROW_SPACING);
                y.put(slot.id(), position);
                displacement += position - slot.preferred();
                previous = position;
            }
            double centerOffset = displacement / slots.size();
            for (var slot : slots) y.computeIfPresent(slot.id(), (id, position) -> position - centerOffset);
        }

        double shift = TOP_MARGIN - y.values().stream().mapToDouble(Double::doubleValue).min().orElse(0);
        var nodes = definition.nodes().stream().map(node -> new Node(node.id(), node.type(),
                LEFT_MARGIN + rank.get(node.id()) * columnSpacing,
                (int) Math.round(y.get(node.id()) + shift), node.config())).toList();
        return new WorkflowDefinition(nodes, definition.edges(), definition.trigger());
    }

    private static double preferredY(List<Edge> parents, Map<UUID, List<Edge>> outgoing, Map<UUID, Double> positions) {
        return parents.stream().mapToDouble(edge -> {
            var siblings = outgoing.get(edge.from());
            boolean hasUpper = siblings.stream().anyMatch(item -> upper(item.outcome()));
            boolean hasLower = siblings.stream().anyMatch(item -> !upper(item.outcome()));
            double offset = hasUpper && hasLower ? (upper(edge.outcome()) ? -ROW_SPACING / 2.0 : ROW_SPACING / 2.0) : 0;
            return positions.get(edge.from()) + offset;
        }).average().orElse(0);
    }

    private static boolean upper(Outcome outcome) {
        return outcome == Outcome.SUCCESS || outcome == Outcome.TRUE;
    }

    private record Slot(UUID id, double preferred) {}
}
