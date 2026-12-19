package dev.smsrelay;

import android.os.FileObserver;
import java.io.File;
import java.io.IOException;

/** 只等待 Magisk 的只读属性变更与文件事件，不轮询短信、锁屏、网络或进程。 */
final class BootGate implements AutoCloseable {
  private final File home, module;
  private final Object wake = new Object();
  private final FileObserver flags, commands;
  private final String[] resetprop;
  private final String bootKey,ceKey;
  private final java.util.concurrent.Callable<Boolean> unlock;
  private volatile Process waiting;
  private volatile boolean closed;
  private volatile boolean lost;
  private String lastState = "";
  volatile Process child;

  BootGate(File home) throws Exception {
    this(home,new File(Main.module()),"sys.boot_completed","sys.user.0.ce_available",BootEvents::unlocked);
  }

  // 只供包内隔离测试注入合成属性。正式入口始终使用上面的系统状态构造器。
  BootGate(File home,File module,String bootKey,String ceKey,java.util.concurrent.Callable<Boolean> unlock) throws Exception {
    this.home=home;this.module=module;this.bootKey=bootKey;this.ceKey=ceKey;this.unlock=unlock;
    if(!module.isDirectory()||!new File(home,"run").isDirectory())throw new IOException("watch_directory_missing");
    BootEvents.exemptions();
    resetprop=findResetprop();
    flags=observer(module,true);
    commands=observer(new File(home,"run"),false);
    try { flags.startWatching();commands.startWatching(); }
    catch(RuntimeException failure) {
      flags.stopWatching();commands.stopWatching();throw failure;
    }
  }

  private FileObserver observer(File dir, boolean moduleFlags) {
    return new FileObserver(dir.getPath(), FileObserver.CREATE|FileObserver.MOVED_TO|
        FileObserver.DELETE_SELF|FileObserver.MOVE_SELF|FileObserver.CLOSE_WRITE) {
      @Override public void onEvent(int event,String path) {
        boolean invalid=(event&(FileObserver.DELETE_SELF|FileObserver.MOVE_SELF))!=0;
        if (!invalid && moduleFlags && !disabled()) return;
        if (!invalid && !moduleFlags && !stopped()) return;
        synchronized(wake) {
          if(invalid)lost=true;
          if(waiting!=null)waiting.destroy();
          // 用户停止由核心完成有序关闭，不能在响应返回前杀掉它。
          if((moduleFlags||invalid) && child!=null)child.destroy();
          wake.notifyAll();
        }
      }
    };
  }

  private String[] findResetprop() throws Exception {
    for(String path:new String[]{"/debug_ramdisk/resetprop","/sbin/resetprop","/data/adb/magisk/resetprop"})
      if(new File(path).canExecute())return new String[]{path};
    if(new File("/data/adb/magisk/magisk").canExecute())return new String[]{"/data/adb/magisk/magisk","resetprop"};
    throw new IOException("property_wait_unavailable");
  }

  boolean disabled() { return !module.isDirectory() || new File(module,"disable").exists() || new File(module,"remove").exists(); }
  boolean stopped() { return new File(home,"run/user-stopped").exists(); }
  boolean watcherLost() { return lost; }
  boolean cancelled() { return closed || lost || disabled() || stopped(); }

  Process spawn(java.util.concurrent.Callable<Process> launch) throws Exception {
    synchronized(wake) {
      if(cancelled())return null;
      Process p=launch.call();
      child=p;
      // 覆盖检查后、ProcessBuilder.start 返回前出现 disable/stop 的窗口。
      if(cancelled())p.destroy();
      return p;
    }
  }

  static String property(String name) throws Exception {
    return (String)PlatformBridge.call(Class.forName("android.os.SystemProperties"),null,"get",name);
  }

  void state(String name) throws Exception {
    if(name.equals(lastState))return;
    Logger.atomic(new File(home,"run/last-error.txt"),name);
    lastState=name;
  }

  boolean ready() throws Exception {
    int inconsistent=0;
    while(!closed) {
      if(cancelled())return false;
      // 先读旧值再查询用户状态，避免状态已变化却开始等待下一次变化的丢事件窗口。
      String boot=property(bootKey),ce=property(ceKey);
      String state=Lifecycle.state(disabled(),stopped(),boot.equals("1"),unlock.call());
      state(state);
      if(Lifecycle.terminal(state))return false;
      if(state.equals("startup_initializing"))return true;
      if(boot.equals("1") && (ce.equals("true")||ce.equals("1"))) {
        // 属性与 UserManager 更新可能短暂错开；绝不把 CE 属性替代解锁权限判断。
        long delay=Lifecycle.backoff(++inconsistent);
        if(delay<0)throw new IOException("unlock_state_inconsistent");
        if(!pause(delay))return false;
        continue;
      }
      String name=boot.equals("1")?ceKey:bootKey;
      String old=boot.equals("1")?ce:boot;
      java.util.ArrayList<String> args=new java.util.ArrayList<>(java.util.Arrays.asList(resetprop));
      args.add("-w");args.add(name);args.add(old);
      Process p;
      synchronized(wake) {
        if(cancelled())return false;
        p=new ProcessBuilder(args).redirectErrorStream(true).start();waiting=p;
      }
      Main.discard(p.getInputStream());
      int result=p.waitFor();
      synchronized(wake){waiting=null;}
      if(cancelled())return false;
      if(result!=0)throw new IOException("property_wait_failed");
    }
    return false;
  }

  boolean pause(long millis) throws InterruptedException {
    long end=System.nanoTime()+millis*1000000L;
    synchronized(wake) {
      while(!cancelled()) {
        long left=end-System.nanoTime();
        if(left<=0)return true;
        wake.wait(Math.max(1,left/1000000L));
      }
      return false;
    }
  }

  @Override public void close() {
    synchronized(wake){
      closed=true;
      if(waiting!=null)waiting.destroy();
      if(child!=null)child.destroy();
      wake.notifyAll();
    }
    flags.stopWatching();commands.stopWatching();
  }
}
