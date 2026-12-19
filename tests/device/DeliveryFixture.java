package dev.smsrelay;

import java.io.File;
import org.json.JSONObject;

/** 机主主动测试专用：只把现有渠道复制到私有隔离配置，关闭所有真实事件路线。 */
public final class DeliveryFixture {
  public static void main(String[] args) throws Exception {
    android.system.Os.umask(0077);
    if(android.os.Process.myUid()!=0||args.length!=1)throw new SecurityException("root fixture required");
    File home=new File(args[0]).getCanonicalFile();
    if(!home.getPath().startsWith("/data/local/tmp/smsrelay-test-delivery-")
        ||!home.getName().startsWith("smsrelay-test-")||home.exists())
      throw new SecurityException("fresh isolated fixture required");
    File original=new File("/data/adb/smsrelay");
    Config source;
    // 不调用服务的loadEffective：该方法会重写正式active缓存；测试准备必须只读源配置。
    try { source=Config.load(original); }
    catch(Exception invalid) { source=new Config(Config.read(new File(original,"config.active.json"))); }
    JSONObject raw=new JSONObject(source.raw.toString());
    raw.put("enabled",false);
    JSONObject routing=raw.getJSONObject("routing");
    for(String kind:Routing.KINDS)routing.getJSONObject(kind).put("enabled",false);
    raw.put("retry_seconds",new org.json.JSONArray());
    raw.getJSONObject("timeouts").put("connect_seconds",5).put("io_seconds",10).put("total_seconds",20);
    Config cfg=new Config(raw.toString());
    for(String kind:Routing.KINDS)if(Routing.enabled(cfg,kind))throw new AssertionError("live route enabled");
    if(!home.mkdirs())throw new java.io.IOException("fixture mkdir failed");
    android.system.Os.chmod(home.getPath(),0700);
    Logger.atomic(new File(home,"config.json"),raw.toString());
    System.out.println("DELIVERY_FIXTURE_READY live_routes=false max_attempts=1 wecom="
        +Routing.channel(cfg,"wecom")+" smtp="+Routing.channel(cfg,"smtp"));
    System.out.flush();System.exit(0);
  }
}
