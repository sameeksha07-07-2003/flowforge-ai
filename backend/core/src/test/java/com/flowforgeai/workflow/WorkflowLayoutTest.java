package com.flowforgeai.workflow;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.flowforgeai.workflow.WorkflowDefinition.ActivityConfig;
import com.flowforgeai.workflow.WorkflowDefinition.Edge;
import com.flowforgeai.workflow.WorkflowDefinition.Node;
import com.flowforgeai.workflow.WorkflowDefinition.Outcome;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowLayoutTest {
    @Test
    void separatesBranchesAndCentersTheirJoinRegardlessOfNodeOrder() {
        var condition = node("CONDITION");
        var whenTrue = node("API_CALL");
        var whenFalse = node("API_CALL");
        var join = node("API_CALL");
        var definition = new WorkflowDefinition(List.of(join, whenFalse, condition, whenTrue),
                List.of(new Edge(condition.id(), whenFalse.id(), Outcome.FALSE),
                        new Edge(condition.id(), whenTrue.id(), Outcome.TRUE),
                        new Edge(whenTrue.id(), join.id(), Outcome.SUCCESS),
                        new Edge(whenFalse.id(), join.id(), Outcome.SUCCESS)), WorkflowTrigger.MANUAL);
        var arranged = WorkflowLayout.arrange(definition);
        var nodes = arranged.nodes();
        assertThat(nodes.get(1).x()).isEqualTo(nodes.get(3).x()).isGreaterThan(nodes.get(2).x());
        assertThat(nodes.get(1).y() - nodes.get(3).y()).isGreaterThanOrEqualTo(136);
        assertThat(nodes.get(0).x()).isGreaterThan(nodes.get(1).x());
        assertThat(nodes.get(0).y()).isBetween(nodes.get(3).y(), nodes.get(1).y());
        assertThat(arranged.edges()).isEqualTo(definition.edges());
        assertThat(arranged.trigger()).isEqualTo(definition.trigger());
        assertThat(nodes.stream().map(Node::config).toList()).isEqualTo(definition.nodes().stream().map(Node::config).toList());
        assertThat(WorkflowLayout.arrange(arranged)).isEqualTo(arranged);
    }

    @Test
    void keepsMaximumLengthChainWithinCanvasLimits() {
        var nodes = new ArrayList<Node>();
        var edges = new ArrayList<Edge>();
        for (int index = 0; index < 20; index++) {
            var node = node("API_CALL");
            if (index > 0) edges.add(new Edge(nodes.get(index - 1).id(), node.id(), Outcome.SUCCESS));
            nodes.add(node);
        }
        var arranged = WorkflowLayout.arrange(new WorkflowDefinition(nodes, edges, WorkflowTrigger.MANUAL));
        for (int index = 1; index < 20; index++) {
            assertThat(arranged.nodes().get(index).x() - arranged.nodes().get(index - 1).x()).isGreaterThan(184);
        }
        assertThat(arranged.nodes().getLast().x()).isLessThanOrEqualTo(WorkflowDefinition.MAX_COORDINATE);
        assertThat(arranged.nodes().stream().map(Node::y).distinct().count()).isEqualTo(1);
    }

    @Test
    void separatesDisconnectedStepsAndRejectsCycles() {
        var first = node("API_CALL");
        var second = node("API_CALL");
        var nodes = List.of(first, second);
        var arranged = WorkflowLayout.arrange(new WorkflowDefinition(nodes, List.of(), WorkflowTrigger.MANUAL));
        assertThat(arranged.nodes().get(1).y() - arranged.nodes().get(0).y()).isGreaterThanOrEqualTo(136);
        var cyclic = new WorkflowDefinition(nodes, List.of(new Edge(first.id(), second.id(), Outcome.SUCCESS),
                new Edge(second.id(), first.id(), Outcome.SUCCESS)), WorkflowTrigger.MANUAL);
        assertThatThrownBy(() -> WorkflowLayout.arrange(cyclic)).isInstanceOf(WorkflowBuilder.InvalidDefinition.class);
    }

    private static Node node(String type) {
        var config = new ActivityConfig(type, null, null, null, null, null, null, null, false, null, null, null, null, null);
        return new Node(UUID.randomUUID(), type, 0, 0, config);
    }
}
