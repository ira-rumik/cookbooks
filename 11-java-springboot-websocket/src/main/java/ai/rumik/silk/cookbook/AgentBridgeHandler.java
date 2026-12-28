package ai.rumik.silk.cookbook;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

/**
 * WS /ws/agent: the browser sends raw PCM (binary, 24 kHz mono s16le) and JSON control frames;
 * the server registers a call, connects to Silk and relays both ways. The browser never sees a token.
 */
@Component
class AgentBridgeHandler extends AbstractWebSocketHandler {

  private static final Logger log = LoggerFactory.getLogger(AgentBridgeHandler.class);
  private static final String CALL = "silk.call";

  private final SilkApi silk;

  AgentBridgeHandler(SilkApi silk) {
    this.silk = silk;
  }

  @Override
  public void afterConnectionEstablished(WebSocketSession session) {
    // Silk's thread and this one both send to the browser; the decorator serialises them.
    // The small buffer means stale agent audio can't pile up behind an interruption.
    WebSocketSession browser = new ConcurrentWebSocketSessionDecorator(session, 10_000, 256 * 1024);
    Thread.ofVirtual().start(() -> start(session, browser));   // register + connect without blocking Tomcat
  }

  // 1. register + connect (server-to-server)
  private void start(WebSocketSession session, WebSocketSession browser) {
    Relay relay = new Relay(browser);
    try {
      SilkRealtimeSession call = silk.openSession(silk.registerCall(), relay);
      session.getAttributes().put(CALL, call);               // before connect, so no early audio is lost
      relay.callId = call.connect();                         // session.created is forwarded by the relay
      log.info("[bridge] call {} started", relay.callId);
      if (!session.isOpen()) call.close();                   // the browser left while we were connecting
    } catch (SilkApi.CallException e) {
      session.getAttributes().remove(CALL);
      send(browser, error(e.code(), e.getMessage()));
      closeQuietly(browser, new CloseStatus(4000));
    }
  }

  // 3. browser → Silk: binary = PCM 24 kHz mono, text = control frames
  @Override
  protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
    SilkRealtimeSession call = (SilkRealtimeSession) session.getAttributes().get(CALL);
    if (call == null) return;
    ByteBuffer payload = message.getPayload().duplicate();
    byte[] pcm = new byte[payload.remaining()];
    payload.get(pcm);
    call.sendAudio(pcm);
  }

  @Override
  protected void handleTextMessage(WebSocketSession session, TextMessage message) {
    SilkRealtimeSession call = (SilkRealtimeSession) session.getAttributes().get(CALL);
    if (call == null) return;
    var frame = SilkApi.parseOrEmpty(message.getPayload());
    switch (frame.path("type").asString("")) {
      case "input_text.send" -> call.sendText(frame.path("text").asString(""));
      case "session.close" -> call.close();                  // Silk answers session.closed, then closes
      default -> log.debug("ignoring browser frame {}", message.getPayload());
    }
  }

  @Override
  public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
    SilkRealtimeSession call = (SilkRealtimeSession) session.getAttributes().get(CALL);
    if (call != null) call.close();                          // tab closed: hang up so billing stops
  }

  // 2. Silk → browser: audio as binary frames, everything else as the original JSON text
  private static final class Relay implements SilkRealtimeSession.Listener {
    private final WebSocketSession browser;
    volatile String callId = "?";

    Relay(WebSocketSession browser) {
      this.browser = browser;
    }

    @Override
    public void onAudio(byte[] pcm) {
      send(browser, new BinaryMessage(pcm));
    }

    @Override
    public void onEvent(String type, String json) {
      send(browser, new TextMessage(json));
    }

    @Override
    public void onClosed(int code, String reason) {
      if (code != CloseStatus.NORMAL.getCode()) send(browser, error("close_" + code, "socket closed with " + code));
      closeQuietly(browser, CloseStatus.NORMAL);
      log.info("[bridge] call {} ended ({})", callId, code);
    }
  }

  private static TextMessage error(String code, String message) {
    return new TextMessage(SilkApi.JSON.writeValueAsString(Map.of("type", "error", "code", code, "message", message)));
  }

  // The browser may already be gone (tab closed, server shutting down): that is not an error.
  private static void send(WebSocketSession browser, WebSocketMessage<?> message) {
    if (!browser.isOpen()) return;
    try {
      browser.sendMessage(message);
    } catch (IOException | RuntimeException e) {
      log.debug("browser gone, dropped a frame: {}", e.toString());
    }
  }

  private static void closeQuietly(WebSocketSession browser, CloseStatus status) {
    if (!browser.isOpen()) return;
    try {
      browser.close(status);
    } catch (IOException | RuntimeException e) {
      log.debug("browser already closed: {}", e.toString());
    }
  }
}
