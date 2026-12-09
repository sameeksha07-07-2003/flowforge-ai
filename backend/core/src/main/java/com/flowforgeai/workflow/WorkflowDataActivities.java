package com.flowforgeai.workflow;

import java.math.BigDecimal;
import java.util.List;

import com.flowforgeai.workflow.HttpActivity.Result;
import com.flowforgeai.workflow.WorkflowDefinition.ConditionRule;
import com.flowforgeai.workflow.WorkflowDefinition.FieldMapping;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

@Component
class WorkflowDataActivities {
    private static final int OUTPUT_LIMIT = 8_192;
    private final JsonMapper json;
    private final ObjectReader reader;

    WorkflowDataActivities(JsonMapper json) {
        this.json = json;
        reader = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    Result process(String input, List<FieldMapping> mappings) {
        JsonNode document = read(input);
        if (document == null) return error("Data Process needs complete JSON from the selected source.");
        var output = json.createObjectNode();
        for (var mapping : mappings) {
            JsonNode field = fieldAt(document, mapping.path());
            if (field.isMissingNode()) return error("Source output is missing the field " + mapping.path() + ".");
            output.set(mapping.outputName(), field);
        }
        String result = json.writeValueAsString(output);
        return result.length() > OUTPUT_LIMIT ? error("The mapped output is too large. Select fewer or smaller fields.")
                : new Result(null, result, null, false, true);
    }

    Result condition(String input, ConditionRule rule) {
        JsonNode document = read(input);
        if (document == null) return error("Condition needs complete JSON from the selected source.");
        JsonNode field = fieldAt(document, rule.path());
        if (field.isMissingNode()) return error("Source output is missing the field " + rule.path() + ".");
        int comparison;
        switch (rule.valueType()) {
            case "NUMBER" -> {
                if (!field.isNumber()) return wrongType(rule, "a number");
                comparison = field.decimalValue().compareTo(new BigDecimal(rule.value().strip()));
            }
            case "TEXT" -> {
                if (!field.isString()) return wrongType(rule, "text");
                comparison = field.asText().compareTo(rule.value());
            }
            case "BOOLEAN" -> {
                if (!field.isBoolean()) return wrongType(rule, "a Boolean");
                comparison = Boolean.compare(field.asBoolean(), Boolean.parseBoolean(rule.value()));
            }
            default -> { return error("The comparison value type is unavailable."); }
        }
        boolean matched = switch (rule.operator()) {
            case "EQ" -> comparison == 0;
            case "NE" -> comparison != 0;
            case "GT" -> comparison > 0;
            case "GTE" -> comparison >= 0;
            case "LT" -> comparison < 0;
            case "LTE" -> comparison <= 0;
            default -> throw new IllegalArgumentException("Unknown comparison operator");
        };
        return new Result(null, Boolean.toString(matched), matched ? "Condition evaluated to True." : "Condition evaluated to False.", false, true);
    }

    static boolean validValue(ConditionRule rule) {
        if (rule.value() == null) return false;
        return switch (rule.valueType()) {
            case "NUMBER" -> validNumber(rule.value());
            case "TEXT" -> true;
            case "BOOLEAN" -> "true".equals(rule.value()) || "false".equals(rule.value());
            default -> false;
        };
    }

    private static boolean validNumber(String value) {
        try {
            new BigDecimal(value.strip());
            return true;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private JsonNode read(String input) {
        if (input == null) return null;
        try {
            return reader.readTree(input);
        } catch (JacksonException invalid) {
            return null;
        }
    }

    private static JsonNode fieldAt(JsonNode document, String path) {
        return path.equals("$") ? document : document.at(path);
    }

    private static Result wrongType(ConditionRule rule, String expected) {
        return error("Condition expected " + expected + " at " + rule.path() + ".");
    }

    private static Result error(String detail) { return new Result(null, null, detail, false); }
}
