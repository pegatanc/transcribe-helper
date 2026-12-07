package dev.transcribehelper.camera;

import static org.junit.Assert.*;
import java.io.IOException;
import java.net.URI;
import org.json.JSONException;
import org.junit.Test;

public class ServerClientTest {
    @Test public void acceptsTrayLinksAndHosts() {
        URI base = URI.create("https://notebook.example.ts.net/");
        assertEquals(base, ServerClient.address("  https://notebook.example.ts.net/phone "));
        assertEquals(base, ServerClient.address("notebook.example.ts.net"));
        assertEquals("https://192.0.2.10:8443/", ServerClient.address("https://192.0.2.10:8443/").toString());
    }

    @Test public void rejectsUntrustedLinkShapes() {
        for (String link : new String[]{"http://pc.test/", "https://name@pc.test/", "https://pc.test/phone?x=1",
                "https://pc.test/#a", "https://pc.test/something", "https://pc.test:99999/", "   "}) {
            assertThrows(link, IllegalArgumentException.class, () -> ServerClient.address(link));
        }
    }

    @Test public void onlyAnActiveParagraphCanReceiveFrames() throws Exception {
        assertFalse(ServerClient.parseProgress("{\"pos\":0,\"words\":[]}").active());
        assertTrue(ServerClient.parseProgress("{\"pos\":0,\"words\":[\"Mañana\"]}").active());
        assertFalse(ServerClient.parseProgress("{\"pos\":1,\"words\":[\"Mañana\"]}").active());
        assertThrows(JSONException.class, () -> ServerClient.parseProgress("{\"pos\":1,\"words\":[]}"));
    }

    @Test public void handlesRustFrameResponses() throws Exception {
        assertEquals(ServerClient.FrameReply.READ, ServerClient.parseFrameReply("{\"pos\":4,\"ms\":205}"));
        assertEquals(ServerClient.FrameReply.WAITING, ServerClient.parseFrameReply("{\"waiting\":\"no text\"}"));
        assertEquals(ServerClient.FrameReply.DONE, ServerClient.parseFrameReply("{\"done\":true}"));
        assertEquals(ServerClient.FrameReply.STALE, ServerClient.parseFrameReply("{\"stale\":true}"));
        assertEquals(ServerClient.FrameReply.MODEL_ERROR, ServerClient.parseFrameReply("{\"error\":\"unavailable\"}"));
        assertThrows(JSONException.class, () -> ServerClient.parseFrameReply(null));
    }

    @Test public void cancellationClosesTheGateBeforeSocketCleanup() {
        try (ServerClient client = new ServerClient(URI.create("https://example.invalid/"))) {
            client.cancel();
            assertEquals("Connection closed", assertThrows(IOException.class,
                    () -> client.send(new byte[]{1})).getMessage());
        }
    }
}
