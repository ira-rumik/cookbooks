package ai.rumik.silk.cookbook;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * Spring Boot bridge: browser ⇄ Spring Boot ⇄ Silk realtime socket.
 *
 * <pre>
 *   WS   /ws/agent          browser sends raw PCM (binary); the server registers a call,
 *                           connects to Silk, relays audio both ways and forwards the
 *                           control events (transcripts, interruption, …) as JSON.
 *   POST /api/agent-token   mint a single-use token for clients that connect directly.
 *
 *   ./mvnw spring-boot:run   then open http://localhost:8000
 * </pre>
 */
@SpringBootApplication
@EnableConfigurationProperties(SilkProperties.class)
@EnableWebSocket
public class SilkBridgeApplication implements WebSocketConfigurer {

  private final AgentBridgeHandler bridge;

  SilkBridgeApplication(AgentBridgeHandler bridge) {
    this.bridge = bridge;
  }

  @Override
  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    registry.addHandler(bridge, "/ws/agent");   // same-origin only by default: the page is served from here
  }

  public static void main(String[] args) {
    SpringApplication.run(SilkBridgeApplication.class, args);
  }
}
