package dev.smsrelay;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.TimeZone;
import javax.activation.CommandMap;
import javax.activation.MailcapCommandMap;
import javax.mail.Session;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;

/** 纯离线：构造、序列化并重新读取邮件，不创建任何网络传输对象。 */
public final class SampleMailTest {
  private static int checks;
  private static final long TIME = 1797661396000L;
  private static final String MARK = "【smsrelay 转发】";

  private static void check(boolean ok, String message) {
    if (!ok) throw new AssertionError(message);
    checks++;
  }

  private static SampleSms sms(String text) {
    return new SampleSms("106900003028", text, TIME, 2);
  }

  private static byte[] roundTrip(SampleSms item) throws Exception {
    long send = TIME + 506000;
    String plain = MARK + "\n【测试消息】\n" + item.plain() + "\n" + item.attempt(send);
    String html = item.html(MARK, send);
    String subject = MARK + " [测试] " + item.subject();
    Properties p = new Properties();
    p.setProperty("mail.host", "example.invalid");
    p.setProperty("mail.user", "sample");
    Session session = Session.getInstance(p);
    MimeMessage mail = new MimeMessage(session);
    mail.setFrom(new InternetAddress("sample@example.invalid"));
    mail.setSentDate(new Date(send));
    mail.setSubject(subject,"UTF-8");
    SampleMail.apply(mail, plain, html);
    mail.saveChanges();
    mail.setHeader("Message-ID", "<offline-preview@example.invalid>");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    mail.writeTo(out);
    byte[] bytes = out.toByteArray();
    MimeMessage read = new MimeMessage(session, new ByteArrayInputStream(bytes));
    check(subject.equals(read.getSubject()),"中文主题往返");
    check(read.isMimeType("multipart/alternative"),"双格式");
    MimeMultipart parts = (MimeMultipart) read.getContent();
    check(parts.getCount()==2,"两个正文版本");
    check(parts.getBodyPart(0).isMimeType("text/plain"),"纯文本优先");
    check(parts.getBodyPart(1).isMimeType("text/html"),"富文本其次");
    check(plain.equals(parts.getBodyPart(0).getContent().toString().replace("\r\n","\n")),"纯文本往返");
    check(html.equals(parts.getBodyPart(1).getContent()),"富文本往返");
    return bytes;
  }

  public static void main(String[] args) throws Exception {
    TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
    MailcapCommandMap map = new MailcapCommandMap();
    map.addMailcap("text/plain;; x-java-content-handler=com.sun.mail.handlers.text_plain");
    SampleMail.register(map);
    CommandMap.setDefaultCommandMap(map);
    check(sms(" 【青禾书店】到店【其他】").subject().equals("收到来自青禾书店的一条新短信"),"开头优先");
    check(sms("到店通知。【青禾书店】 ").subject().contains("来自青禾书店"),"末尾落款");
    check(sms("[Book Store] Hello").subject().contains("Book Store"),"半角括号");
    check(sms("请在【书店】旁等候").subject().contains("106900003028"),"正文中间不是签名");
    check(sms("【123456】正文").subject().contains("106900003028"),"纯数字不是签名");
    check(!sms("【青禾\n书店】正文").subject().contains("青禾"),"跨行签名");
    check(sms("【青禾书店】模拟验证码 123456").subject().equals("收到来自青禾书店的一条新验证码"),"标题不显示数字串");
    SampleSms unsafe = new SampleSms("123\r\nBcc: invalid", "<img src=x> & \"站点\"\r\n😀", TIME, 0);
    String escaped = unsafe.html(MARK,TIME);
    check(!unsafe.subject().contains("Bcc")&&!unsafe.sender.contains("\n"),"主题单行");
    check(!escaped.contains("<img")&&escaped.contains("&lt;img src=x&gt; &amp; &quot;站点&quot;<br>😀"),"正文转义");
    check(!escaped.contains("卡 0"),"无卡槽不显示假号码");
    check(!unsafe.attempt(TIME-1).contains("相隔"),"时钟回拨");
    check(unsafe.attempt(TIME+86400000).contains("2026-12-20 14:23:16"),"跨天保留日期");
    SampleSms demo = sms("【青禾书店】你预约的《山海图志》已到店，请于 12 月 22 日前到南门店二楼服务台领取。");
    String html = demo.html(MARK,TIME+506000);
    check(html.indexOf(demo.sender)<html.indexOf(demo.body) && html.indexOf(demo.body)<html.indexOf("模拟接收"),"正文层次");
    check(html.contains("14:23:16") && html.contains("14:31:42") && html.contains("8 分 26 秒"),"北京时间");
    check(html.contains("href=\"https://github.com/help660vip/smsrelay\"") && !html.contains("<script"),"固定链接");
    String large = sms(String.join("",Collections.nCopies(600,"😀字"))).plain();
    List<String> parts = Rules.split("【测试消息】\n"+large,SampleSms.SEGMENT_BYTES);
    check(parts.size()>1 && String.join("",parts).equals("【测试消息】\n"+large),"分段保留 Unicode");
    for (String part:parts) check((MARK+"\n[99/99]\n"+part+"\n"+demo.attempt(TIME+86400000L))
        .getBytes(StandardCharsets.UTF_8).length<=2048,"预留时间行空间");
    roundTrip(unsafe);
    byte[] wire = roundTrip(demo);
    if (args.length==1) Files.write(Paths.get(args[0]),wire,StandardOpenOption.CREATE_NEW);
    System.out.println("SAMPLE_MAIL_OK checks="+checks);
  }
}
