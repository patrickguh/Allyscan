package ca.allyscan.audit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Reads the mail settings out of fly.toml, so a typo there fails here and not on the live site. */
class EmailServiceTest {

    private static Map<String, Object> flySettings() throws IOException {
        Map<String, Object> env = new HashMap<>();
        Matcher m = Pattern.compile("(?m)^\\s*(SPRING_MAIL_\\w+) = '([^']*)'").matcher(Files.readString(Path.of("fly.toml")));
        while (m.find()) {
            env.put(m.group(1), m.group(2));
        }
        env.put("SPRING_MAIL_USERNAME", "allyscan@example.com");
        env.put("SPRING_MAIL_PASSWORD", "test-password");
        return env;
    }

    private static ApplicationContextRunner appWith(Map<String, Object> env) {
        return new ApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", env)))
                .withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
                .withBean(EmailService.class);
    }

    @Test
    void flySettingsLogInOverAnEncryptedConnection() throws Exception {
        appWith(flySettings()).run(context -> {
            var sender = context.getBean(org.springframework.mail.javamail.JavaMailSenderImpl.class);
            assertEquals("smtp.gmail.com", sender.getHost());
            assertEquals(587, sender.getPort());
            assertEquals("true", sender.getJavaMailProperties().getProperty("mail.smtp.auth"));
            assertEquals("true", sender.getJavaMailProperties().getProperty("mail.smtp.starttls.required"));
            for (String timeout : List.of("connectiontimeout", "timeout", "writetimeout")) {
                assertEquals("10000", sender.getJavaMailProperties().getProperty("mail.smtp." + timeout));
            }
        });
    }

    @Test
    void theEmailHasASenderARecipientAndTheCode() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<String> received = CompletableFuture.supplyAsync(() -> receiveOneEmail(server));
            Map<String, Object> env = Map.of("SPRING_MAIL_HOST", "127.0.0.1",
                    "SPRING_MAIL_PORT", String.valueOf(server.getLocalPort()),
                    "SPRING_MAIL_USERNAME", "allyscan@example.com");
            appWith(env).run(context ->
                    context.getBean(EmailService.class).sendPasswordResetCode("owner@example.com", "123456"));

            String email = received.get(10, TimeUnit.SECONDS);
            assertTrue(email.contains("From: Allyscan <allyscan@example.com>"), email);
            assertTrue(email.contains("To: owner@example.com"), email);
            assertTrue(email.contains("123456"), email);
        }
    }

    /** Just enough of a mail server to accept one message. */
    private static String receiveOneEmail(ServerSocket server) {
        try (Socket socket = server.accept()) {
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder email = new StringBuilder();
            say(socket, "220 test");
            for (String line; (line = in.readLine()) != null; ) {
                if (line.equals("DATA")) {
                    say(socket, "354 go");
                    while (!(line = in.readLine()).equals(".")) {
                        email.append(line).append('\n');
                    }
                }
                say(socket, line.equals("QUIT") ? "221 bye" : "250 ok");
                if (line.equals("QUIT")) {
                    break;
                }
            }
            return email.toString();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void say(Socket socket, String reply) throws IOException {
        socket.getOutputStream().write((reply + "\r\n").getBytes(StandardCharsets.UTF_8));
    }
}
