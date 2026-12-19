package dev.smsrelay;

import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;

/** 纯主机离线测试：直接覆盖真实 SmsMail，不依赖 SampleSms、Android 或 SMTP。 */
public final class SmsMailTest {
  private static int checks;
  private static final long TIME = 1797661396000L;
  private static final String MARK = "【smsrelay 转发】";
  private static final String PROJECT = "https://github.com/help660vip/smsrelay";

  private static void check(boolean ok, String message) {
    if (!ok) throw new AssertionError(message);
    checks++;
  }

  private static SmsMail sms(String body) {
    return new SmsMail("106900003028", body, TIME, 2, "+12025550147", "运营商甲");
  }

  private static String escaped(String text) {
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;").replace("\r", "&#13;");
  }

  private static String decoded(String text) {
    return text.replace("&#13;", "\r").replace("&#39;", "'").replace("&quot;", "\"")
        .replace("&gt;", ">").replace("&lt;", "<").replace("&amp;", "&");
  }

  private static String displayedBody(String html) {
    String start = "font-size:19px;line-height:1.75;white-space:pre-wrap\">";
    int offset = html.indexOf(start) + start.length();
    check(offset >= start.length(), "找到正文容器");
    return decoded(html.substring(offset, html.indexOf("</div>", offset)));
  }

  private static void safeDocument(String html) {
    check(html.contains("href=\"" + PROJECT + "\""), "固定项目 footer");
    check(html.indexOf("href=") == html.lastIndexOf("href="), "仅有固定链接");
    for (String token : new String[]{"<script", "<img", "<iframe", "<link", "<style", " src=", "url(", "@import"})
      check(!html.toLowerCase(Locale.ROOT).contains(token), "无主动或远端资源 " + token);
    check(html.contains("background:#fff") && html.contains("font-size:19px"), "白色卡片与清晰正文");
    check(html.contains("background:#edf3f8") && html.contains("max-width:620px"), "浅灰蓝外底与居中限宽卡片");
    check(html.contains("background:#153e5c") && html.contains("background:#d7f3f2"), "深蓝品牌栏与浅青徽章");
    check(html.contains("background:#edf8fa") && html.contains("border-left:4px solid #25a7ad"), "浅青正文卡片与色条");
    check(html.contains("role=\"presentation\"") && html.contains("border-radius:18px"), "邮件兼容表格及圆角结构");
    for (String color : new String[]{"#edf3f8", "#ffffff", "#153e5c", "#edf8fa"})
      check(html.contains("bgcolor=\"" + color + "\"") && html.contains("background-color:" + color), "背景属性和内联CSS双重颜色 " + color);
    check(!html.contains("Asia/Shanghai") && !html.contains("北京时间"), "模板不显示时区字样");
  }

  public static void main(String[] args) throws Exception {
    TimeZone original = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
      check(sms(" 【青禾书店】到店【其他】 ").subject().equals("收到来自青禾书店的一条新短信"), "开头签名优先");
      check(sms("到店通知。【青禾书店】 ").subject().equals("收到来自青禾书店的一条新短信"), "末尾中文签名");
      check(sms("[Book Store] Hello").subject().equals("收到来自Book Store的一条新短信"), "开头英文签名");
      check(sms("Hello [Book Store]").subject().equals("收到来自Book Store的一条新短信"), "末尾英文签名");
      check(sms("【123456】验证码 987654").subject().equals("收到来自106900003028的一条新验证码"), "数字不是签名且不泄露验证码");
      check(sms("请在【书店】旁等候").subject().contains("来自106900003028"), "中间不识别签名");
      check(sms("【青禾\n书店】正文").subject().contains("来自106900003028"), "跨行签名无效");
      check(sms("【青禾\r书店】正文").subject().contains("来自106900003028"), "回车签名无效");
      check(sms("【】正文").subject().contains("来自106900003028"), "空签名无效");
      check(sms("【A123】通知").subject().contains("来自A123"), "保留合法品牌数字");
      check(sms("【青禾书店】验证码 123456").subject().equals("收到来自青禾书店的一条新验证码"), "验证码标题只显示签名");
      check(new SmsMail("Bank-Service", "验证码 654321", TIME, 0, "", "").subject()
          .equals("收到来自Bank-Service的一条新验证码"), "非数字发件人保留");
      SmsMail injected = new SmsMail("BANK\r\nBcc: invalid\u0000\u0085\u2028\u2029\u202e", "正文", TIME, 0, "", "");
      check(!injected.subject().matches("(?s).*[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}].*"), "清除标题控制符和换行");
      check(injected.subject().startsWith("收到来自BANK"), "标题清理不伪造发件人");
      check(new SmsMail(null, null, 0, -1, null, null).subject().equals("收到来自未知的一条新短信"), "空字段安全");
      check(new SmsMail("\r\n\u202e", "正文", 0, -1, null, null).subject().equals("收到来自未知的一条新短信"), "纯控制发件人未知");

      String body = "\n  【青禾书店】验证码 001234\r\n<em>原文</em> & \"引号\" '单引号'\r单独回车\n"
          + "\t😀𠮷 e\u0301 中文\u200d\u2028\u2029\nhttps://example.invalid/a?x=1&y=2\n  ";
      String html = sms(body).html(MARK, TIME + 506000);
      check(body.equals(displayedBody(html)), "正文所有 Unicode/空格/CRLF/CR/LF/制表符原样保留");
      check(html.contains(escaped(body)), "正文整段安全转义不提取或改写验证码");
      check(!html.contains("<em>"), "正文标签不执行");
      check(!html.contains("模拟接收") && !html.contains("测试消息"), "真实短信不带模拟测试标签");
      check(!sms(body).subject().contains("模拟") && !sms(body).subject().contains("测试"), "真实主题无测试前缀");
      check(html.contains("font:bold 28px/1.3") && html.contains("color:#52677b"), "大号深蓝发件人与弱化说明");
      check(html.contains("接收信息") && html.contains("border-bottom:1px solid #e9eff4"), "接收信息独立分区和细分行");
      check(html.contains(">验证码</span>") && sms("普通通知").html(MARK,TIME).contains(">新短信</span>"), "徽章区分验证码和一般短信");
      check(!html.contains(sms(body).subject()), "正文不重复整条邮件主题");
      check(html.indexOf("106900003028") < html.indexOf(escaped(body))
          && html.indexOf(escaped(body)) < html.indexOf("接收时间："), "发件人正文时间层次");
      check(html.contains("接收时间：2026-12-19 14:23:16"), "实际接收时间仍按上海计算且保留秒");
      check(html.contains("本次开始发送：2026-12-19 14:31:42"), "本次开始发送时间仍按上海计算且保留秒");
      check(html.contains("相隔 8 分 26 秒"), "正常相隔时间");
      check(!html.contains("送达") && !html.contains("已读"), "不将开始发送称为送达已读");
      check(html.contains("接收卡：卡2"), "保留接收卡");
      check(html.contains("运营商：运营商甲"), "保留运营商");
      check(html.contains("本机号码：+12025550147"), "保留本机号码");
      check(html.contains(MARK), "保留转发标识");
      safeDocument(html);

      String unsafe = "<b data-x=\"1\">&'\r\n😀</b>";
      String fields = new SmsMail(unsafe, "正文", TIME, 1, unsafe, unsafe).html(unsafe, TIME);
      check(!fields.contains("<b ") && fields.contains(escaped(unsafe)), "发件人和标识转义");
      check(fields.contains("运营商：" + escaped(unsafe)), "运营商原文安全转义");
      check(fields.contains("本机号码：" + escaped(unsafe)), "本机号码原文安全转义");
      check(fields.contains("相隔 0 秒"), "零间隔");
      safeDocument(fields);

      String unknown = new SmsMail("Sender", "正文", 0, -1, null, " ").html(null, 0);
      for (String label : new String[]{"接收卡：未知", "运营商：未知", "本机号码：未知", "接收时间：未知", "本次开始发送：未知"})
        check(unknown.contains(label), "未知字段不伪造 " + label);
      check(!unknown.contains("卡-1") && !unknown.contains("1970-") && !unknown.contains("相隔"), "未知时间卡槽不伪造");
      check(new SmsMail("Sender", "正文", TIME, 0, "未知", "未知").html(MARK, TIME).contains("接收卡：未知"), "零卡槽未知");
      check(!sms("正文").html(MARK, TIME - 1).contains("相隔"), "时钟回拨不显示负间隔");
      check(sms("正文").html(MARK, TIME - 1).contains("时钟可能已调整"), "说明时钟回拨");
      check(sms("正文").html(MARK, TIME + 86400000L).contains("本次开始发送：2026-12-20 14:23:16"), "跨天保留完整日期");
      SimpleDateFormat parse = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
      parse.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
      long midnight = parse.parse("2026-12-31 23:59:59").getTime();
      String rollover = new SmsMail("Sender", "正文", midnight, 1, "未知", "未知").html(MARK, midnight + 2000);
      check(rollover.contains("接收时间：2026-12-31 23:59:59")
          && rollover.contains("本次开始发送：2027-01-01 00:00:01") && rollover.contains("相隔 2 秒"), "跨年按上海时区计算");

      String payload = "\r\n【旧标识】\n发件人：OLD\r接收卡：未知\n\n" + body + "\n尾行\r\n";
      String fallback = SmsMail.fallbackHtml(payload);
      check(payload.equals(displayedBody(fallback)), "fallback 完整原文保留");
      check(!fallback.contains("本次开始发送") && !fallback.contains("接收时间：")
          && !fallback.contains("运营商：") && !fallback.contains("本机号码："), "fallback 不重建未知元数据");
      check(!fallback.contains("模拟接收") && !fallback.contains("测试消息"), "fallback 不加模拟标签");
      safeDocument(fallback);
      check(displayedBody(SmsMail.fallbackHtml(null)).isEmpty(), "空 fallback 不伪造内容");
      check(displayedBody(sms("").html(MARK, TIME)).isEmpty(), "空正文不伪造内容");
      String large = String.join("", java.util.Collections.nCopies(3000, "😀𠮷\r\n<&>"));
      check(large.equals(displayedBody(sms(large).html(MARK, TIME))), "长正文不截断或损坏 Unicode");
      String zoneInBody = "原短信原样保留：Asia/Shanghai、北京时间";
      check(zoneInBody.equals(displayedBody(sms(zoneInBody).html(MARK,TIME))), "仅移除模板时区文案不修改短信原文");
      System.out.println("SMS_MAIL_OK checks=" + checks);
    } finally {
      TimeZone.setDefault(original);
    }
  }
}
