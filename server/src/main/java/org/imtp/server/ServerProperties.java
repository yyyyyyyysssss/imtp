package org.imtp.server;

import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.ServerModel;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "im.server")
@Getter
@Setter
public class ServerProperties {

    private String host;
    private Integer port;
    private Configuration configuration = new Configuration();
    private WebSocketConfig websocket = new WebSocketConfig();

    @Override
    public String toString() {
        return "ServerProperties{" +
                "host='" + host + '\'' +
                ", port=" + port +
                '}';
    }

    @Getter
    @Setter
    public static class Configuration {
        private ServerModel model;
        private String id;
    }

    @Getter
    @Setter
    public static class WebSocketConfig {
        private String host;
        private Integer port;
    }
}
