package com.modules.authmodule.service;

import com.modules.authmodule.model.User;
import com.modules.common.email.EmailRequest;
import com.modules.common.email.EmailService;
import com.modules.common.email.LanguageEmail;
import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.model.enums.Role;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Email "Conferma email" con il link per attivare l'account. Va chiamata a transazione chiusa: il server di posta può
 * metterci secondi, e intanto una connessione al database resterebbe occupata.
 */
@Service
public class ConfirmationEmailService {

    public static final String NOT_SENT =
            "Non siamo riusciti a mandarti l'email: riprova tra qualche minuto. Se succede ancora, scrivici.";

    private final EmailService emailService;
    private final String clientUrl;
    private final Duration maxWait;

    public ConfirmationEmailService(EmailService emailService, @Value("${client.url}") String clientUrl,
                                    @Value("${app.mail.confirmation-max-wait-seconds:10}") long maxWaitSeconds) {
        this.emailService = emailService;
        this.clientUrl = clientUrl;
        this.maxWait = Duration.ofSeconds(maxWaitSeconds);
    }

    /** @return true solo se il server di posta ha accettato l'email; dopo l'attesa massima vale come non partita */
    public boolean send(User user) {
        Map<String, String> values = LanguageEmail.getCodeRegistration("IT");
        values.put("title", "Conferma email");
        values.put("confermaUrl", clientUrl + "/confirmAccount/" + user.getId() + "/" + user.getOtpConfirmEmail());
        values.put("nomeProprietario", user.getName() + " " + user.getSurname());
        String template = Role.ROLE_ADMIN.name().equals(user.getRole()) ? "AdminRegisterConfirm" : "WaiterRegisterConfirm";
        FutureTask<String> sending = new FutureTask<>(
                () -> emailService.sendEmail(new EmailRequest(user.getEmail(), "Conferma email", ""), template, values));
        Thread.ofVirtual().name("conferma-email").start(sending);
        String reason;
        try {
            String result = sending.get(maxWait.toMillis(), TimeUnit.MILLISECONDS);
            if ("SUCCESS".equals(result)) return true;
            reason = result;
        } catch (TimeoutException e) {
            sending.cancel(true);
            reason = "nessuna risposta dal server di posta in " + maxWait.toSeconds() + " secondi";
        } catch (ExecutionException e) {
            reason = String.valueOf(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reason = "interrotta";
        }
        ErrorLog.logger.error("Errore invio email di conferma all'utente {}: {}", user.getId(), reason);
        return false;
    }
}
