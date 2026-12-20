package com.flowforgeai.workflow;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.flowforgeai.workflow.WorkflowDefinition.Category;
import com.flowforgeai.workflow.WorkflowDefinition.ExtractionField;
import com.flowforgeai.workflow.WorkflowDefinition.FieldMapping;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
class WorkflowDraftGenerator {
    private static final String INSTRUCTIONS = """
            Turn the request into a FlowForge workflow draft with one to eight ordered nodes. Return only JSON.
            Use zero-based node indexes. Each node has a dependencies array. The current node is the destination; each dependency gives the earlier node's index in "from" and its "outcome". The first step has dependencies []. Do not create a separate edges array.
            An API_CALL has sourceIndex -1 even when it depends on another step. For AI_EXTRACT, AI_CLASSIFY, AI_SUMMARY, DATA_PROCESS and CONDITION, sourceIndex is the earlier node providing input, and it must appear among dependencies with a non-failure outcome.
            Use SUCCESS or FAILURE from non-Condition nodes. Use TRUE or FALSE only from a CONDITION. Both branch steps depend directly on the same Condition index, one TRUE and one FALSE.
            Only use URLs and recipients supplied by the user. Leave missing configuration empty. Never include credentials.
            AI_EXTRACT has extractionFields with names, valueType TEXT, NUMBER or BOOLEAN, and description. AI_CLASSIFY has categories with label and description.
            For a classifier decision, set the Condition rule path /label, operator EQ or NE, valueType TEXT, value equal to the exact chosen category label.
            For each dependency, from must be smaller than the current node index.
            """.strip();
    private final WorkflowActivityProviders providers;
    private final JsonMapper json;
    private final Validator validator;
    private final JsonNode schema;
    private final JsonNode localSchema;

    WorkflowDraftGenerator(WorkflowActivityProviders providers, JsonMapper json, Validator validator) throws IOException {
        this.providers = providers;
        this.json = json;
        this.validator = validator;
        try (var input = new ClassPathResource("workflow-draft-schema.json").getInputStream()) {
            schema = json.readTree(input);
        }
        localSchema = schema.deepCopy();
        var localNodes = (ObjectNode) localSchema.path("properties").path("nodes");
        localNodes.put("minItems", 1).put("maxItems", 8);
        var localItem = (ObjectNode) localNodes.path("items");
        localItem.putArray("required").add("type").add("name").add("sourceIndex").add("dependencies").add("method").add("url");
        ((ObjectNode) localItem.path("properties").path("dependencies")).put("maxItems", 14);
    }

    Draft generate(String prompt) {
        try {
            return validatedDraft(requestPlan(prompt, INSTRUCTIONS));
        } catch (InvalidPlan invalid) {
            // One correction attempt, only for a completed but invalid AI response.
            String correction = INSTRUCTIONS + "\nThe previous plan was invalid: " + invalid.getMessage()
                    + " Return a corrected complete draft for the original request.";
            try {
                return validatedDraft(requestPlan(prompt, correction));
            } catch (InvalidPlan stillInvalid) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "The AI did not return a valid draft after a correction attempt. " + stillInvalid.getMessage());
            }
        }
    }

    private String requestPlan(String prompt, String instructions) {
        var result = providers.generateDraft(prompt, instructions, schema, localSchema);
        if (!result.succeeded()) {
            HttpStatus status = result.statusCode() != null && result.statusCode() == 429
                    ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.SERVICE_UNAVAILABLE;
            throw new ResponseStatusException(status, result.detail());
        }
        return result.output();
    }

    private Draft validatedDraft(String output) {
        Plan plan;
        try {
            plan = json.readValue(output, Plan.class);
        } catch (JacksonException invalid) {
            throw new InvalidPlan("The response contained invalid workflow JSON.");
        }
        if (plan == null || !validator.validate(plan).isEmpty() || plan.name().indexOf(0) >= 0 || plan.description().indexOf(0) >= 0) {
            throw new InvalidPlan("Required workflow fields were missing or invalid.");
        }

        List<UUID> ids = plan.nodes().stream().map(step -> UUID.randomUUID()).toList();
        var nodes = new ArrayList<WorkflowDefinition.Node>();
        var edges = new ArrayList<WorkflowDefinition.Edge>();
        for (int index = 0; index < ids.size(); index++) {
            ProposedStep step = plan.nodes().get(index);
            int source = step.sourceIndex();
            if (source < -1 || source >= index) throw new InvalidPlan("Node " + index + " refers to an invalid source index.");
            boolean apiCall = "API_CALL".equals(step.type());
            var config = new WorkflowDefinition.ActivityConfig(step.name(), apiCall ? step.method() : null, apiCall ? step.url() : null,
                    source == -1 ? null : ids.get(source),
                    step.instructions(), step.recipient(), step.subject(), step.message(), step.includeFailureDetails(), step.mappings(), step.rule(), null,
                    step.extractionFields(), step.categories());
            nodes.add(new WorkflowDefinition.Node(ids.get(index), step.type(), 48 + index % 4 * 250, 36 + index / 4 * 155, config));
            for (var dependency : step.dependencies()) {
                if (dependency.from() < 0 || dependency.from() >= index) {
                    throw new InvalidPlan("Node " + index + " has a dependency that does not refer to an earlier node.");
                }
                edges.add(new WorkflowDefinition.Edge(ids.get(dependency.from()), ids.get(index), dependency.outcome()));
            }
            if (source >= 0 && step.dependencies().stream().noneMatch(dependency -> dependency.from() == source)) {
                if ("CONDITION".equals(plan.nodes().get(source).type())) {
                    throw new InvalidPlan("Node " + index + " must specify a True or False dependency from its Condition source.");
                }
                edges.add(new WorkflowDefinition.Edge(ids.get(source), ids.get(index), WorkflowDefinition.Outcome.SUCCESS));
            }
        }
        var definition = new WorkflowDefinition(nodes, edges, WorkflowTrigger.MANUAL);
        var explicitSources = nodes.stream().filter(node -> node.config().sourceStepId() != null).map(WorkflowDefinition.Node::id).toList();
        if (!validator.validate(definition).isEmpty()) throw new InvalidPlan("The proposed workflow exceeds allowed configuration limits.");
        var structuralIssues = definition.structureIssues();
        if (!structuralIssues.isEmpty()) throw new InvalidPlan(structuralIssues.getFirst().message());
        if (definition.activationIssues().stream().anyMatch(issue -> "sourceStepId".equals(issue.field())
                && explicitSources.contains(issue.nodeId()))) {
            throw new InvalidPlan("A selected source is unavailable on at least one route to its activity.");
        }
        return new Draft(plan.name().strip(), plan.description().strip(), definition);
    }

    private static final class InvalidPlan extends RuntimeException {
        InvalidPlan(String message) { super(message); }
    }

    record Draft(String name, String description, WorkflowDefinition definition) {}
    private record Plan(@NotBlank @Size(max = 120) String name, @NotNull @Size(max = 1000) String description,
                        @NotNull @Size(min = 1, max = 8) List<@NotNull @Valid ProposedStep> nodes) {}
    private record ProposedStep(@NotBlank String type, @NotBlank String name, String method, String url,
                                @NotNull Integer sourceIndex, String instructions, String recipient, String subject, String message,
                                Boolean includeFailureDetails, List<@NotNull @Valid FieldMapping> mappings,
                                @NotNull @Size(max = 14) List<@NotNull @Valid ProposedDependency> dependencies,
                                @Valid WorkflowDefinition.ConditionRule rule,
                                @Size(max = WorkflowDefinition.MAX_AI_FIELDS) List<@NotNull @Valid ExtractionField> extractionFields,
                                @Size(max = WorkflowDefinition.MAX_AI_FIELDS) List<@NotNull @Valid Category> categories) {}
    private record ProposedDependency(@NotNull Integer from, @NotNull WorkflowDefinition.Outcome outcome) {}
}
