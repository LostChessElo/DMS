package com.dms.api;

import com.icegreen.greenmail.junit5.GreenMailExtension;
import com.icegreen.greenmail.util.ServerSetupTest;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@ActiveProfiles("test")
class IdempotencyAcceptanceTests {

    private static final String PATH = "/api/v1/enquiries";

    @RegisterExtension
    static GreenMailExtension greenMail = new GreenMailExtension(ServerSetupTest.SMTP);

    @Autowired
    RestTestClient client;


    private record Reply(int status, String body) {
    }

    private static String body(String name, String message) {
        return """
                {"name":"%s","email":"pete@notspidey.com","message":"%s","consent":true}
                """.formatted(name, message);
    }

    private static String validBody() {
        return body("Peter Parker", "I need a quote for my friend spider-man");
    }

    private Reply reply(RestTestClient.ResponseSpec spec) {
        var result = spec.returnResult(String.class);
        return new Reply(result.getStatus().value(), result.getResponseBody());
    }

    private Reply post(UUID key, String body) {
        return postWithHeader(key.toString(), body);
    }

    private Reply postWithHeader(String keyHeader, String body) {
        return reply(client.post().uri(PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", keyHeader)
                .body(body)
                .exchange());
    }

    private Reply postWithoutHeader(String body) {
        return reply(client.post().uri(PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange());
    }

    private void assertStandardError(Reply reply, int expectedStatus) {
        assertThat(reply.status()).isEqualTo(expectedStatus);
        assertThat(JsonPath.<Integer>read(reply.body(), "$.status")).isEqualTo(expectedStatus);
        assertThat(JsonPath.<String>read(reply.body(), "$.message")).isNotBlank();
        assertThat(JsonPath.<Object>read(reply.body(), "$.timestamp")).isNotNull();
    }

    @Test
    void firstRequestReturns201AndSendsOneEmail() {
        Reply reply = post(UUID.randomUUID(), validBody());

        assertThat(reply.status()).isEqualTo(201);
        assertThat(JsonPath.<String>read(reply.body(), "$.status")).isNotBlank();
        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    void replayWithTheSameKeyAndBodyReturnsTheSame201AndSendsNoSecondEmail() {
        UUID key = UUID.randomUUID();

        Reply first = post(key, validBody());
        Reply second = post(key, validBody());
        Reply third = post(key, validBody());

        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(201);
        assertThat(third.status()).isEqualTo(201);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(third.body()).isEqualTo(first.body());

        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    void differentKeysWithTheSameBodyEachSendAnEmail() {
        Reply first = post(UUID.randomUUID(), validBody());
        Reply second = post(UUID.randomUUID(), validBody());

        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(201);
        assertThat(greenMail.waitForIncomingEmail(5000, 2)).isTrue();
        assertThat(greenMail.getReceivedMessages()).hasSize(2);
    }


    @Test
    void sameKeyWithADifferentBodyReturns422AndSendsNothingMore() {
        UUID key = UUID.randomUUID();

        Reply first = post(key, validBody());
        Reply mismatch = post(key, body("Someone Else", "A completely different enquiry."));

        assertThat(first.status()).isEqualTo(201);
        assertStandardError(mismatch, 422);
        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    void aKeyThatIsNotAUuidReturns400AndSendsNothing() {
        Reply reply = postWithHeader("not-a-uuid", validBody());

        assertStandardError(reply, 400);
        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    void aMissingKeyReturns400AndSendsNothing() {
        Reply reply = postWithoutHeader(validBody());

        assertStandardError(reply, 400);
        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    void aFailedSendReleasesTheKeySoARetryWithTheSameKeySucceeds() {
        UUID key = UUID.randomUUID();

        // Turn off mail server to raise a Mail Exception.
        greenMail.stop();
        Reply failed = post(key, validBody());

        assertStandardError(failed, 503);
        assertThat(failed.body())
                .doesNotContain("localhost", "3025", "refused", "Exception", "smtp");

        // retry key
        greenMail.start();
        Reply retry = post(key, validBody());

        assertThat(retry.status()).isEqualTo(201);
        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    void concurrentRequestsWithTheSameKeySendExactlyOneEmail() throws Exception {
        int requests = 20;
        UUID key = UUID.randomUUID();
        String body = validBody();

        ExecutorService pool = Executors.newFixedThreadPool(requests);
        try {
            CountDownLatch ready = new CountDownLatch(requests);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();

            for (int i = 0; i < requests; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return post(key, body).status();
                }));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS));
            }

            // late 201, early 409
            assertThat(statuses).hasSize(requests).containsOnly(201, 409);
            assertThat(statuses).contains(201);

            assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
            assertThat(greenMail.getReceivedMessages()).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentRequestsWithDifferentKeysAllSend() throws Exception {
        int requests = 20;

        ExecutorService pool = Executors.newFixedThreadPool(requests);
        try {
            CountDownLatch ready = new CountDownLatch(requests);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();

            for (int i = 0; i < requests; i++) {
                UUID key = UUID.randomUUID();
                String body = body("User " + i, "Enquiry number " + i + ", please call me back.");
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return post(key, body).status();
                }));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS));
            }

            assertThat(statuses).hasSize(requests).containsOnly(201);
            assertThat(greenMail.waitForIncomingEmail(10_000, requests)).isTrue();
            assertThat(greenMail.getReceivedMessages()).hasSize(requests);
        } finally {
            pool.shutdownNow();
        }
    }
}