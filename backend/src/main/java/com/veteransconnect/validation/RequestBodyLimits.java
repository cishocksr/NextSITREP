package com.veteransconnect.validation;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.http.converter.HttpMessageNotReadableException;

@ControllerAdvice
public class RequestBodyLimits extends RequestBodyAdviceAdapter {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    public static final int MAX_BYTES = 65536;
    public static class TooLarge extends RuntimeException {}

    @Override
    public boolean supports(MethodParameter parameter, Type type, Class<? extends HttpMessageConverter<?>> converter) {
        return parameter.getParameterType().isRecord();
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter, Type type,
                                           Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        if (input.getHeaders().getContentLength() > MAX_BYTES) throw new TooLarge();
        byte[] bytes = input.getBody().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new TooLarge();
        // All current request records are flat strings/enums. Reject coercion and ambiguous duplicate keys.
        try {
            var root = JSON.readTree(bytes);
            if (root == null || !root.isObject()) throw new IllegalArgumentException();
            for (var component : parameter.getParameterType().getRecordComponents()) {
                var value = root.get(component.getName());
                if (value == null || value.isNull()) continue;
                if (!value.isString() || value.asString().indexOf(0) >= 0
                        || !StandardCharsets.UTF_8.newEncoder().canEncode(value.asString())) {
                    throw new InvalidField(component.getName());
                }
                if (component.getType().isEnum() && java.util.Arrays.stream(component.getType().getEnumConstants())
                        .noneMatch(option -> ((Enum<?>) option).name().equals(value.asString()))) {
                    throw new InvalidField(component.getName());
                }
            }
        } catch (JacksonException | IllegalArgumentException malformed) {
            throw new HttpMessageNotReadableException("Invalid request body", input);
        }
        return new HttpInputMessage() {
            private final InputStream body = new ByteArrayInputStream(bytes);
            @Override public InputStream getBody() { return body; }
            @Override public HttpHeaders getHeaders() { return input.getHeaders(); }
        };
    }
}
