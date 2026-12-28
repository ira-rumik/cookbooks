package ai.rumik.silk.cookbook;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** POST /v1/register-call with the API key. Registering is free until the socket connects. */
@Component
public class SilkApi {

  static final ObjectMapper JSON = new ObjectMapper();

  private final SilkProperties props;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

  public SilkApi(SilkProperties props) {
    this.props = props;
  }

  /** The raw upstream response: 201 {access_token, expires_in, sample_rate} or the error envelope. */
  public HttpResponse<String> postRegisterCall() throws IOException, InterruptedException {
    String body = JSON.writeValueAsString(java.util.Map.of("agent_id", props.agentId()));
    HttpRequest req = HttpRequest.newBuilder(URI.create(props.baseUrl() + "/v1/register-call"))
        .timeout(Duration.ofSeconds(30))
        .header("Authorization", "Bearer " + props.apiKey())
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return http.send(req, HttpResponse.BodyHandlers.ofString());
  }

  /** Mint a single-use wct_ token, or throw with Silk's error code (agent_not_deployed, …). */
  public String registerCall() throws CallException {
    HttpResponse<String> r;
    try {
      r = postRegisterCall();
    } catch (IOException e) {
      throw new CallException("start_failed", "register-call failed: " + e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CallException("start_failed", "interrupted");
    }
    JsonNode body = parseOrEmpty(r.body());
    if (r.statusCode() != 201) {
      String code = body.path("code").asString("error");
      throw new CallException(code, r.statusCode() + " " + code + ": " + body.path("error").asString(r.body()));
    }
    return body.path("access_token").asString();
  }

  /** A realtime session for this token; call connect() on it. */
  public SilkRealtimeSession openSession(String accessToken, SilkRealtimeSession.Listener listener) {
    return new SilkRealtimeSession(http, props.baseUrl(), accessToken, listener);
  }

  static JsonNode parseOrEmpty(String s) {
    try {
      return JSON.readTree(s);
    } catch (JacksonException e) {
      return JSON.createObjectNode();
    }
  }

  /** A call that could not be registered or started; {@code code} is what the page shows. */
  public static class CallException extends Exception {
    private final String code;

    public CallException(String code, String message) {
      super(message);
      this.code = code;
    }

    public String code() {
      return code;
    }
  }
}
