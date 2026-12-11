package org.imtp.desktop;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.ServerModel;
import org.imtp.desktop.enums.LoadBalancerType;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

@Slf4j
@Getter
public class Config {

    private final String host;
    private final Integer port;
    private final ServerModel model;
    private final LoadBalancerType loadBalancerType;
    private final String apiHost;
    private final String serviceDiscoveryUrl;

    // WebRTC STUN / TURN 配置
    private final String webrtcStun;
    private final String webrtcTurnUrl;
    private final String webrtcTurnUsername;
    private final String webrtcTurnCredential;

    private static volatile Config config;
    private static final Lock LOCK = new ReentrantLock();

    private Config() {
        Properties props = new Properties();
        File externalFile = new File("./config.properties");
        if (externalFile.exists()) {
            log.info("Loading external config.properties from {}", externalFile.getAbsolutePath());
            try (InputStream is = new FileInputStream(externalFile);
                 InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                props.load(reader);
            } catch (IOException e) {
                log.error("Failed to read external config.properties", e);
            }
        }
        if (props.isEmpty()) {
            log.info("Loading classpath config.properties");
            try (InputStream is = Config.class.getClassLoader().getResourceAsStream("config.properties")) {
                if (is != null) {
                    try (InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                        props.load(reader);
                    }
                }
            } catch (IOException e) {
                log.error("Failed to read classpath config.properties", e);
            }
        }

        this.host = props.getProperty("server.host", "127.0.0.1").trim();
        this.port = Integer.parseInt(props.getProperty("server.port", "2921").trim());
        this.model = ServerModel.valueOf(props.getProperty("server.model", "host").trim().toUpperCase());
        this.loadBalancerType = LoadBalancerType.valueOf(
                props.getProperty("server.loadBalancer", "random").trim().toUpperCase());
        this.apiHost = props.getProperty("api.host", "http://127.0.0.1:9090").trim();
        String discoveryRaw = props.getProperty("api.serviceDiscovery.url", this.apiHost + "/service/discovery").trim();
        this.serviceDiscoveryUrl = discoveryRaw.replace("${api.host}", this.apiHost);

        this.webrtcStun = props.getProperty("webrtc.stun", "stun:ys0921.top:25349").trim();
        this.webrtcTurnUrl = props.getProperty("webrtc.turn.url", "turn:ys0921.top:23478").trim();
        this.webrtcTurnUsername = props.getProperty("webrtc.turn.username", "ys").trim();
        this.webrtcTurnCredential = props.getProperty("webrtc.turn.credential", "Yan@136156").trim();

        log.info("Config initialized: {}", this);
    }

    public static Config getInstance() {
        if (config == null) {
            LOCK.lock();
            try {
                if (config == null) {
                    config = new Config();
                }
            } finally {
                LOCK.unlock();
            }
        }
        return config;
    }

    @Override
    public String toString() {
        return "Config{" +
                "host='" + host + '\'' +
                ", port=" + port +
                ", model=" + model +
                ", apiHost='" + apiHost + '\'' +
                ", webrtcStun='" + webrtcStun + '\'' +
                '}';
    }
}
