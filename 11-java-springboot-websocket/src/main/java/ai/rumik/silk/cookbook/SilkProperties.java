package ai.rumik.silk.cookbook;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** RUMIK_API_KEY, RUMIK_AGENT_ID and SILK_BASE_URL, mapped in application.properties. */
@Validated
@ConfigurationProperties("silk")
public record SilkProperties(
    @NotBlank(message = "set RUMIK_API_KEY (in .env or the shell)") String apiKey,
    @NotBlank(message = "set RUMIK_AGENT_ID (in .env or the shell)") String agentId,
    @NotBlank String baseUrl) {
}
