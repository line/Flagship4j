/*
 * Copyright 2026 LY Corporation
 *
 * LY Corporation licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package com.linecorp.flagship4j.javaflagr.clients;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.ProtocolException;
import java.net.URI;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.util.JsonParserDelegate;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import com.linecorp.flagship4j.javaflagr.configs.OpenFlagrConfig;
import com.linecorp.flagship4j.javaflagr.exceptions.OpenFlagrException;
import com.linecorp.flagship4j.javaflagr.models.EvaluationContext;
import com.linecorp.flagship4j.javaflagr.models.EvaluationResult;

import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

@Slf4j
public class DefaultOpenFlagrApiClient implements OpenFlagrApiClient {

    private static final MediaType MEDIA_TYPE_JSON = MediaType.parse("application/json; charset=utf-8");

    private static final long MAX_EVALUATION_RESPONSE_BYTES = 1024L * 1024;
    private static final int MAX_EVALUATION_JSON_DEPTH = 100;

    private static final String postEvaluationUrlPath = "/api/v1/evaluation";

    private final ObjectMapper objectMapper;

    private final OkHttpClient client;

    private HttpUrl postEvaluationUrl;

    public DefaultOpenFlagrApiClient(OpenFlagrConfig openFlagrConfig) {
        this.client = new OkHttpClient.Builder()
                .connectTimeout(openFlagrConfig.getConnectionTimeout())
                .readTimeout(openFlagrConfig.getReadTimeout())
                .writeTimeout(openFlagrConfig.getWriteTimeout())
                .callTimeout(openFlagrConfig.getCallTimeout())
                .addNetworkInterceptor(DefaultOpenFlagrApiClient::limitCompressedResponse)
                .build();
        // tolerate fields added by newer OpenFlagr servers so that a server-side
        // upgrade does not break deserialization and silently fall back to defaults
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

        buildUrls(openFlagrConfig.getEndpoint());
    }

    @Override
    @SuppressWarnings("deprecation")
    public EvaluationResult postEvaluation(EvaluationContext evaluationContext) {
        try {
            String evaluationContextJsonString = objectMapper.writeValueAsString(evaluationContext);

            // use deprecated method for Spring boot 2(okhttp 3.14.9) compatibility
            RequestBody body = RequestBody.create(MEDIA_TYPE_JSON, evaluationContextJsonString);
            log.debug("Request Body = {}", evaluationContextJsonString);
            Request request = new Request.Builder().url(postEvaluationUrl).post(body).build();
            
            EvaluationResult result = postEvaluation(request);
            log.debug("API EvaluationResult response = {}", result);
            return result;
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("invalidate evaluation context", ex);
        }
    }

    private EvaluationResult postEvaluation(Request request) {
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new OpenFlagrException("response from post evaluation execution is faliure");
            }
            Buffer body = new Buffer();
            boundedResponseSource(response.body()).readAll(body);
            try (JsonParser parser = new EvaluationResponseParser(
                    objectMapper.getFactory().createParser(body.inputStream()))) {
                return objectMapper.readValue(parser, EvaluationResult.class);
            }
        } catch (Exception ex) {
            throw new OpenFlagrException("failed to execute post evaluation", ex);
        }
    }

    @SuppressWarnings("deprecation")
    private static Response limitCompressedResponse(Interceptor.Chain chain) throws IOException {
        Response response = chain.proceed(chain.request());
        if (!response.isSuccessful() || !"gzip".equalsIgnoreCase(response.header("Content-Encoding"))) {
            return response;
        }

        // OkHttp's gzip decoder can buffer encoded data before yielding any decoded bytes.
        ResponseBody body = response.body();
        try {
            return response.newBuilder()
                           .body(ResponseBody.create(body.contentType(), body.contentLength(),
                                                     boundedResponseSource(body)))
                           .build();
        } catch (ProtocolException ex) {
            response.close();
            throw ex;
        }
    }

    private static BufferedSource boundedResponseSource(ResponseBody body) throws ProtocolException {
        if (body.contentLength() > MAX_EVALUATION_RESPONSE_BYTES) {
            throw responseTooLarge();
        }

        return Okio.buffer(new ForwardingSource(body.source()) {
            private long remaining = MAX_EVALUATION_RESPONSE_BYTES;

            @Override
            public long read(Buffer sink, long byteCount) throws IOException {
                // The extra byte distinguishes a body at the limit from a longer body.
                long bytesRead = super.read(sink, Math.min(byteCount, remaining + 1));
                if (bytesRead > remaining) {
                    throw responseTooLarge();
                }
                if (bytesRead != -1) {
                    remaining -= bytesRead;
                }
                return bytesRead;
            }
        });
    }

    private static ProtocolException responseTooLarge() {
        return new ProtocolException("evaluation response exceeds " + MAX_EVALUATION_RESPONSE_BYTES + " bytes");
    }

    private void buildUrls(URI endpoint) {
        try {
            this.postEvaluationUrl = HttpUrl.get(
                    URI.create(endpoint.toString() + postEvaluationUrlPath).normalize().toURL());
        } catch (MalformedURLException ex) {
            throw new IllegalArgumentException(
                    String.format("invalidate URL: %s", endpoint), ex);
        }
    }

    // Spring Boot 2 applications may supply Jackson versions older than StreamReadConstraints.
    private static final class EvaluationResponseParser extends JsonParserDelegate {
        private int depth;

        private EvaluationResponseParser(JsonParser parser) {
            super(parser);
        }

        @Override
        public JsonToken nextToken() throws IOException {
            JsonToken token = super.nextToken();
            if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                depth++;
                if (depth > MAX_EVALUATION_JSON_DEPTH) {
                    throw new JsonParseException(this,
                                                 "evaluation response exceeds JSON depth " + MAX_EVALUATION_JSON_DEPTH);
                }
            } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                depth--;
            }
            return token;
        }

        @Override
        public JsonToken nextValue() throws IOException {
            JsonToken token = nextToken();
            return token == JsonToken.FIELD_NAME ? nextToken() : token;
        }

        @Override
        public JsonParser skipChildren() throws IOException {
            if (currentToken() == JsonToken.START_OBJECT || currentToken() == JsonToken.START_ARRAY) {
                int parentDepth = depth - 1;
                // Skipped fields count toward the same nesting limit as deserialized fields.
                JsonToken token;
                do {
                    token = nextToken();
                } while (token != null && depth > parentDepth);
            }
            return this;
        }
    }

}
