package com.veteransconnect.client;

import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.net.http.HttpClient;
import java.time.Duration;

final class ProviderTransport {
    private ProviderTransport() {}

    static JdkClientHttpRequestFactory create(int connectMs, int readMs) {
        if (connectMs < 1 || readMs < 1 || connectMs > 30_000 || readMs > 30_000) {
            throw new IllegalArgumentException("Provider timeouts must be between 1 and 30000 ms");
        }
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(connectMs))
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofMillis(readMs));
        return factory;
    }
}
