package dev.smsrelay;

import javax.activation.MailcapCommandMap;
import javax.mail.MessagingException;
import javax.mail.internet.MimeBodyPart;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;

/** 真实短信和模拟邮件共用的纯文本/HTML MIME 构造，供不同邮件客户端选择。 */
final class SampleMail {
  static void register(MailcapCommandMap map) {
    map.addMailcap("text/html;; x-java-content-handler=com.sun.mail.handlers.text_html");
    map.addMailcap("multipart/*;; x-java-content-handler=com.sun.mail.handlers.multipart_mixed");
  }

  static void apply(MimeMessage mail, String plain, String html) throws MessagingException {
    MimeMultipart alternatives = new MimeMultipart("alternative");
    MimeBodyPart text = new MimeBodyPart();
    text.setText(plain, "UTF-8");
    alternatives.addBodyPart(text);
    MimeBodyPart rich = new MimeBodyPart();
    rich.setText(html, "UTF-8", "html");
    alternatives.addBodyPart(rich);
    mail.setContent(alternatives);
  }
}
