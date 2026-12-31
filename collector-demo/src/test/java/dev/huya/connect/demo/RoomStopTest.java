package dev.huya.connect.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.huya.connect.sdk.HuyaClient;
import dev.huya.connect.sdk.HuyaStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RoomStopTest {
    @TempDir Path root;

    @Test void globalStopArrivingBeforeJavaStartupPreventsEvenOpeningTheRunDirectory() throws Exception {
        // The per-room markers keep this regression offline even if the global guard regresses.
        Files.writeString(root.resolve("STOP-527988"), "user_requested");
        Files.writeString(root.resolve("STOP-1995"), "user_requested");
        Files.writeString(root.resolve("STOP"), "user_requested");
        try (CollectorDemo demo = new CollectorDemo(root)) {
            demo.startClients();
            assertFalse(Files.exists(root.resolve("runs")));
            assertEquals("user_requested", Files.readString(root.resolve("STOP")));
        }
    }

    @Test void persistedStopPreventsOpeningRecordersAfterStartup() throws Exception {
        Files.writeString(root.resolve("STOP-527988"), "user_requested");
        Files.writeString(root.resolve("STOP-1995"), "synthetic_test_only");
        try (CollectorDemo demo = new CollectorDemo(root)) {
            demo.startClients();
            demo.publish(false);
            var status = new ObjectMapper().readTree(root.resolve("status.json").toFile());
            assertTrue(status.get("healthy").asBoolean());
            assertTrue(status.path("rooms").path("527988").path("userStopped").asBoolean());
            assertEquals("CLOSED", status.path("rooms").path("527988").path("state").asText());
            assertFalse(Files.exists(Path.of(status.get("runDirectory").asText()).resolve("527988")));
        }
    }

    @SuppressWarnings("unchecked")
    @Test void stopMarkerClosesExistingClientWithoutStartingNetwork() throws Exception {
        try (CollectorDemo demo = new CollectorDemo(root);
             HuyaClient client = HuyaClient.builder("527988").presenterUid("1199568157971").build()) {
            var field = CollectorDemo.class.getDeclaredField("clients");
            field.setAccessible(true);
            var clients = (Map<String, HuyaClient>) field.get(demo);
            clients.put("527988", client);
            Files.writeString(root.resolve("STOP-527988"), "user_requested");
            demo.stopRequestedRooms();
            assertEquals(HuyaStatus.State.CLOSED, client.status().state());
            assertFalse(clients.containsKey("527988"));
        }
    }
}
