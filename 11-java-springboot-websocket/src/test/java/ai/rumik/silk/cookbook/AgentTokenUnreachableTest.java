package ai.rumik.silk.cookbook;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/** POST /api/agent-token when nothing is listening at SILK_BASE_URL: 502 upstream_unreachable. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentTokenUnreachableTest {

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("silk.base-url", () -> "http://127.0.0.1:" + BridgeTest.freePort());   // free port: connection refused
    r.add("silk.api-key", () -> "rk_test_dummy");
    r.add("silk.agent-id", () -> "ua_test");
  }

  @Value("${local.server.port}") int port;

  @Test
  void silkUnreachableReturns502() throws Exception {
    HttpResponse<String> r = BridgeTest.postAgentToken(port);
    assertThat(r.statusCode()).isEqualTo(502);
    JsonNode body = BridgeTest.JSON.readTree(r.body());
    assertThat(body.path("code").asString()).isEqualTo("upstream_unreachable");
    assertThat(body.path("error").asString()).isNotBlank();
  }
}
