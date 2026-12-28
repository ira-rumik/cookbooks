package ai.rumik.silk.cookbook;

import static java.util.concurrent.TimeUnit.SECONDS;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import tools.jackson.databind.JsonNode;

/**
 * One call on Silk's realtime socket: {@code wss://silk-api.rumik.ai/v1/agent/connect?token=wct_…}.
 *
 * <p>Both directions carry base64 PCM: signed 16-bit little-endian, mono, 24 kHz. Send 20 ms
 * frames (480 samples = 960 bytes), never more than one second per frame, and nothing before
 * {@code session.created}: {@link #sendAudio} drops audio until it has arrived.
 */
public class SilkRealtimeSession {

  public static final int SAMPLE_RATE = 24_000;
  public static final int FRAME_SAMPLES = SAMPLE_RATE * 20 / 1000;   // 480
  public static final int FRAME_BYTES = FRAME_SAMPLES * 2;           // 960
  public static final int MAX_APPEND_BYTES = SAMPLE_RATE * 2;        // 1 s, the per-frame ceiling
  static final long CONNECT_TIMEOUT_S = 10;
  static final long CLOSE_FALLBACK_S = 2;

  /** Called from Silk's socket thread, one call at a time, in arrival order. */
  public interface Listener {
    void onAudio(byte[] pcm);                   // decoded output_audio.delta
    void onEvent(String type, String json);     // every other frame, raw JSON (session.created first)
    void onClosed(int code, String reason);     // once, after session.created; 1000 = normal end
  }

  private final HttpClient http;
  private final URI uri;
  private final Listener listener;
  private final CompletableFuture<String> created = new CompletableFuture<>();   // → call_id
  private final AtomicBoolean finished = new AtomicBoolean();
  private final ReentrantLock sendLock = new ReentrantLock();
  private volatile WebSocket ws;
  private volatile boolean closing;

  SilkRealtimeSession(HttpClient http, String baseUrl, String accessToken, Listener listener) {
    String wsBase = baseUrl.replaceFirst("^https:", "wss:").replaceFirst("^http:", "ws:");
    this.uri = URI.create(wsBase + "/v1/agent/connect?token=" + URLEncoder.encode(accessToken, StandardCharsets.UTF_8));
    this.http = http;
    this.listener = listener;
  }

  /** Open the socket and wait for session.created (billing starts here). Returns the call id. */
  public String connect() throws SilkApi.CallException {
    try {
      ws = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_S))
          .buildAsync(uri, new Inbound()).get(CONNECT_TIMEOUT_S, SECONDS);
      return created.get(CONNECT_TIMEOUT_S, SECONDS);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof SilkApi.CallException ce) throw ce;
      if (e.getCause() instanceof WebSocketHandshakeException h) {      // rejected at the upgrade, not on the socket
        int status = h.getResponse().statusCode();
        throw new SilkApi.CallException(status == 401 ? "4401" : "handshake_" + status,
            "Silk refused the socket upgrade with HTTP " + status);
      }
      throw new SilkApi.CallException("start_failed", "could not connect: " + e.getCause());
    } catch (TimeoutException e) {
      abort();
      throw new SilkApi.CallException("connect_timeout", "no session.created within " + CONNECT_TIMEOUT_S + " s");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      abort();
      throw new SilkApi.CallException("start_failed", "interrupted");
    }
  }

  /** Append microphone audio (PCM s16le, 24 kHz, mono). Splits buffers over 1 s. */
  public void sendAudio(byte[] pcm) {
    if (!created.isDone() || closing) return;            // nothing before session.created, nothing after hang-up
    for (int i = 0; i < pcm.length; i += MAX_APPEND_BYTES) {
      int n = Math.min(MAX_APPEND_BYTES, pcm.length - i);
      String b64 = Base64.getEncoder().encodeToString(java.util.Arrays.copyOfRange(pcm, i, i + n));
      send("{\"type\":\"input_audio_buffer.append\",\"audio\":\"" + b64 + "\"}");
    }
  }

  /** Type instead of talk. */
  public void sendText(String text) {
    send(SilkApi.JSON.writeValueAsString(Map.of("type", "input_text.send", "text", text)));
  }

  /** Optional end-of-turn marker; the server's VAD decides turns anyway. */
  public void commit() {
    send("{\"type\":\"input_audio_buffer.commit\"}");
  }

  /**
   * Polite hang-up: send session.close; Silk answers session.closed and closes the socket. If it
   * has not closed within 2 s, close it ourselves (and abort 2 s after that).
   */
  public void close() {
    WebSocket socket = ws;
    if (socket == null || closing || finished.get()) return;
    closing = true;
    send("{\"type\":\"session.close\"}");
    CompletableFuture.delayedExecutor(CLOSE_FALLBACK_S, SECONDS).execute(() -> {
      if (finished.get()) return;
      socket.sendClose(WebSocket.NORMAL_CLOSURE, "");
      CompletableFuture.delayedExecutor(CLOSE_FALLBACK_S, SECONDS).execute(this::abort);
    });
  }

  private void abort() {
    WebSocket socket = ws;
    if (socket != null && !finished.get()) socket.abort();
    finish(1006, "aborted");
  }

  // java.net.http.WebSocket allows one outstanding send at a time, so sends are serialised here.
  private void send(String json) {
    WebSocket socket = ws;
    if (socket == null || finished.get()) return;
    sendLock.lock();
    try {
      socket.sendText(json, true).join();
    } catch (CompletionException | IllegalStateException e) {
      // socket already closing; the Inbound listener reports the close
    } finally {
      sendLock.unlock();
    }
  }

  private void finish(int code, String reason) {
    if (!finished.compareAndSet(false, true)) return;
    if (!created.isDone()) {
      created.completeExceptionally(new SilkApi.CallException(code == 4401 ? "4401" : String.valueOf(code),
          code == 4401 ? "token unknown, already spent or expired (4401) — mint a new one"
              : "socket closed with " + code + " before session.created"));
    } else if (!created.isCompletedExceptionally()) {
      listener.onClosed(code, reason);
    }
  }

  private void onFrame(String text) {
    JsonNode ev = SilkApi.parseOrEmpty(text);
    String type = ev.path("type").asString("");
    if (!created.isDone()) {                              // the first frame decides how the call started
      switch (type) {
        case "session.created" -> {
          created.complete(ev.path("call_id").asString());
          listener.onEvent(type, text);
        }
        // accepted, one error frame, then a 4000 close: surface the reason
        case "error" -> created.completeExceptionally(new SilkApi.CallException(
            ev.path("code").asString("error"), ev.path("code").asString() + ": " + ev.path("message").asString()));
        default -> created.completeExceptionally(new SilkApi.CallException("start_failed", "unexpected first frame: " + text));
      }
      return;
    }
    if (type.equals("output_audio.delta")) {
      listener.onAudio(Base64.getDecoder().decode(ev.path("audio").asString()));
    } else {
      listener.onEvent(type, text);
    }
  }

  /** Silk → us. Text frames can arrive in pieces; join them before parsing. */
  private final class Inbound implements WebSocket.Listener {
    private final StringBuilder text = new StringBuilder();

    @Override
    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
      text.append(data);
      if (last) {
        String frame = text.toString();
        text.setLength(0);
        onFrame(frame);
      }
      socket.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket socket, java.nio.ByteBuffer data, boolean last) {
      socket.request(1);                                  // Silk only sends JSON text
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
      finish(code, reason);
      return null;
    }

    @Override
    public void onError(WebSocket socket, Throwable error) {
      finish(1006, String.valueOf(error));
    }
  }
}
