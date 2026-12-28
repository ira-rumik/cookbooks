package ai.rumik.silk.cookbook;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;

/** Token minting for clients that open the Silk socket themselves (a mobile app, a device). */
@RestController
class AgentTokenController {

  private final SilkApi silk;

  AgentTokenController(SilkApi silk) {
    this.silk = silk;
  }

  /** Forward /v1/register-call: 201 {access_token, expires_in, sample_rate}, or Silk's error as-is. */
  @PostMapping("/api/agent-token")
  ResponseEntity<String> agentToken() throws InterruptedException {
    HttpResponse<String> r;
    try {
      r = silk.postRegisterCall();
    } catch (IOException e) {
      return json(502, Map.of("error", e.toString(), "code", "upstream_unreachable"));
    }
    try {
      SilkApi.JSON.readTree(r.body());
    } catch (JacksonException e) {
      return json(r.statusCode(), Map.of("error", r.body(), "code", "upstream_error"));
    }
    return ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON).body(r.body());
  }

  private static ResponseEntity<String> json(int status, Map<String, String> body) {
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
        .body(SilkApi.JSON.writeValueAsString(body));
  }
}
