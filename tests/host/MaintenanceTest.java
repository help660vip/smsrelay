package dev.smsrelay;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.json.JSONObject;

/** 主机隔离：不访问手机目录、短信、收件人、设备时钟或网络。 */
public final class MaintenanceTest {
  static final List<String> failures = new ArrayList<>();
  static int checks;
  static void check(boolean ok, String label) {
    checks++;
    if (!ok) failures.add(label);
  }
  static void expectInvalid(String text,String key,Object value) throws Exception {
    boolean rejected=false;
    try { new Config(JsonEdits.set(text,key,value)); }
    catch (IllegalArgumentException | org.json.JSONException expected) { rejected=true; }
    check(rejected,"无效整数被接受："+key+"="+value);
  }
  static class Clock implements Logger.Clock {
    long wall=1797661396000L,mono=1000;
    public long wall(){return wall;}
    public long mono(){return mono;}
  }
  public static void main(String[] args) throws Exception {
    Path dir=Files.createTempDirectory(Paths.get("build"),"maintenance-");
    java.util.concurrent.atomic.AtomicInteger writes=new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.FutureTask<String> pending=new java.util.concurrent.FutureTask<>(()->{
      writes.incrementAndGet();return "saved";
    });
    check(Control.awaitResult(pending,0).contains("timeout"),"没有返回超时");
    pending.run();check(writes.get()==0,"报告超时之后仍执行尚未开始的写操作");
    java.util.concurrent.FutureTask<String> completed=new java.util.concurrent.FutureTask<>(()->"ok");
    completed.run();check(Control.awaitResult(completed,0).equals("ok"),"丢失已完成的响应");
    java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release=new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.FutureTask<String> running=new java.util.concurrent.FutureTask<>(()->{
      entered.countDown();release.await();writes.incrementAndGet();return "finished";
    });
    Thread thread=new Thread(running);thread.start();
    try {
      check(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"正在执行的命令没有进入");
      check(Control.awaitResult(running,0).contains("timeout"),"运行中的命令超时应返回未知结果");
    } finally { release.countDown();thread.join(5000); }
    check(!thread.isAlive()&&writes.get()==1,"超时中断已开始的事务或重复执行");
    Path file=dir.resolve("config.json");
    String original=Config.read(new File("module/config/config.json"));
    Config cfg=new Config(original);
    String edited=JsonEdits.set(original,"retention.history_days",12);
    check(edited.equals(original.replace("\"history_days\": 7", "\"history_days\": 12")),"修改破坏注释或格式");
    expectInvalid(original,"retention.history_days",1.75);
    expectInvalid(original,"logging.days",4294967303L);
    expectInvalid(original,"schema_version",1.5);
    expectInvalid(original,"filters.sim_slots",new org.json.JSONArray("[1.5]"));
    expectInvalid(original,"retry_seconds",new org.json.JSONArray("[1.5]"));
    check(new Config(JsonEdits.set(original,"logging.days","7")).logging.getInt("days")==7,"旧版数字字符串");
    Files.write(file,original.getBytes(StandardCharsets.UTF_8));
    android.system.Os.reject=true;
    try { Logger.atomic(file.toFile(),edited); check(false,"未报告权限失败"); }
    catch(IOException expected) { check(Config.read(file.toFile()).equals(original),"权限失败后正式配置已被替换"); }
    finally { android.system.Os.reject=false; }
    try(java.util.stream.Stream<Path> paths=Files.list(dir)){check(paths.count()==1,"临时文件残留");}
    Logger.atomic(file.toFile(),edited);
    check(Config.read(file.toFile()).equals(edited),"正常替换失败");
    Clock clock=new Clock();
    Path log=dir.resolve("logs/service.log");
    try(Logger logger=new Logger(dir.toFile(),cfg,clock)) {
      logger.log("INFO","普通记录，正文不是级别 |WARN| text");
      logger.log("ERROR","真正告警");
      String tail=Control.tail(dir.toFile(),true);
      check(tail.contains("真正告警")&&!tail.contains("普通记录"),"正文中的 WARN 被误算为告警");
      long now=clock.wall;
      clock.wall+=3600000;clock.mono+=100;
      logger.log("INFO","同一天时钟突跳");
      JSONObject meta=new JSONObject(Config.read(dir.resolve("logs/maintenance.json").toFile()));
      check(meta.optLong("hold_until")>now+3600000,"同日时钟跳变保护未落盘");
    }
    long edge=Rules.cutoff(clock.wall,"Asia/Shanghai",7);
    Files.write(log,((edge-1)+"|date|INFO|旧记录\n"+edge+"|date|INFO|边界\n").getBytes(StandardCharsets.UTF_8));
    try(Logger logger=new Logger(dir.toFile(),cfg,clock)) {
      check(Config.read(log.toFile()).contains("旧记录"),"同日时间突跳后重启提前删除记录");
    }
    Path second=Files.createDirectory(dir.resolve("other"));
    Files.createDirectories(second.resolve("logs"));
    Path f=second.resolve("logs/service.log");
    Files.copy(log,f);
    try(Logger logger=new Logger(second.toFile(),cfg,clock)) {
      String data=Config.read(f.toFile());
      check(!data.contains("旧记录")&&data.contains("边界"),"七自然日边界");
    }
    String pad=String.join("",Collections.nCopies(30,"中文长行🍵"));
    try(BufferedWriter w=Files.newBufferedWriter(f,StandardCharsets.UTF_8)) {
      for(int i=0;i<12000;i++)w.write(clock.wall+"|date|"+(i%10==0?"WARN":"INFO")+"|"+pad+"编号"+i+"\r\n");
      w.write(clock.wall+"|date|ERROR|末行 sample@example.invalid 12345678901");
    }
    long start=System.nanoTime();
    for(boolean warn:new boolean[]{false,true}){
      String data=Control.tail(second.toFile(),warn);
      String[] rows=data.split("\n");
      check(rows.length==50 && rows[0].endsWith("编号"+(warn?11510:11951)),"最近 50 条与顺序");
      check(!data.contains("\ufffd")&&!data.contains("\r")&&data.contains(pad),"跨块 Unicode 与 CRLF");
      check(rows[49].contains("末行 [EMAIL] [NUMBER]"),"最后一行与脱敏");
    }
    System.out.println("log_bytes="+Files.size(f)+" two_reads_ms="+(System.nanoTime()-start)/1000000);
    Files.write(f, ("1|date|WARN|有效行\n"+String.join("",Collections.nCopies(40000,"X"))+
        "|date|ERROR|损坏长行\n2|date|INFO|普通日志\n").getBytes(StandardCharsets.UTF_8));
    check(Control.tail(second.toFile(),true).equals("1|date|WARN|有效行\n"),"损坏长行影响邻近记录");
    Files.write(f,"1|date|INFO|单行".getBytes(StandardCharsets.UTF_8));
    check(Control.tail(second.toFile(),false).equals("1|date|INFO|单行\n"),"无换行的单行日志");
    check(Control.tail(second.toFile(),true).isEmpty(),"无警告的日志");
    Files.write(f,new byte[0]);check(Control.tail(second.toFile(),true).isEmpty(),"空日志");
    System.out.println("checks="+checks+" failures="+failures.size());
    for(String s:failures) System.out.println("FAIL "+s);
    if(!failures.isEmpty())throw new AssertionError("maintenance regression");
  }
}
