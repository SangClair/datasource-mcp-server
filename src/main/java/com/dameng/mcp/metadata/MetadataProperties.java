package com.dameng.mcp.metadata;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

@Component
@Data
@ConfigurationProperties("mcp.metadata")
public class MetadataProperties {
    private String path = Path.of(System.getProperty("user.home"), ".dameng-mcp", "metadata").toString();
    private Duration refreshInterval = Duration.ofHours(6);
    private boolean prewarm;
    private boolean autoServer = true;
    private Map<String,List<String>> schemas = new LinkedHashMap<>();
}
