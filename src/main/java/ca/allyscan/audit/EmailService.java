package ca.allyscan.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

@Service
public class EmailService {

    private static final Logger log = LoggerFactory.getLogger(EmailService.class);

    private final JavaMailSender mailSender;
    private final String from;
    private final boolean logResetCodes;

    public EmailService(ObjectProvider<JavaMailSender> mailSenderProvider,
                        @Value("${spring.mail.username:}") String from,
                        @Value("${allyscan.log-reset-codes:false}") boolean logResetCodes) {
        this.mailSender = mailSenderProvider.getIfAvailable();
        this.from = from;
        this.logResetCodes = logResetCodes;
    }

    public void sendPasswordResetCode(String toEmail, String code) {
        // Anyone who can read the logs could take over the account, so this is only
        // for local development, where there's usually no mail server.
        if (logResetCodes) {
            log.info("Password reset code for {}: {}", toEmail, code);
        }
        if (mailSender == null) {
            log.error("Password reset email not sent: no mail server is configured (spring.mail.* not set)");
            return;
        }
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom("Allyscan <" + from + ">");
            message.setTo(toEmail);
            message.setSubject("Your Allyscan password reset code");
            message.setText("Your password reset code is: " + code
                    + "\n\nThis code expires in 15 minutes. If you didn't request this, you can ignore this email.");
            mailSender.send(message);
        } catch (MailException e) {
            log.error("Password reset email not sent: {}", e.getMessage());
        }
    }
}
