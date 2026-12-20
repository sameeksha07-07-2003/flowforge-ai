package com.flowforgeai.workflow;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

record WorkflowDefinition(
        @NotNull @Size(max = 20) List<@NotNull @Valid Node> nodes,
        @NotNull @Size(max = 760) List<@NotNull @Valid Edge> edges,
        @Valid WorkflowTrigger trigger) {

    static final WorkflowDefinition EMPTY = new WorkflowDefinition(List.of(), List.of(), WorkflowTrigger.MANUAL);
    private static final Set<String> HTTP_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD");
    private static final Set<String> ACTIVITY_TYPES = Set.of("API_CALL", "AI_SUMMARY", "AI_EXTRACT", "AI_CLASSIFY", "SEND_EMAIL", "DATA_PROCESS", "CONDITION");
    private static final Set<String> REQUIRES_SOURCE = Set.of("AI_SUMMARY", "AI_EXTRACT", "AI_CLASSIFY", "DATA_PROCESS", "CONDITION");
    private static final Set<String> VALUE_TYPES = Set.of("TEXT", "NUMBER", "BOOLEAN");
    static final int MAX_AI_FIELDS = 10;
    static final int MAX_COORDINATE = 4000;

    static boolean aiActivity(String type) {
        return "AI_SUMMARY".equals(type) || "AI_EXTRACT".equals(type) || "AI_CLASSIFY".equals(type);
    }

    WorkflowDefinition {
        if (trigger == null) trigger = WorkflowTrigger.MANUAL;
    }

    record Node(@NotNull UUID id, @NotNull @Size(max = 30) String type,
                @NotNull @PositiveOrZero @Max(MAX_COORDINATE) Integer x,
                @NotNull @PositiveOrZero @Max(MAX_COORDINATE) Integer y,
                @NotNull @Valid ActivityConfig config) {}

    record ApiCall(String name, String method, String url) {}

    record ActivityConfig(@Size(max = 120) String name, @Size(max = 8) String method, @Size(max = 2048) String url,
                          UUID sourceStepId, @Size(max = 1200) String instructions, @Size(max = 254) String recipient,
                          @Size(max = 200) String subject, @Size(max = 4000) String message, Boolean includeFailureDetails,
                          @Size(max = 20) List<@NotNull @Valid FieldMapping> mappings, @Valid ConditionRule rule, UUID connectionId,
                          @Size(max = MAX_AI_FIELDS) List<@NotNull @Valid ExtractionField> extractionFields,
                          @Size(max = MAX_AI_FIELDS) List<@NotNull @Valid Category> categories) {
        ActivityConfig {
            name = clean(name);
            method = clean(method);
            url = clean(url);
            instructions = clean(instructions);
            recipient = clean(recipient);
            subject = clean(subject);
            message = clean(message);
            includeFailureDetails = Boolean.TRUE.equals(includeFailureDetails);
            mappings = mappings == null ? List.of() : mappings;
            extractionFields = extractionFields == null ? List.of() : extractionFields;
            categories = categories == null ? List.of() : categories;
        }

        ApiCall apiCall() { return new ApiCall(name, method, url); }

        boolean hasNullCharacter() {
            return containsNull(name, method, url, instructions, recipient, subject, message)
                    || mappings.stream().anyMatch(mapping -> containsNull(mapping.path(), mapping.name()))
                    || extractionFields.stream().anyMatch(field -> containsNull(field.name(), field.valueType(), field.description()))
                    || categories.stream().anyMatch(category -> containsNull(category.label(), category.description()))
                    || rule != null && containsNull(rule.path(), rule.operator(), rule.valueType(), rule.value());
        }
    }

    record ExtractionField(@Size(max = 64) String name, @Size(max = 16) String valueType, @Size(max = 300) String description) {
        ExtractionField {
            name = clean(name);
            valueType = clean(valueType);
            description = clean(description);
        }
    }

    record Category(@Size(max = 80) String label, @Size(max = 300) String description) {
        Category {
            label = clean(label);
            description = clean(description);
        }
    }

    record FieldMapping(@Size(max = 256) String path, @Size(max = 120) String name) {
        FieldMapping {
            path = Objects.requireNonNullElse(path, "");
            name = clean(name);
        }

        String outputName() {
            return name.isEmpty() && !path.equals("$")
                    ? path.substring(path.lastIndexOf('/') + 1).replace("~1", "/").replace("~0", "~") : name;
        }
    }

    record ConditionRule(@Size(max = 256) String path, @Size(max = 16) String operator,
                         @Size(max = 16) String valueType, @Size(max = 512) String value) {
        ConditionRule {
            path = Objects.requireNonNullElse(path, "");
            operator = clean(operator);
            valueType = clean(valueType);
        }
    }

    enum Outcome {
        SUCCESS, FAILURE, TRUE, FALSE;

        boolean decision() { return this == TRUE || this == FALSE; }
    }

    record Edge(@NotNull UUID from, @NotNull UUID to, Outcome outcome) {
        Edge {
            // Definitions saved before outcome routing used ordinary success dependencies.
            if (outcome == null) outcome = Outcome.SUCCESS;
        }
    }

    record Issue(UUID nodeId, String field, String message) {}

    List<Issue> structureIssues() {
        var issues = new ArrayList<Issue>();
        var stepTypes = new HashMap<UUID, String>();
        var outgoing = new HashMap<UUID, List<UUID>>();
        var incoming = new HashMap<UUID, Integer>();
        for (Node node : nodes) {
            if (outgoing.putIfAbsent(node.id(), new ArrayList<>()) != null) {
                issues.add(new Issue(node.id(), "id", "Every step needs a unique ID."));
            }
            incoming.put(node.id(), 0);
            stepTypes.put(node.id(), node.type());
            if (!ACTIVITY_TYPES.contains(node.type())) {
                issues.add(new Issue(node.id(), "type", "This step type is unavailable."));
            }
            if (node.config().hasNullCharacter()) {
                issues.add(new Issue(node.id(), "config", "Remove the invalid character from the step configuration."));
            }
            if (node.config().connectionId() != null && WorkflowConnections.Kind.forActivity(node.type()) == null) {
                issues.add(new Issue(node.id(), "connectionId", "This activity does not use a saved connection."));
            }
        }
        var seen = new HashSet<Edge>();
        for (Edge edge : edges) {
            if (!outgoing.containsKey(edge.from()) || !outgoing.containsKey(edge.to())) {
                issues.add(new Issue(null, "edges", "Each connection must link two steps on the canvas."));
            } else if (edge.from().equals(edge.to())) {
                issues.add(new Issue(edge.from(), "edges", "A step cannot connect to itself."));
            } else if (!seen.add(edge)) {
                issues.add(new Issue(edge.to(), "edges", "These steps are already connected."));
            } else if ("CONDITION".equals(stepTypes.get(edge.from())) != edge.outcome().decision()) {
                issues.add(new Issue(edge.from(), "edges", "Use True or False from a Condition and Success or Failure from other steps."));
            } else {
                outgoing.get(edge.from()).add(edge.to());
                incoming.merge(edge.to(), 1, Integer::sum);
            }
        }
        if (!issues.isEmpty()) return issues;

        var ready = new ArrayDeque<UUID>();
        incoming.forEach((id, count) -> { if (count == 0) ready.add(id); });
        int visited = 0;
        while (!ready.isEmpty()) {
            UUID id = ready.remove();
            visited++;
            for (UUID next : outgoing.get(id)) {
                if (incoming.merge(next, -1, Integer::sum) == 0) ready.add(next);
            }
        }
        return visited == nodes.size() ? List.of() : List.of(new Issue(null, "edges", "Remove the circular dependency."));
    }

    List<Issue> activationIssues() {
        var issues = new ArrayList<>(structureIssues());
        var routes = issues.isEmpty() ? new WorkflowRoutes(this) : null;
        issues.addAll(trigger.issues());
        if (nodes.isEmpty()) issues.add(new Issue(null, "nodes", "Add at least one step."));
        for (Node node : nodes) {
            var config = node.config();
            if (config.name().isBlank()) issues.add(new Issue(node.id(), "name", "Enter a step name."));
            if ("API_CALL".equals(node.type())) {
                if (!HTTP_METHODS.contains(config.method())) issues.add(new Issue(node.id(), "method", "Choose an HTTP method."));
                if (!validUrl(config.url())) issues.add(new Issue(node.id(), "url", "Enter an HTTP or HTTPS URL without credentials or a fragment."));
            }
            if (REQUIRES_SOURCE.contains(node.type())
                    || "SEND_EMAIL".equals(node.type()) && config.sourceStepId() != null) {
                var sourceEdges = edges.stream().filter(edge -> edge.to().equals(node.id()) && edge.from().equals(config.sourceStepId())).toList();
                if (sourceEdges.isEmpty() || sourceEdges.stream().anyMatch(edge -> edge.outcome() == Outcome.FAILURE)) {
                    issues.add(new Issue(node.id(), "sourceStepId", "Connect and select a source step using Success, True, or False."));
                } else if (routes != null && !routes.sourceAvailable(node.id(), config.sourceStepId())) {
                    issues.add(new Issue(node.id(), "sourceStepId", "Choose source output available on every route to this step."));
                }
            }
            if ("DATA_PROCESS".equals(node.type())) validateMappings(node, issues);
            if ("AI_EXTRACT".equals(node.type())) validateExtraction(node, issues);
            if ("AI_CLASSIFY".equals(node.type())) validateCategories(node, issues);
            if ("CONDITION".equals(node.type())) {
                validateRule(node, issues);
                validateStructuredCondition(node, issues);
            }
            if ("SEND_EMAIL".equals(node.type())) validateEmail(node, issues);
        }
        return issues;
    }

    private static void validateMappings(Node node, List<Issue> issues) {
        var names = new HashSet<String>();
        var mappings = node.config().mappings();
        if (mappings.isEmpty()) issues.add(new Issue(node.id(), "mappings", "Add at least one field to keep."));
        for (int index = 0; index < mappings.size(); index++) {
            var mapping = mappings.get(index);
            String field = "mappings." + index;
            if (!validPath(mapping.path())) {
                issues.add(new Issue(node.id(), field + ".path", "Use a field path like /post/id or $ for the whole output."));
            } else if (mapping.outputName().isBlank() || mapping.outputName().length() > 120 || !names.add(mapping.outputName())) {
                issues.add(new Issue(node.id(), field + ".name", "Give this field a unique output name of up to 120 characters."));
            }
        }
    }

    private static void validateRule(Node node, List<Issue> issues) {
        var rule = node.config().rule();
        if (rule == null || !validPath(rule.path())) {
            issues.add(new Issue(node.id(), "rule.path", "Use a field path like /post/id or $ for the whole output."));
        }
        if (rule == null) return;
        boolean equality = Set.of("EQ", "NE").contains(rule.operator());
        if (!equality && !(rule.valueType().equals("NUMBER") && Set.of("GT", "GTE", "LT", "LTE").contains(rule.operator()))) {
            issues.add(new Issue(node.id(), "rule.operator", "Choose a comparison supported by this value type."));
        }
        if (!WorkflowDataActivities.validValue(rule)) {
            issues.add(new Issue(node.id(), "rule.value", "Enter a valid comparison value for the selected type."));
        }
    }

    private static void validateExtraction(Node node, List<Issue> issues) {
        var fields = node.config().extractionFields();
        if (fields.isEmpty()) issues.add(new Issue(node.id(), "extractionFields", "Add at least one field to extract."));
        var names = new HashSet<String>();
        for (int index = 0; index < fields.size(); index++) {
            var field = fields.get(index);
            String prefix = "extractionFields." + index;
            if (!field.name().matches("[A-Za-z][A-Za-z0-9_]{0,63}") || !names.add(field.name())) {
                issues.add(new Issue(node.id(), prefix + ".name", "Use a unique field name starting with a letter, with only letters, numbers, and underscores."));
            }
            if (!VALUE_TYPES.contains(field.valueType())) {
                issues.add(new Issue(node.id(), prefix + ".valueType", "Choose Text, Number, or Boolean."));
            }
        }
    }

    private static void validateCategories(Node node, List<Issue> issues) {
        var categories = node.config().categories();
        if (categories.size() < 2) issues.add(new Issue(node.id(), "categories", "Add at least two categories."));
        var labels = new HashSet<String>();
        for (int index = 0; index < categories.size(); index++) {
            var category = categories.get(index);
            if (category.label().isBlank() || category.label().chars().anyMatch(Character::isISOControl)
                    || !labels.add(category.label().toLowerCase(Locale.ROOT))) {
                issues.add(new Issue(node.id(), "categories." + index + ".label", "Enter a unique, single-line category label."));
            }
        }
    }

    private void validateStructuredCondition(Node node, List<Issue> issues) {
        var rule = node.config().rule();
        if (rule == null || node.config().sourceStepId() == null || !validPath(rule.path())) return;
        var source = nodes.stream().filter(step -> step.id().equals(node.config().sourceStepId())).findFirst().orElse(null);
        if (source == null) return;
        if ("AI_CLASSIFY".equals(source.type())) {
            if (!"/label".equals(rule.path())) {
                issues.add(new Issue(node.id(), "rule.path", "AI Classify returns a category at /label."));
            } else if (!"TEXT".equals(rule.valueType())) {
                issues.add(new Issue(node.id(), "rule.valueType", "Compare the category as Text."));
            } else if (source.config().categories().stream().noneMatch(category -> category.label().equals(rule.value()))) {
                issues.add(new Issue(node.id(), "rule.value", "Choose one of the configured category labels."));
            }
        } else if ("AI_EXTRACT".equals(source.type())) {
            var field = source.config().extractionFields().stream().filter(item -> ("/" + item.name()).equals(rule.path())).findFirst();
            if (field.isEmpty()) issues.add(new Issue(node.id(), "rule.path", "Choose a field defined in AI Extract."));
            else if (!field.orElseThrow().valueType().equals(rule.valueType())) {
                issues.add(new Issue(node.id(), "rule.valueType", "Use the data type configured for this extracted field."));
            }
        }
    }

    private static boolean validPath(String path) {
        return path.equals("$") || path.startsWith("/") && !path.matches("(?s).*~(?![01]).*");
    }

    private static String clean(String value) { return Objects.requireNonNullElse(value, "").strip(); }

    private static boolean containsNull(String... values) {
        for (String value : values) if (value != null && value.indexOf(0) >= 0) return true;
        return false;
    }

    private void validateEmail(Node node, List<Issue> issues) {
        var config = node.config();
        if (!config.recipient().matches("[^\\s@,<>]+@[^\\s@,<>]+\\.[^\\s@,<>]+")) {
            issues.add(new Issue(node.id(), "recipient", "Enter one recipient email address."));
        }
        if (config.subject().isBlank() || config.subject().contains("\n") || config.subject().contains("\r")) {
            issues.add(new Issue(node.id(), "subject", "Enter a single-line email subject."));
        }
        if (config.message().isBlank() && config.sourceStepId() == null && !config.includeFailureDetails()) {
            issues.add(new Issue(node.id(), "message", "Enter a message, choose source output, or include failure details."));
        }
        if (config.includeFailureDetails() && edges.stream().noneMatch(edge -> edge.to().equals(node.id()) && edge.outcome() == Outcome.FAILURE)) {
            issues.add(new Issue(node.id(), "includeFailureDetails", "Connect a Failure arrow to include failure details."));
        }
    }

    private static boolean validUrl(String value) {
        try {
            URI uri = URI.create(value);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null
                    && (uri.getPort() == -1 || uri.getPort() >= 1 && uri.getPort() <= 65535);
        } catch (IllegalArgumentException invalidUrl) {
            return false;
        }
    }
}
