# 11 · Java backend / Spring Boot — the realtime socket, server-to-server

The Java twin of the [FastAPI cookbook](../03-python-fastapi-websocket). No WebRTC, no SDK: a plain WebSocket carrying base64 PCM, driven from a Spring Boot server. Use it when your **server** is the client — a bot, a bridge, a pipeline — and to put a browser in front of that server.

```
                          ┌─────────────────────────────┐   POST /v1/register-call   ┌──────────┐
  browser ──────────────▶ │  Spring Boot                │ ─────────────────────────▶ │ Silk API │
  raw PCM over /ws/agent  │  (AgentBridgeHandler)       │ ◀───────────────────────── │          │
                          │                             │   { access_token: wct_… }  └────┬─────┘
                          └──────────────┬──────────────┘                                 │
                                         │ wss://silk-api.rumik.ai/v1/agent/connect?token=wct_…
                                         │ ⇅ input_audio_buffer.append / output_audio.delta (PCM s16le 24 kHz)
                                         └────────────────────────────────────────────────────────▶
```

## What you get

| file | role |
| --- | --- |
| `SilkApi.java` | `registerCall()` (POST `/v1/register-call`, `CallException` with Silk's `code`) and `openSession()` |
| `SilkRealtimeSession.java` | one call on the socket: `connect()` waits for `session.created`, `sendAudio()` with the 1 s split, `sendText()`, `close()` (polite hang-up with a 2 s fallback), close codes 4401/4000 |
| `AgentBridgeHandler.java` | `/ws/agent` bridge: browser PCM ⇄ Silk, control events forwarded as JSON |
| `AgentTokenController.java` | `POST /api/agent-token`: mint a token for clients that connect directly |
| `static/index.html` | the browser side, same page as 03: AudioWorklet capture at 24 kHz, gapless playback, red/green orb |
| `BridgeTest.java` | the bridge end to end against a fake Silk (no credentials, no billed calls) |

Only the JDK's `java.net.http` client talks to Silk; there is no extra WebSocket or HTTP library. There is no terminal client here: for that, use [03's `local_mic.py`](../03-python-fastapi-websocket/local_mic.py).

The page includes the fixes from [ira-rumik/cookbooks#2](https://github.com/ira-rumik/cookbooks/pull/2): a denied microphone hangs up instead of leaving the call running, and each call's `AudioContext` is closed so a second call on the same page doesn't stream double audio. The bridge forwards `session.close` to Silk, so the page shows `ended: client_requested` after Hang up.

## Run it

Needs Java 21+. The Maven wrapper downloads Maven itself.

```bash
cd 11-java-springboot-websocket
cp .env.example .env                 # RUMIK_API_KEY, RUMIK_AGENT_ID
./mvnw spring-boot:run               # then open http://localhost:8000 and allow the microphone
./mvnw test                          # BridgeTest against a fake Silk, no key needed
```

`.env` is read as a properties file (`spring.config.import` in `application.properties`), so write plain `KEY=value` lines without quotes. Exported shell variables win over `.env`. A missing key stops startup with `set RUMIK_API_KEY (in .env or the shell)`.

## The protocol in 30 seconds

```java
String token = silkApi.registerCall();                       // 201 {access_token, expires_in, sample_rate}
SilkRealtimeSession call = silkApi.openSession(token, new SilkRealtimeSession.Listener() {
  public void onAudio(byte[] pcm) { play(pcm); }             // PCM s16le 24 kHz mono, 20 ms per delta
  public void onEvent(String type, String json) { … }        // session.created, transcript, interruption, …
  public void onClosed(int code, String reason) { … }        // 1000 after session.closed
});
String callId = call.connect();                              // waits for session.created; billing starts here
call.sendAudio(pcmFrame);                                    // every 20 ms
call.close();                                                // polite hang-up
```

Audio rules, both directions: **signed 16-bit little-endian, mono, 24 000 Hz, base64 inside JSON.** Send 20 ms frames (480 samples / 960 bytes) and never more than one second per `append`. Nothing before `session.created`: `sendAudio()` drops audio until it has arrived.

Two `java.net.http.WebSocket` rules shape `SilkRealtimeSession`: only one send may be outstanding at a time (sends go through a lock), and a text frame can arrive in pieces (they're joined before parsing).

## The token backend

For clients that open the socket themselves (a mobile app, a device) the server only mints tokens:

```java
@PostMapping("/api/agent-token")
ResponseEntity<String> agentToken() throws IOException, InterruptedException {
  HttpResponse<String> r = silk.postRegisterCall();          // Authorization: Bearer rk_live_…, {"agent_id": …}
  return ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON).body(r.body());
}
```

The token is single-use and expires in `expires_in` seconds; registering costs nothing until the socket connects. If Silk can't be reached, the endpoint answers `502 {"code": "upstream_unreachable"}`.

The bridge path skips the client entirely: Spring Boot registers **and** connects, so the browser sends raw PCM to `/ws/agent` and never sees a Silk token.

## Handling barge-in

The socket tells you explicitly, and the bridge forwards it unchanged:

```js
case "interruption": flushPlayback(); setState("interrupting", "you interrupted — go ahead"); break;
```

`flushPlayback()` stops every scheduled `AudioBufferSourceNode`, so the caller doesn't hear the rest of a sentence the agent has already abandoned. The server keeps no audio queue of its own; the per-connection send buffer is capped at 256 KB so stale audio can't pile up behind an interruption.

State mapping used by the page:

| event | state | colour |
| --- | --- | --- |
| `session.created` | listening | grey |
| `transcript` (role `user`) | thinking (until the agent starts) | amber |
| `agent_start_talking` | speaking | **red** |
| `interruption` | interrupting | **green** |
| `agent_stop_talking` | listening | grey |

`thinking` is a heuristic on this transport (there is no explicit event for it); the others are driven directly by Silk's frames.

## Hang-up and connection errors

- **Hang up button:** the page sends `session.close`, the bridge forwards it, Silk answers `session.closed` (forwarded to the page) and closes with `1000`, and the bridge closes the browser socket with `1000`. If Silk hasn't closed within 2 s, the bridge closes the Silk socket itself.
- **Tab closed mid-call:** the bridge hangs up on Silk so billing stops; sends to the closed browser are dropped quietly.
- **The call can't start:** `register-call` errors (`409 agent_not_deployed`, `402 insufficient_balance`, …), an `error` frame before `session.created` (then close `4000`), a rejected token (`4401`) and network failures all reach the page as one `{"type":"error","code":…}` frame, then close `4000`.
- **Mid-call:** Silk's `error` frames are forwarded as-is; a close other than `1000` is reported as `{"type":"error","code":"close_<n>"}`.

## Troubleshooting

| symptom | fix |
| --- | --- |
| `set RUMIK_API_KEY (in .env or the shell)` at startup | create `.env` from `.env.example`, or export the variables |
| `409 agent_not_deployed` | press **Deploy** in the dashboard |
| close `4000` right after connect | read the `error` frame: usually `concurrency_limit_exceeded` or `insufficient_balance` |
| page stuck on "no microphone — hanging up" | allow microphone access; embedded browser panes and plain `http://` on a non-localhost host block it |
| status shows `error …` / idle but the agent keeps talking | Silk reports some errors without ending the call (a malformed frame, for example), and the page shows idle on any `error`, same as 03; only a following close `4000` means the call ended |
| `[happy]`, `<chuckle>` in the transcript | tone tags from your agent's prompt; Silk passes them through, strip them before display if you use them |
| page still behaves like an old version after an edit | hard-refresh: the browser caches `index.html` |
