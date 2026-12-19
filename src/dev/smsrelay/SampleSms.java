package dev.smsrelay;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 只用于 WebUI 手动输入的模拟短信。没有系统短信、SIM 或配置读取权限依赖。 */
final class SampleSms {
  static final String KEY_PREFIX = "web-test:sms-v1:";
  static final int SEGMENT_BYTES = 1710;
  private static final String TAG = "(?:【([^】\\r\\n]{1,24})】|\\[([^\\]\\r\\n]{1,24})\\])";
  private static final Pattern START = Pattern.compile("^" + TAG);
  private static final Pattern END = Pattern.compile(TAG + "$");
  private static final Pattern NAME = Pattern.compile("[\\p{L}][\\p{L}\\p{N} ·._-]{0,23}");
  private static final String PROJECT = "https://github.com/help660vip/smsrelay";
  final String sender, body;
  final long received;
  final int slot;

  SampleSms(String source, String body, long received, int slot) {
    String oneLine = source.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ").trim();
    this.sender = oneLine.isEmpty() ? "模拟号码" : oneLine;
    this.body = body.replace("\r\n", "\n").replace('\r', '\n');
    this.received = received;
    this.slot = slot;
  }

  private static String signature(Matcher match) {
    if (!match.find()) return "";
    String value = (match.group(1) == null ? match.group(2) : match.group(1)).trim();
    return NAME.matcher(value).matches() ? value : "";
  }

  String subject() {
    String text = body.trim();
    String name = signature(START.matcher(text));
    if (name.isEmpty()) name = signature(END.matcher(text));
    if (name.isEmpty()) name = sender.matches("\\+?[0-9* -]{3,24}") ? sender : "模拟号码";
    return "收到来自" + name + "的一条新" + (text.contains("验证码") ? "验证码" : "短信");
  }

  private static String clock(long at) {
    SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
    format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
    return format.format(new Date(at));
  }

  private String receipt() {
    return "模拟接收：" + clock(received) + "（北京时间）" + (slot > 0 ? " · 卡 " + slot : "");
  }

  String attempt(long at) {
    String label = "本次开始发送：" + clock(at);
    if (received <= 0 || at < received) return label;
    long seconds = (at - received) / 1000;
    long minutes = seconds / 60;
    return label + " · 相隔 " + (minutes > 0 ? minutes + " 分 " : "") + seconds % 60 + " 秒";
  }

  String plain() {
    return sender + "\n\n" + body + "\n\n" + receipt();
  }

  private static String escape(String text) {
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;");
  }

  String html(String marker, long at) {
    // 邮件主题由客户端显示。正文不重复标题，不加载图片、字体或跟踪资源。
    return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
        + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"></head>"
        + "<body style=\"margin:0;background:#fff;color:#171919;font-family:sans-serif\">"
        + "<div style=\"max-width:620px;margin:0 auto;padding:24px 18px;word-break:break-word;overflow-wrap:anywhere\">"
        + "<div style=\"font:bold 28px/1.3 Arial,sans-serif\">" + escape(sender) + "</div>"
        + "<p style=\"margin:14px 0 26px;font-size:19px;line-height:1.75\">"
        + escape(body).replace("\n", "<br>") + "</p>"
        + "<div style=\"font-size:13px;line-height:1.85;color:#5b6564\">" + escape(receipt())
        + "<br>" + escape(attempt(at)) + "<br>" + escape(marker) + " 测试消息 · "
        + "<a href=\"" + PROJECT + "\" rel=\"noreferrer noopener\" style=\"color:#45665f\">smsrelay ↗</a>"
        + "</div></div></body></html>";
  }
}
