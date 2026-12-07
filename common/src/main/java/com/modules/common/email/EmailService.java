package com.modules.common.email;

import com.axiomgroup.mail.service.AxiomEmailService;
import com.modules.common.logs.errorlog.ErrorLog;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

import java.util.List;
import java.util.Map;

/**
 * Email transazionali (template Thymeleaf), inviate con {@link AxiomEmailService} (axiom-mail-starter) tramite
 * l'SMTP di {@code spring.mail.*}.
 * <p>
 * Mittente: {@code axiom.mail.from} (es. {@code DineUp <noreply@dominio.it>}); se vuota, {@code spring.mail.username}.
 * L'indirizzo deve essere autorizzato all'invio sull'account SMTP configurato.
 */
@Service
public class EmailService {

    @Autowired
    private AxiomEmailService axiomEmailService;

    @Autowired
    private TemplateEngine templateEngine;


    public boolean sendEmail(String to, String subject, String templateName, Context context) {
        try {
            axiomEmailService.sendHtmlPropagatingErrors(to, subject, getHtmlContent(templateName, context));
            return true;
        } catch (Exception e) {
            ErrorLog.logger.error("Errore invio email, ", e);
            return false;
        }
    }

    /**
     * Come {@link #sendEmail(String, String, String, Context)} ma con Reply-To (es. modulo contatti: rispondendo
     * si scrive direttamente a chi ha compilato il form). replyTo null/vuoto = nessun Reply-To.
     */
    public boolean sendEmailWithReplyTo(String to, String replyTo, String subject, String templateName, Context context) {
        try {
            axiomEmailService.sendHtmlPropagatingErrors(List.of(to), replyTo, subject,
                    getHtmlContent(templateName, context), List.of());
            return true;
        } catch (Exception e) {
            ErrorLog.logger.error("Errore invio email, ", e);
            return false;
        }
    }

    private String getHtmlContent(String templateName, Context context) {
        return templateEngine.process(templateName, context);
    }

    private boolean sendEmail(String to, String subject, String content) {
        try {
            axiomEmailService.sendHtmlPropagatingErrors(to, subject, content);
            return true;
        } catch (Exception e) {
            ErrorLog.logger.error("Errore invio email, ", e);
            return false;
        }
    }

    public String sendEmail(EmailRequest emailRequest, String template, Map<String, String> values) {
        boolean flag = false;
        try {
            if(template != null) {
                Context context = new Context();
                for(Map.Entry<String, String> value : values.entrySet()){
                    context.setVariable(value.getKey(), value.getValue());
                }
                flag = sendEmail(emailRequest.getTo(), emailRequest.getSubject(), template, context);
            }else{
                flag = sendEmail(emailRequest.getTo(), emailRequest.getSubject(), emailRequest.getContent());
            }
        } catch (Exception e){
            return "Error";
        }
        if (flag)
            return "SUCCESS";
        return "Errore invio email";
    }

}
