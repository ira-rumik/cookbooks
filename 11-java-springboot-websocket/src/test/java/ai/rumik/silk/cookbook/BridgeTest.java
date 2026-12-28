package ai.rumik.silk.cookbook;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The bridge end to end, against a fake Silk running in the same server: the fake answers
 * POST /v1/register-call and serves the realtime socket at /v1/agent/connect. A JDK WebSocket
 * client plays the browser. No real Silk calls, no credentials.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ExtendWith(OutputCaptureExtension.class)
class BridgeTest {

  static final int PORT = freePort();
  static final ObjectMapper JSON = new ObjectMapper();
  static final Duration WAIT = Duration.ofSeconds(5);

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("server.port", () -> PORT);
    r.add("silk.base-url", () -> "http://localhost:" + PORT);
    r.add("silk.api-key", () -> "rk_test_dummy");
    r.add("silk.agent-id", () -> "ua_test");
  }

  @Autowired FakeSilk silk;
  Browser browser;

  @BeforeEach
  void reset() {
    silk.reset();
  }

  @AfterEach
  void closeBrowser() {
    if (browser != null) browser.ws.abort();
  }

  // ------------------------------------------------------------------ tests

  @Test
  void startForwardsSessionCreated() throws Exception {
    browser = Browser.connect();
    JsonNode created = browser.nextJson();
    assertThat(created.path("type").asString()).isEqualTo("session.created");
    assertThat(created.path("call_id").asString()).isEqualTo("call-test");
    assertThat(silk.lastAuthorization.get()).isEqualTo("Bearer rk_test_dummy");
  }

  @Test
  void audioIsRelayedBothWays() throws Exception {
    browser = startedCall();

    byte[] up = pcmFrame(1);
    browser.ws.sendBinary(ByteBuffer.wrap(up), true).join();
    JsonNode append = silk.nextFrame();
    assertThat(append.path("type").asString()).isEqualTo("input_audio_buffer.append");
    assertThat(Base64.getDecoder().decode(append.path("audio").asString())).isEqualTo(up);

    byte[] down = pcmFrame(7);
    silk.send(Map.of("type", "output_audio.delta", "audio", Base64.getEncoder().encodeToString(down)));
    assertThat(browser.next()).isEqualTo(down);
  }

  @Test
  void interruptionIsForwarded() throws Exception {
    browser = startedCall();
    silk.send(Map.of("type", "interruption"));
    assertThat(browser.nextJson().path("type").asString()).isEqualTo("interruption");
  }

  @Test
  void hangUpForwardsSessionClosedThenCloses1000() throws Exception {
    browser = startedCall();
    browser.ws.sendText("{\"type\":\"session.close\"}", true).join();

    assertThat(silk.nextFrame().path("type").asString()).isEqualTo("session.close");
    JsonNode closed = browser.nextJson();
    assertThat(closed.path("type").asString()).isEqualTo("session.closed");
    assertThat(closed.path("reason").asString()).isEqualTo("client_requested");
    assertThat(browser.closeCode.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(1000);
  }

  @Test
  void silentSilkOnHangUpFallsBackAfterTwoSeconds() throws Exception {
    silk.silentOnClose = true;
    browser = startedCall();
    long t0 = System.nanoTime();
    browser.ws.sendText("{\"type\":\"session.close\"}", true).join();

    assertThat(silk.nextFrame().path("type").asString()).isEqualTo("session.close");
    int code = browser.closeCode.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

    assertThat(code).isEqualTo(1000);
    assertThat(elapsedMs).isBetween(1_800L, 4_500L);
    assertThat(browser.inbox).noneMatch(m -> m instanceof String s && s.contains("session.closed"));
    assertThat(silk.closed.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isNotNull();   // the Silk socket was really closed
  }

  @Test
  void browserDisconnectMidCallHangsUpWithoutException(CapturedOutput output) throws Exception {
    browser = startedCall();
    browser.ws.abort();                                                      // tab closed, no close frame

    assertThat(silk.nextFrame().path("type").asString()).isEqualTo("session.close");
    assertThat(silk.closed.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isNotNull();
    Thread.sleep(300);                                                       // let any late send to the dead browser happen
    assertThat(output.getAll()).doesNotContain("Exception");
  }

  @Test
  void registerCall4xxSendsErrorThenCloses4000() throws Exception {
    silk.registerStatus = 409;
    browser = Browser.connect();

    JsonNode error = browser.nextJson();
    assertThat(error.path("type").asString()).isEqualTo("error");
    assertThat(error.path("code").asString()).isEqualTo("agent_not_deployed");
    assertThat(browser.closeCode.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(4000);
  }

  @Test
  void agentTokenPassesSilk201Through() throws Exception {
    HttpResponse<String> r = postAgentToken(PORT);
    assertThat(r.statusCode()).isEqualTo(201);
    assertThat(r.headers().firstValue("Content-Type")).hasValueSatisfying(ct -> assertThat(ct).startsWith("application/json"));
    assertThat(JSON.readTree(r.body())).isEqualTo(JSON.readTree(
        "{\"access_token\":\"wct_test\",\"expires_in\":300,\"sample_rate\":24000}"));
    assertThat(silk.lastAuthorization.get()).isEqualTo("Bearer rk_test_dummy");   // the key stays server-side
  }

  @Test
  void agentTokenPassesSilk4xxThrough() throws Exception {
    silk.registerStatus = 409;
    HttpResponse<String> r = postAgentToken(PORT);
    assertThat(r.statusCode()).isEqualTo(409);
    assertThat(JSON.readTree(r.body())).isEqualTo(JSON.readTree(
        "{\"error\":\"agent exists but was never deployed\",\"code\":\"agent_not_deployed\"}"));
  }

  // ------------------------------------------------------------------ helpers

  static HttpResponse<String> postAgentToken(int port) throws Exception {
    return HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/agent-token"))
            .POST(HttpRequest.BodyPublishers.noBody()).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  Browser startedCall() throws Exception {
    Browser b = Browser.connect();
    assertThat(b.nextJson().path("type").asString()).isEqualTo("session.created");
    return b;
  }

  static byte[] pcmFrame(int seed) {
    byte[] b = new byte[960];                                                // 20 ms of PCM s16le @ 24 kHz
    for (int i = 0; i < b.length; i++) b[i] = (byte) (i * seed);
    return b;
  }

  static int freePort() {
    try (ServerSocket s = new ServerSocket(0)) {
      return s.getLocalPort();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Plays the browser page: binary = PCM, text = JSON control frames. */
  static final class Browser implements WebSocket.Listener {
    final BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
    final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
    final StringBuilder text = new StringBuilder();
    WebSocket ws;

    static Browser connect() {
      Browser b = new Browser();
      b.ws = HttpClient.newHttpClient().newWebSocketBuilder()
          .buildAsync(URI.create("ws://localhost:" + PORT + "/ws/agent"), b).join();
      return b;
    }

    Object next() throws InterruptedException {
      Object m = inbox.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS);
      assertThat(m).as("message from the bridge").isNotNull();
      return m;
    }

    JsonNode nextJson() throws InterruptedException {
      Object m = next();
      assertThat(m).isInstanceOf(String.class);
      return JSON.readTree((String) m);
    }

    @Override
    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
      text.append(data);
      if (last) {
        inbox.add(text.toString());
        text.setLength(0);
      }
      ws.request(1);
      return null;
    }

    final java.io.ByteArrayOutputStream bin = new java.io.ByteArrayOutputStream();

    @Override
    public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
      byte[] chunk = new byte[data.remaining()];
      data.get(chunk);
      bin.writeBytes(chunk);
      if (last) {
        inbox.add(bin.toByteArray());
        bin.reset();
      }
      ws.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
      closeCode.complete(statusCode);
      return null;
    }

    @Override
    public void onError(WebSocket ws, Throwable error) {
      closeCode.complete(1006);
    }
  }

  // ------------------------------------------------------------------ fake Silk

  /** Just enough of Silk: register-call, session.created, session.close → session.closed → 1000. */
  static final class FakeSilk extends TextWebSocketHandler {
    volatile int registerStatus = 201;
    volatile boolean silentOnClose;
    final AtomicReference<String> lastAuthorization = new AtomicReference<>();
    final BlockingQueue<JsonNode> frames = new LinkedBlockingQueue<>();      // what the bridge sent to Silk
    volatile CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
    volatile WebSocketSession session;

    void reset() {
      registerStatus = 201;
      silentOnClose = false;
      lastAuthorization.set(null);
      frames.clear();
      closed = new CompletableFuture<>();
      session = null;
    }

    JsonNode nextFrame() throws InterruptedException {
      JsonNode f = frames.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS);
      assertThat(f).as("frame from the bridge to Silk").isNotNull();
      return f;
    }

    synchronized void send(Object event) throws IOException {
      session.sendMessage(new TextMessage(JSON.writeValueAsString(event)));
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession s) throws Exception {
      if (!String.valueOf(s.getUri()).endsWith("token=wct_test")) {
        s.close(new CloseStatus(4401));
        return;
      }
      session = s;
      send(Map.of("type", "session.created", "session_id", "sess-test", "call_id", "call-test",
          "sample_rate", 24000, "channels", 1));
    }

    @Override
    protected void handleTextMessage(WebSocketSession s, TextMessage message) throws Exception {
      JsonNode frame = JSON.readTree(message.getPayload());
      frames.add(frame);
      if ("session.close".equals(frame.path("type").asString()) && !silentOnClose) {
        send(Map.of("type", "session.closed", "reason", "client_requested"));
        s.close(CloseStatus.NORMAL);
      }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession s, CloseStatus status) {
      closed.complete(status);
    }
  }

  @RestController
  static final class FakeRegisterCall {
    final FakeSilk silk;

    FakeRegisterCall(FakeSilk silk) {
      this.silk = silk;
    }

    @PostMapping("/v1/register-call")
    ResponseEntity<Map<String, Object>> register(@RequestHeader("Authorization") String auth) {
      silk.lastAuthorization.set(auth);
      if (silk.registerStatus != 201) {
        return ResponseEntity.status(silk.registerStatus)
            .body(Map.of("error", "agent exists but was never deployed", "code", "agent_not_deployed"));
      }
      return ResponseEntity.status(201)
          .body(Map.of("access_token", "wct_test", "expires_in", 300, "sample_rate", 24000));
    }
  }

  @TestConfiguration
  @EnableWebSocket
  static class FakeSilkConfig {
    @Bean
    FakeSilk fakeSilk() {
      return new FakeSilk();
    }

    @Bean
    FakeRegisterCall fakeRegisterCall(FakeSilk silk) {
      return new FakeRegisterCall(silk);
    }

    @Bean
    WebSocketConfigurer fakeSilkSocket(FakeSilk silk) {
      return registry -> registry.addHandler(silk, "/v1/agent/connect");
    }
  }
}
