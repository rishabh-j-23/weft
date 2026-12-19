package dev.weft.demo.tools;

import dev.weft.config.WeftProperties;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * The tools call the demo's own CRM/refund endpoints back over HTTP on
 * {@code weft.base-url}, which is what makes the fully offline demo exercise real
 * network I/O (timeouts, pooled connections, retries) and lets the crash experiment
 * kill the app while a tool call is in flight.
 */
@Configuration(proxyBeanMethods = false)
public class DemoClientConfiguration {

    @Bean
    public RestClient weftDemoClient(RestClient.Builder builder, WeftProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(15));
        return builder.baseUrl(properties.baseUrl())
                .requestFactory(requestFactory)
                .build();
    }
}
