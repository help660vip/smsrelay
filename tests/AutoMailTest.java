package dev.smsrelay;

import java.io.*;
import java.util.*;
import javax.mail.internet.*;
import org.json.*;

/** Calls the real SMTP message constructor, but never constructs a transport or contacts a server. */
public final class AutoMailTest {
  static int checks;
  static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;}
  static JSONObject job(String kind,String payload)throws Exception {
    return new JSONObject().put("channel","smtp").put("kind",kind).put("payload",payload)
        .put("message_id","offline-auto-001").put("relay_marker","【smsrelay 转发】");
  }
  static MimeMessage roundTrip(Config cfg,JSONObject job)throws Exception {
    MimeMessage mail=SendWorker.prepareSmtp(cfg,job);
    ByteArrayOutputStream out=new ByteArrayOutputStream();mail.writeTo(out);
    MimeMessage parsed=new MimeMessage(mail.getSession(),new ByteArrayInputStream(out.toByteArray()));
    check(parsed.getMessageID().equals("<smsrelay.offline-auto-001@smsrelay.local>"),"stable Message-ID preserved");
    check(parsed.getAllRecipients().length==1&&parsed.getAllRecipients()[0].toString().equals("recipient@example.invalid"),"snapshot recipient unchanged");
    check(parsed.getFrom()[0].toString().equals("sender@example.invalid"),"sender unchanged");
    return parsed;
  }
  static void alternatives(MimeMessage mail,String payload,String needle)throws Exception {
    check(mail.isMimeType("multipart/alternative"),"actual production constructor emits multipart/alternative");
    MimeMultipart parts=(MimeMultipart)mail.getContent();
    check(parts.getCount()==2&&parts.getBodyPart(0).isMimeType("text/plain")&&parts.getBodyPart(1).isMimeType("text/html"),"plain first, HTML second");
    check(parts.getBodyPart(0).getContent().toString().replace("\r\n","\n").equals(payload.replace("\r\n","\n")),"original plain payload preserved");
    String html=parts.getBodyPart(1).getContent().toString();
    check(html.contains(needle),"HTML contains escaped original body");
    check(!html.contains("模拟接收")&&!html.contains(" 测试消息 · "),"normal route is not the sample template");
  }
  public static void main(String[] args)throws Exception {
    Config cfg=Config.load(new File("module/config"));
    cfg.raw.put("message_subject","OLD SUBJECT");
    String body="【转发验收】虚构验证码482913。\n<b>原文</b> & 😀";
    String plain="【smsrelay 转发】\n发件人：12025550123\n接收卡：卡2 · TEST\n本机号码：TEST_NUMBER\n时间：synthetic\n\n"+body;
    JSONObject meta=new JSONObject().put("sender","12025550123").put("body",body)
        .put("received",1797690000000L).put("slot",2).put("receiver","TEST_NUMBER").put("carrier","TEST");
    JSONObject automatic=job("sms",plain).put("sms_meta",meta);
    check(!automatic.has("sample_html")&&!automatic.has("sample_subject"),"fixture is genuine automatic job shape, not WebUI sample");
    String before=automatic.toString(),config=cfg.raw.toString();
    MimeMessage mail=roundTrip(cfg,automatic);
    alternatives(mail,plain,"&lt;b&gt;原文&lt;/b&gt; &amp; 😀");
    check(mail.getSubject().equals("【smsrelay 转发】 收到来自转发验收的一条新验证码"),"automatic subject uses SMS signature without code digits");
    check(before.equals(automatic.toString())&&config.equals(cfg.raw.toString()),"message preparation never changes snapshot or job");
    check(mail.getSession().getProperty("mail.smtp.ssl.checkserveridentity").equals("true")
        &&mail.getSession().getProperty("mail.smtp.ssl.enable").equals("true"),"implicit TLS and server identity settings preserved");
    for(String kind:new String[]{"call","notification","test",""}) {
      MimeMessage other=roundTrip(cfg,job(kind,plain));
      check(other.isMimeType("text/plain")&&other.getContent().toString().equals(plain),kind+" keeps original plain format");
      check(other.getSubject().equals("OLD SUBJECT"),"non-SMS subject unchanged");
    }
    MimeMessage old=roundTrip(cfg,job("sms",plain));
    alternatives(old,plain,"&lt;b&gt;原文&lt;/b&gt;");
    check(old.getSubject().equals("OLD SUBJECT"),"old task without metadata keeps original subject");
    String huge=String.join("",Collections.nCopies(2000,"完整😀<&>\n"));
    alternatives(roundTrip(cfg,job("sms",huge)),huge,"完整😀&lt;&amp;&gt;");
    JSONObject manual=job("sms",plain).put("sample_subject","[测试] old manual subject")
        .put("sample_html","<html><body>ONLY_MANUAL_SAMPLE</body></html>");
    MimeMessage sample=roundTrip(cfg,manual);
    check(sample.getSubject().equals("[测试] old manual subject"),"WebUI sample subject remains independent");
    check(((MimeMultipart)sample.getContent()).getBodyPart(1).getContent().toString().contains("ONLY_MANUAL_SAMPLE"),"WebUI sample HTML retained");
    cfg.smtp.put("tls","starttls").put("port",587);
    MimeMessage tls=SendWorker.prepareSmtp(cfg,automatic);
    check(tls.getSession().getProperty("mail.smtp.starttls.required").equals("true")
        &&tls.getSession().getProperty("mail.smtp.ssl.enable").equals("false"),"mandatory STARTTLS preserved");
    System.out.println("AUTO_MAIL_OK checks="+checks+" no_network=true");
  }
}
