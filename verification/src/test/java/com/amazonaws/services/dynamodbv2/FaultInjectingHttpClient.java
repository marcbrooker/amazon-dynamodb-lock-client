package com.amazonaws.services.dynamodbv2;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.http.apache.ApacheHttpClient;

/**
 * An HTTP client for the real AWS SDK that injects faults per attempt, in front of a real HTTP client talking to
 * DynamoDB Local. The SDK's own retry logic runs on top, unchanged, so tests see exactly what the SDK does with each
 * fault: whether it retries, how many times, and what it finally throws.
 * <p>
 * The faults match {@link SimDynamoDb.Fault}, so the same script can be run against the fake and the real stack.
 */
final class FaultInjectingHttpClient implements SdkHttpClient {
    enum Fault {
        /** Forward the request and return the answer. */
        PASS,
        /** Fail before forwarding (a connection error): the request never reaches DynamoDB. */
        DROP_REQUEST,
        /** Forward the request, discard the answer and fail (connection reset): applied, but the client can't know. */
        DROP_RESPONSE,
        /** Answer 400 ProvisionedThroughputExceededException without forwarding. */
        THROTTLE,
        /** Answer 500 InternalServerError without forwarding. */
        E500_BEFORE,
        /** Forward the request, then answer 500 InternalServerError: applied, answered with an error. */
        E500_AFTER,
        /** Answer 503 without forwarding. */
        E503,
    }

    private final SdkHttpClient delegate = ApacheHttpClient.builder().build();
    private final Deque<Fault> script = new ArrayDeque<>();
    private final List<String> attempts = Collections.synchronizedList(new ArrayList<>());

    /** The next attempts (of any call) get these faults, in order; then PASS. */
    synchronized void script(final Fault... faults) {
        this.script.addAll(Arrays.asList(faults));
    }

    synchronized void clearScript() {
        this.script.clear();
    }

    private synchronized Fault next() {
        return this.script.isEmpty() ? Fault.PASS : this.script.removeFirst();
    }

    /** "Operation Fault" for each attempt so far. */
    List<String> attempts() {
        synchronized (this.attempts) {
            return new ArrayList<>(this.attempts);
        }
    }

    void clearAttempts() {
        this.attempts.clear();
    }

    private static HttpExecuteResponse answer(final int status, final String type, final String message) {
        final byte[] body = ("{\"__type\":\"" + type + "\",\"message\":\"" + message + "\"}").getBytes(StandardCharsets.UTF_8);
        return HttpExecuteResponse.builder()
            .response(SdkHttpResponse.builder().statusCode(status)
                .putHeader("Content-Type", "application/x-amz-json-1.0")
                .putHeader("x-amzn-RequestId", "injected-fault")
                .putHeader("Content-Length", String.valueOf(body.length))
                .build())
            .responseBody(AbortableInputStream.create(new ByteArrayInputStream(body)))
            .build();
    }

    private static void drain(final HttpExecuteResponse r) throws IOException {
        if (r.responseBody().isPresent()) {
            try (InputStream in = r.responseBody().get()) {
                final byte[] buf = new byte[4096];
                while (in.read(buf) >= 0) {
                    // discard
                }
            }
        }
    }

    @Override
    public ExecutableHttpRequest prepareRequest(final HttpExecuteRequest request) {
        return new ExecutableHttpRequest() {
            @Override
            public HttpExecuteResponse call() throws IOException {
                final String target = request.httpRequest().firstMatchingHeader("X-Amz-Target").orElse("?")
                    .replace("DynamoDB_20120810.", "");
                final Fault f = next();
                FaultInjectingHttpClient.this.attempts.add(target + " " + f);
                switch (f) {
                    case DROP_REQUEST:
                        throw new IOException("injected: request lost");
                    case THROTTLE:
                        return answer(400, "com.amazonaws.dynamodb.v20120810#ProvisionedThroughputExceededException", "injected throttle");
                    case E500_BEFORE:
                        return answer(500, "com.amazonaws.dynamodb.v20120810#InternalServerError", "injected 500");
                    case E503:
                        return answer(503, "com.amazonaws.dynamodb.v20120810#ServiceUnavailableException", "injected 503");
                    default:
                        break;
                }
                final HttpExecuteResponse r = FaultInjectingHttpClient.this.delegate.prepareRequest(request).call();
                if (f == Fault.PASS) {
                    return r;
                }
                drain(r);
                if (f == Fault.DROP_RESPONSE) {
                    throw new IOException("injected: response lost");
                }
                return answer(500, "com.amazonaws.dynamodb.v20120810#InternalServerError", "injected 500 after apply");
            }

            @Override
            public void abort() {
            }
        };
    }

    @Override
    public String clientName() {
        return "FaultInjecting";
    }

    @Override
    public void close() {
        this.delegate.close();
    }
}
