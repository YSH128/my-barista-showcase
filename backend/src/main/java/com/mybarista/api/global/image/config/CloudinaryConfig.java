package com.mybarista.api.global.image.config;

import com.cloudinary.Cloudinary;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.util.HashMap;
import java.util.Map;

@Configuration
public class CloudinaryConfig {

    @Value("${cloudinary.cloud-name:dummy-cloud}")
    private String cloudName;

    @Value("${cloudinary.api-key:dummy-key}")
    private String apiKey;

    @Value("${cloudinary.api-secret:dummy-secret}")
    private String apiSecret;

    @Value("${cloudinary.http.max-total:40}")
    private int maxTotal = 40;

    @Value("${cloudinary.http.default-max-per-route:20}")
    private int defaultMaxPerRoute = 20;

    @Value("${cloudinary.http.validate-after-inactivity-ms:2000}")
    private int validateAfterInactivityMs = 2000;

    @Bean(destroyMethod = "close")
    @Profile("mvp")
    public PoolingHttpClientConnectionManager cloudinaryConnectionManager() {
        PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();
        connectionManager.setMaxTotal(maxTotal);
        connectionManager.setDefaultMaxPerRoute(defaultMaxPerRoute);
        connectionManager.setValidateAfterInactivity(validateAfterInactivityMs);
        return connectionManager;
    }

    @Bean
    public Cloudinary cloudinary(ObjectProvider<PoolingHttpClientConnectionManager> connectionManagerProvider) {
        Map<String, Object> config = new HashMap<>();
        config.put("cloud_name", cloudName);
        config.put("api_key", apiKey);
        config.put("api_secret", apiSecret);

        PoolingHttpClientConnectionManager connectionManager = connectionManagerProvider.getIfAvailable();
        if (connectionManager != null) {
            // Configuration.update(Map)은 최상위 connectionManager 키를 무시하므로 properties 하위 맵으로 전달한다.
            config.put("properties", Map.of("connectionManager", connectionManager));
        }

        return new Cloudinary(config);
    }
}
