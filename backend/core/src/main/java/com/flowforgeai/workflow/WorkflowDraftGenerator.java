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
            Turn the request into a FlowForge workflow draft with one to eight steps. Use zero-based step indexes.
            Include only the steps needed for the request. Fetching one API response and summarizing it needs exactly two steps and one edge.
            Every edge goes from an earlier step to a later step. Use SUCCESS or FAILURE for activity outcomes and
            TRUE or FALSE for Condition outcomes. Use -1 for sourceIndex when there is no source. A source must also
            have a direct non-failure edge into the receiving step. Use JSON Pointer paths such as /userId for fields.
            Only use URLs and recipients provided in the request. Leave missing values empty for the user to fill in.
            Use AI_EXTRACT for typed fields; configure extractionFields with name, valueType (TEXT, NUMBER, BOOLEAN),
            and description. Use AI_CLASSIFY for categories; configure categories with label and description.
            To route classification results connect a Condition with sourceIndex pointing to AI_CLASSIFY,
            path /label, valueType TEXT, and an exact category label. AI Extract fields use paths like /amount.
            For irrelevant fields use empty strings, empty arrays, false, or a null rule. Never include credentials.
            Return only the requested JSON object. The user will review the draft before activation.
            """;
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
        ((ObjectNode) localNodes.path("items")).putArray("required").add("type").add("name").add("sourceIndex");
        ((ObjectNode) localSchema.path("properties").path("edges")).put("maxItems", 12);
    }

    Draft generate(String prompt) {
        var result = providers.generateDraft(prompt, INSTRUCTIONS, schema, localSchema);
        if (!result.succeeded()) {
            HttpStatus status = result.statusCode() != null && result.statusCode() == 429
                    ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.SERVICE_UNAVAILABLE;
            throw new ResponseStatusException(status, result.detail());
        }
        Plan plan;
        try {
            plan = json.readValue(result.output(), Plan.class);
        } catch (JacksonException invalid) {
            throw invalidDraft();
        }
        if (plan == null || !validator.validate(plan).isEmpty() || plan.name().indexOf(0) >= 0 || plan.description().indexOf(0) >= 0) {
            throw invalidDraft();
        }

        List<UUID> ids = plan.nodes().stream().map(step -> UUID.randomUUID()).toList();
        var nodes = new ArrayList<WorkflowDefinition.Node>();
        for (int index = 0; index < ids.size(); index++) {
            ProposedStep step = plan.nodes().get(index);
            int source = step.sourceIndex();
            if (source < -1 || source >= index) throw invalidDraft();
            var config = new WorkflowDefinition.ActivityConfig(step.name(), step.method(), step.url(), source == -1 ? null : ids.get(source),
                    step.instructions(), step.recipient(), step.subject(), step.message(), step.includeFailureDetails(), step.mappings(), step.rule(), null,
                    step.extractionFields(), step.categories());
            nodes.add(new WorkflowDefinition.Node(ids.get(index), step.type(), 48 + index % 4 * 250, 36 + index / 4 * 155, config));
        }
        var edges = new ArrayList<WorkflowDefinition.Edge>();
        for (ProposedEdge edge : plan.edges()) {
            if (edge.from() < 0 || edge.to() <= edge.from() || edge.to() >= ids.size()) throw invalidDraft();
            edges.add(new WorkflowDefinition.Edge(ids.get(edge.from()), ids.get(edge.to()), edge.outcome()));
        }
        var definition = new WorkflowDefinition(nodes, edges, WorkflowTrigger.MANUAL);
        var explicitSources = nodes.stream().filter(node -> node.config().sourceStepId() != null).map(WorkflowDefinition.Node::id).toList();
        if (!validator.validate(definition).isEmpty() || !definition.structureIssues().isEmpty()
                || definition.activationIssues().stream().anyMatch(issue -> "sourceStepId".equals(issue.field())
                && explicitSources.contains(issue.nodeId()))) throw invalidDraft();
        return new Draft(plan.name().strip(), plan.description().strip(), definition);
    }

    private static ResponseStatusException invalidDraft() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "The AI did not return a valid draft. Try a shorter description with the steps and branches you want.");
    }

    record Draft(String name, String description, WorkflowDefinition definition) {}
    private record Plan(@NotBlank @Size(max = 120) String name, @NotNull @Size(max = 1000) String description,
                        @NotNull @Size(min = 1, max = 8) List<@NotNull @Valid ProposedStep> nodes,
                        @NotNull @Size(max = 56) List<@NotNull @Valid ProposedEdge> edges) {}
    private record ProposedStep(@NotBlank String type, @NotBlank String name, String method, String url,
                                @NotNull Integer sourceIndex, String instructions, String recipient, String subject, String message,
                                Boolean includeFailureDetails, List<@NotNull @Valid FieldMapping> mappings,
                                @Valid WorkflowDefinition.ConditionRule rule,
                                @Size(max = WorkflowDefinition.MAX_AI_FIELDS) List<@NotNull @Valid ExtractionField> extractionFields,
                                @Size(max = WorkflowDefinition.MAX_AI_FIELDS) List<@NotNull @Valid Category> categories) {}
    private record ProposedEdge(@NotNull Integer from, @NotNull Integer to, @NotNull WorkflowDefinition.Outcome outcome) {}
}
