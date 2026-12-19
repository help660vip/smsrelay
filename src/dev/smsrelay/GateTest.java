package dev.smsrelay;

import java.io.File;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** 真机隔离入口：只改 debug.smsrelay.test_* 合成属性及专用临时目录，绝不启动采集或发送。 */
public final class GateTest {
  private static int checks;
  private static final class FakeProcess extends Process {
    volatile boolean destroyed;
    public java.io.InputStream getInputStream(){return new java.io.ByteArrayInputStream(new byte[0]);}
    public java.io.InputStream getErrorStream(){return getInputStream();}
    public java.io.OutputStream getOutputStream(){return new java.io.ByteArrayOutputStream();}
    public int waitFor(){return 0;}
    public int exitValue(){return 0;}
    public void destroy(){destroyed=true;}
  }
  private static void check(boolean ok,String label) { if(!ok)throw new AssertionError(label);checks++;System.out.println("PASS "+label); }
  private static void set(String key,String value) throws Exception {
    if(!key.startsWith("debug.smsrelay.test_"))throw new SecurityException("synthetic property required");
    PlatformBridge.call(Class.forName("android.os.SystemProperties"),null,"set",key,value);
  }
  public static void main(String[] args) throws Exception {
    android.system.Os.umask(0077);
    File home=new File(args[0]);
    if(!home.getCanonicalPath().startsWith("/data/local/tmp/smsrelay-test-")||home.exists())throw new SecurityException("fresh isolated directory required");
    new File(home,"run").mkdirs();File module=new File(home,"module");module.mkdirs();
    BootEvents.exemptions();
    String boot="debug.smsrelay.test_boot",ce="debug.smsrelay.test_ce";
    if(!BootGate.property(boot).isEmpty()||!BootGate.property(ce).isEmpty())throw new SecurityException("test properties busy");
    try {
      set(boot,"0");set(ce,"false");
      try(BootGate gate=new BootGate(home,module,boot,ce,()->BootGate.property(ce).equals("true"))) {
        FutureTask<Boolean> task=new FutureTask<>(gate::ready);Thread worker=new Thread(task,"gate-test");worker.start();
        try {
          Thread.sleep(800);check(!task.isDone(),"开机未完成时阻塞等待");
          set(boot,"1");Thread.sleep(800);check(!task.isDone(),"开机完成仍等待首次解锁");
          set(ce,"true");check(task.get(5,TimeUnit.SECONDS),"合成解锁事件唤醒且不丢事件");
          check(gate.ready(),"已解锁时立即返回，不等待下一次变化");
        } finally {gate.close();worker.join(5000);}
      }
      set(ce,"false");
      try(BootGate gate=new BootGate(home,module,boot,ce,()->false)) {
        FutureTask<Boolean> task=new FutureTask<>(gate::ready);Thread worker=new Thread(task);worker.start();
        try {
          Thread.sleep(500);Main.markStopped(home);check(!task.get(5,TimeUnit.SECONDS),"等待首次解锁时主动停止能取消阻塞");
        } finally {gate.close();worker.join(5000);}
      }
      File stop=new File(home,"run/user-stopped");check(stop.delete(),"只移除本测试自己创建的停止标记");
      try(BootGate gate=new BootGate(home,module,boot,ce,()->false)) {
        FutureTask<Boolean> task=new FutureTask<>(gate::ready);Thread worker=new Thread(task);worker.start();
        try {
          Thread.sleep(500);Logger.atomic(new File(module,"disable"),"");
          check(!task.get(5,TimeUnit.SECONDS),"模块停用能取消等待，不靠定时巡检");
        } finally {gate.close();worker.join(5000);}
      }
      File disabled=new File(module,"disable");check(disabled.delete(),"只移除本测试自己创建的disable");
      try(BootGate gate=new BootGate(home,module,boot,ce,()->true)) {
        FakeProcess fake=new FakeProcess();
        Process launched=gate.spawn(()->{Logger.atomic(disabled,"");return fake;});
        check(launched==fake&&fake.destroyed,"spawn检查与返回之间disable不会遗留child");
      }
      check(disabled.delete(),"清理本测试spawn的disable");
      try(BootGate gate=new BootGate(home,module,boot,ce,()->true)) {
        Main.markStopped(home);
        check(gate.spawn(()->{throw new AssertionError("不应spawn");})==null,"已有停止标记禁止spawn");
        String old=Main.stopToken(home);Main.markStopped(home);
        check(!Main.clearStop(home,old)&&stop.isFile(),"过期start不能清除后来的stop标记");
        check(Main.clearStop(home,Main.stopToken(home)),"人工启动仅清除已确认的同代标记");
        FakeProcess fake=new FakeProcess();
        gate.spawn(()->fake);gate.close();
        check(fake.destroyed,"监督者异常关闭会取消其child");
      }
      File movedRun=new File(home,"run-moved");
      try(BootGate gate=new BootGate(home,module,boot,ce,()->true)) {
        FakeProcess fake=new FakeProcess();gate.spawn(()->fake);
        check(new File(home,"run").renameTo(movedRun),"移动本测试run目录");
        long until=android.os.SystemClock.elapsedRealtime()+5000;
        while((!gate.watcherLost()||!fake.destroyed)&&android.os.SystemClock.elapsedRealtime()<until)Thread.sleep(20);
        check(gate.watcherLost()&&gate.cancelled()&&fake.destroyed,"run watcher失效必须fail-close");
      } finally {check(movedRun.renameTo(new File(home,"run")),"还原本测试run目录");}
      System.out.println("GATE_TEST_OK checks="+checks+" no_sms=true no_network=true");
    } finally {set(boot,"");set(ce,"");}
    System.out.flush();System.exit(0);
  }
}
