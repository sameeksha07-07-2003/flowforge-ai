package com.flowforgeai.workflow;

/** Executes a configured HTTP step. Results are recorded against the approved version's step. */
interface HttpActivity {
    Result execute(WorkflowDefinition.ApiCall call, String bearer);

    default Result execute(WorkflowDefinition.ApiCall call) { return execute(call, null); }

    static boolean replayable(String method) {
        return "GET".equals(method) || "HEAD".equals(method);
    }

    record Result(Integer statusCode, String output, String detail, boolean retryable, boolean succeeded) {
        Result(Integer statusCode, String output, String detail, boolean retryable) {
            this(statusCode, output, detail, retryable, statusCode != null && statusCode >= 200 && statusCode < 300);
        }
    }
}
