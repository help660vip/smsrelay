package dev.smsrelay;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 真实短信的离线邮件展示；不读取设备、配置或网络，不修改原始纯文本任务。 */
final class SmsMail {
  private static final String TAG = "(?:【([^】\\r\\n]{1,24})】|\\[([^\\]\\r\\n]{1,24})\\])";
  private static final Pattern START = Pattern.compile("^" + TAG);
  private static final Pattern END = Pattern.compile(TAG + "$");
  private static final Pattern NAME = Pattern.compile("[\\p{L}][\\p{L}\\p{N} ·._-]{0,23}");
  private static final String PROJECT = "https://github.com/help660vip/smsrelay";
  private final String sender, body, receiver, carrier;
  private final long received;
  private final int slot;

  SmsMail(String sender, String body, long received, int slot, String receiver, String carrier) {
    this.sender = known(sender);
    this.body = body == null ? "" : body;
    this.received = received;
    this.slot = slot;
    this.receiver = known(receiver);
    this.carrier = known(carrier);
  }

  private static String known(String text) {
    return text == null || text.trim().isEmpty() ? "未知" : text;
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
    if (name.isEmpty()) name = sender;
    // 只清理标题；HTML 正文和元数据保留原文。字母发件人同样有意义。
    name = known(name.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ").trim());
    return "收到来自" + name + "的一条新" + (text.contains("验证码") ? "验证码" : "短信");
  }

  private static String clock(long at) {
    if (at <= 0) return "未知";
    SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
    format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
    return format.format(new Date(at));
  }

  private String attempt(long at) {
    String label = "本次开始发送：" + clock(at);
    if (received <= 0 || at <= 0) return label;
    if (at < received) return label + " · 发送时间早于接收时间（时钟可能已调整）";
    long seconds = (at - received) / 1000;
    long minutes = seconds / 60;
    return label + " · 相隔 " + (minutes > 0 ? minutes + " 分 " : "") + seconds % 60 + " 秒";
  }

  private static String escape(String text) {
    // CR 用字符引用保留，避免 HTML 解析器把 CR/CRLF 归一化；LF 和制表符由 pre-wrap 显示。
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;").replace("\r", "&#13;");
  }

  private static String opening(String badge) {
    return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
        + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"></head>"
        + "<body style=\"margin:0;padding:0;background:#edf3f8;background-color:#edf3f8;color:#203449;font-family:Arial,sans-serif\">"
        + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" bgcolor=\"#edf3f8\" style=\"background-color:#edf3f8\">"
        + "<tr><td align=\"center\" style=\"padding:28px 12px\">"
        + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" bgcolor=\"#ffffff\""
        + " style=\"max-width:620px;background:#fff;background-color:#ffffff;border:1px solid #dce6ee;border-radius:18px;overflow:hidden;word-break:break-word;overflow-wrap:anywhere\">"
        + "<tr><td bgcolor=\"#153e5c\" style=\"padding:22px 24px;background:#153e5c;background-color:#153e5c;border-radius:17px 17px 0 0;border-bottom:4px solid #25a7ad\">"
        + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>"
        + "<td style=\"color:#ffffff;font-size:17px;font-weight:bold;letter-spacing:1px\">smsrelay</td>"
        + "<td align=\"right\"><span style=\"display:inline-block;padding:5px 12px;background:#d7f3f2;color:#12656b;border-radius:20px;font-size:12px;font-weight:bold\">"
        + escape(badge) + "</span></td></tr></table></td></tr><tr><td style=\"padding:26px 24px 20px\">";
  }

  private static String closing(String marker) {
    return "</td></tr></table>"
        + "<div style=\"padding:18px 12px 2px;color:#7a8c9d;font-size:12px;line-height:1.8;white-space:pre-wrap\">"
        + escape(marker == null ? "" : marker)
        + (marker == null || marker.isEmpty() ? "" : "<br>")
        + "<a href=\"" + PROJECT
        + "\" rel=\"noreferrer noopener\" style=\"color:#6a8195;text-decoration:none\">smsrelay · 项目主页 ↗</a>"
        + "</div></td></tr></table></body></html>";
  }

  private static String bodyCard(String text) {
    return "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" bgcolor=\"#edf8fa\""
        + " style=\"background:#edf8fa;background-color:#edf8fa;border-left:4px solid #25a7ad;border-radius:10px\"><tr>"
        + "<td style=\"padding:20px 18px;color:#184856\"><div style=\"font-size:19px;line-height:1.75;white-space:pre-wrap\">"
        + escape(text) + "</div></td></tr></table>";
  }

  private static String detail(String text) {
    return "<tr><td style=\"padding:9px 0;border-bottom:1px solid #e9eff4;font-size:13px;line-height:1.85;color:#52677b;white-space:pre-wrap\">"
        + escape(text) + "</td></tr>";
  }

  String html(String marker, long sendingAt) {
    return opening(body.contains("验证码") ? "验证码" : "新短信")
        + "<div style=\"margin:0 0 7px;font-size:12px;color:#71869a\">发件人</div>"
        + "<div style=\"margin:0 0 24px;font:bold 28px/1.3 Arial,sans-serif;color:#153e5c;white-space:pre-wrap\">"
        + escape(sender) + "</div>"
        + bodyCard(body)
        + "<div style=\"margin:27px 0 6px;font-size:12px;font-weight:bold;letter-spacing:1px;color:#16818a\">接收信息</div>"
        + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\">"
        + detail("接收时间：" + clock(received))
        + detail(attempt(sendingAt))
        + detail("接收卡：" + (slot > 0 ? "卡" + slot : "未知"))
        + detail("运营商：" + carrier)
        + detail("本机号码：" + receiver)
        + "</table>" + closing(marker);
  }

  /** 旧队列只有完整 payload 时，不猜测字段、时间或签名。 */
  static String fallbackHtml(String payload) {
    return opening("短信") + bodyCard(payload == null ? "" : payload) + closing("");
  }
}
