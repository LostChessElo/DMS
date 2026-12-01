package com.dms.api;

import com.icegreen.greenmail.junit5.GreenMailExtension;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@ActiveProfiles("test")
class EnquiryAcceptanceTest {

    private static final String PATH = "/api/v1/enquiries";

    @RegisterExtension
    static GreenMailExtension greenMail = new GreenMailExtension(ServerSetupTest.SMTP);

    @Autowired
    RestTestClient client;

    private RestTestClient.ResponseSpec post(String body) {
        String uuid = UUID.randomUUID().toString();

        return client.post().uri(PATH)
                .header("Idempotency-Key", uuid)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange();
    }

    private int statusOf(RestTestClient.ResponseSpec spec) {
        return spec.returnResult(String.class).getStatus().value();
    }

    private static String textOf(MimeMessage mail) throws Exception {
        return String.valueOf(mail.getContent()).replace("\r\n", "\n");
    }

    @Test
    void validEnquiryReturns201AndEmailsTheCompany() throws Exception {
        post("""
                {"name":"Jon Snow","email":"jonsnow@nightwatch.com",
                 "message":"We need a quote for a new dragon.","consent":true}
                """)
                .expectStatus().isCreated()
                .expectBody().jsonPath("$.status").isNotEmpty();

        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
        MimeMessage mail = greenMail.getReceivedMessages()[0];

        assertThat(mail.getAllRecipients()).hasSize(1);
        assertThat(mail.getAllRecipients()[0].toString()).isEqualTo("owner@dms.test");
        assertThat(mail.getFrom()[0].toString()).isEqualTo("noreply@dms.test");
        assertThat(mail.getReplyTo()[0].toString()).isEqualTo("jonsnow@nightwatch.com");
        assertThat(mail.getSubject()).isEqualTo("New message from: Jon Snow");
        assertThat(GreenMailUtil.getBody(mail))
                .contains("Jon Snow", "jonsnow@nightwatch.com", "a new dragon");
    }

    @Test
    void inputIsTrimmedBeforeItIsEmailed() throws Exception {
        post("""
                {"name":"  Jon Snow  ","email":"  jonsnow@nightwatch.com  ",
                 "message":"  We need a quote for a new dragon.  ","consent":true}
                """)
                .expectStatus().isCreated();

        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
        MimeMessage mail = greenMail.getReceivedMessages()[0];

        assertThat(mail.getReplyTo()[0].toString()).isEqualTo("jonsnow@nightwatch.com");
        assertThat(mail.getSubject()).isEqualTo("New message from: Jon Snow");
    }

    @Test
    void specialCharactersLineBreaksAndNonAsciiTextArriveExactlyAsTyped() throws Exception {
        String message = "Tom & Jerry <3 budget R5 000 < R10 000 \\\"urgent\\\"\\nSecond line, dankie Zoë";

        post("""
                {"name":"Zoë Mokoena","email":"zoe@example.com","message":"%s","consent":true}
                """.formatted(message))
                .expectStatus().isCreated();

        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
        String text = textOf(greenMail.getReceivedMessages()[0]);

        assertThat(text).contains("Tom & Jerry <3 budget R5 000 < R10 000 \"urgent\"\nSecond line, dankie Zoë");
        assertThat(text).contains("Zoë Mokoena");
        assertThat(text).doesNotContain("&amp;", "&lt;", "&quot;");
    }

    @Test
    void valuesAtTheMaximumLengthsAreAcceptedAndDeliveredInFull() throws Exception {
        String name = "N".repeat(100);
        String message = "M".repeat(2000);

        post("""
                {"name":"%s","email":"max@example.com","message":"%s","consent":true}
                """.formatted(name, message))
                .expectStatus().isCreated();

        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
        String text = textOf(greenMail.getReceivedMessages()[0]);

        assertThat(text).contains(name);
        assertThat(text).contains(message);
    }

    @Test
    void invalidEnquiryReturns400WithFieldErrorsAndSendsNothing() {
        post("""
                {"name":"","email":"not-an-email","message":"","consent":false}
                """)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.fieldErrors.name").isEqualTo("Name is required")
                .jsonPath("$.fieldErrors.consent").isEqualTo("Consent is required");

        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    void aMessageOverTheLimitReturns400AndSendsNothing() {
        String message = "M".repeat(2001);

        post("""
                {"name":"Jon Snow","email":"jonsnow@nightwatch.com","message":"%s","consent":true}
                """.formatted(message))
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.fieldErrors.message").isEqualTo("Message must be at most 2000 characters");

        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    void malformedJsonReturns400WithTheStandardBody() {
        post("{ \"name\": ")
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.status").isEqualTo(400)
                .jsonPath("$.timestamp").exists();

        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    void lineBreaksInTheNameCannotInjectEmailHeaders() throws Exception {
        String name = "Jon Snow\\r\\nBcc: evil@example.com";

        int status = statusOf(post("""
                {"name":"%s","email":"jonsnow@nightwatch.com","message":"Need a quote please.","consent":true}
                """.formatted(name)));

        assertThat(status).isIn(201, 400);

        if (status == 201) {
            assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();
            MimeMessage mail = greenMail.getReceivedMessages()[0];

            assertThat(mail.getSubject()).doesNotContain("\r", "\n");
            assertThat(mail.getHeader("Bcc")).isNull();
            assertThat(mail.getAllRecipients()).hasSize(1);
            assertThat(mail.getAllRecipients()[0].toString()).isEqualTo("owner@dms.test");
        } else {
            assertThat(greenMail.getReceivedMessages()).isEmpty();
        }
    }

    @Test
    void unknownPathReturns404WithTheStandardBody() {
        client.get().uri("/api/v1/nope").exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.status").isEqualTo(404);
    }

    @Test
    void getOnTheEndpointReturns405WithTheStandardBody() {
        client.get().uri(PATH).exchange()
                .expectStatus().isEqualTo(405)
                .expectBody()
                .jsonPath("$.status").isEqualTo(405)
                .jsonPath("$.timestamp").exists();
    }

    @Test
    void wrongContentTypeReturns415WithTheStandardBody() {
        client.post().uri(PATH)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.TEXT_PLAIN)
                .body("hello")
                .exchange()
                .expectStatus().isEqualTo(415)
                .expectBody()
                .jsonPath("$.status").isEqualTo(415)
                .jsonPath("$.timestamp").exists();

        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }
}