package dev.smsrelay;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.*;
import java.nio.channels.*;
import java.util.*;

public final class Main {
  static File home;
  static FileChannel lockChannel;
  static FileLock lock;

  public static void main(String[] args) {
    int code = 0;
    boolean startupOwner = false;
    try {
      android.system.Os.umask(0077);
      if (android.os.Process.myUid() != 0) throw new SecurityException("root required");
      String mode = args.length > 0 ? args[0] : "ctl";
      home = new File(args.length > 1 ? args[1] : "/data/adb/smsrelay");
      if (mode.equals("send-worker")) {
        SendWorker.run();
        return;
      }
      if (mode.equals("selftest")) {
        try {
          SelfTest.run(home);
        } catch (Throwable e) {
          e.printStackTrace();
          throw e;
        }
        return;
      }
      if (mode.equals("probe")) {
        Probe.main(Arrays.copyOfRange(args, 2, args.length));
        return;
      }
      if (mode.equals("ctl")) {
        String cmd = args.length > 2 ? args[2] : "status";
        if (cmd.equals("start")) {
          start(home);
          System.out.println(await(home));
        } else if (cmd.equals("restart")) {
          markStopped(home);
          start(home);
          System.out.println(await(home));
        } else if (cmd.equals("await")) System.out.println(await(home));
        else {
          if (cmd.equals("stop")) markStopped(home);
          try {
            System.out.println(Control.request(home, cmd));
          } catch (IOException absent) {
            System.out.println(offline(home, cmd));
          }
          if(cmd.equals("stop"))waitStopped(home);
        }
        return;
      }
      if (mode.equals("web")) {
        String token = Control.boundedLine(System.in,49152);
        String operation="";
        try {
          boolean readOnly=args.length>2&&args[2].equals("read");
          if(readOnly)Control.validateWebRead(token);
          org.json.JSONObject request = WebPanel.decode(token == null ? "" : token);
          operation=request.optString("op");
          if (!readOnly&&"start".equals(request.optString("op"))) start(home);
          if (!readOnly&&"stop".equals(request.optString("op")) && request.optBoolean("confirmed")) markStopped(home);
          String reply;
          try { reply = Control.request(home,(readOnly?"web-read ":"web ")+token); }
          catch (IOException offline) {
            if ("start".equals(request.optString("op"))) {
              reply = await(home);
              if (!reply.startsWith("{")) reply = WebPanel.error("service_offline").toString();
            } else reply = offlineWeb(home, request).toString();
          }
          if ("ERROR control_timeout".equals(reply)) reply = WebPanel.error("control_timeout").toString();
          else if ("ERROR control_closed".equals(reply)) reply = WebPanel.error("service_stopping").toString();
          else if (reply.startsWith("ERROR ")) reply = WebPanel.error("control_failed").toString();
          if ("stop".equals(request.optString("op")) && new org.json.JSONObject(reply).optBoolean("stopping"))
            waitStopped(home);
          System.out.println(reply);
        } catch (Exception bad) {
          // 启停可能已发生；不得把确认超时说成无效请求，诱导用户重复执行。
          System.out.println(WebPanel.error(operation.equals("stop")?"stop_not_confirmed":
              operation.equals("start")?"start_not_confirmed":"bad_request"));
        }
        return;
      }
      if (mode.equals("menu")) {
        Menu.run(home);
        return;
      }
      home.mkdirs();
      android.system.Os.chmod(home.getPath(), 0700);
      File run = new File(home, "run");
      run.mkdirs();
      android.system.Os.chmod(run.getPath(), 0700);
      String lockname = mode.equals("supervise") ? "supervisor.lock" : "daemon.lock";
      lockChannel = new RandomAccessFile(new File(run, lockname), "rw").getChannel();
      lock = lockChannel.tryLock();
      if (lock == null) {
        System.out.println("already_running");
        return;
      }
      // 查询、WebUI 或测试命令失败不能把真实启动原因改写成初始化失败。
      startupOwner = mode.equals("supervise") || mode.equals("daemon");
      if (mode.equals("supervise")) {
        supervise(home);
        return;
      }
      if (!mode.equals("daemon")) throw new IllegalArgumentException("mode");
      if (blocked(home)) return;
      Looper.prepareMainLooper();
      Handler h = new Handler(Looper.myLooper());
      RelayCore core = new RelayCore(home, h);
      Control ctl = new Control(home, h, core);
      // stop 可能发生在上面的构造期间、控制套接字存在之前。此后 stop 已可排入 Looper。
      // 构造器可能已扫描数据；这里只保证不进入发送循环。
      if (blocked(home)) {
        ctl.close();
        core.close();
        return;
      }
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    try {
                      if (core.activeChild() != null) core.activeChild().destroy();
                    } catch (Exception ignored) {
                    }
                  },
                  "smsrelay-exit"));
      Logger.atomic(new File(run, "ready.json"), core.status().toString());
      // 只有本次实例完成初始化，才能清除上一次开机失败的记录。
      new File(run, "last-error.txt").delete();
      Looper.loop();
      ctl.close();
      core.close();
    } catch (Throwable e) {
      code = 78;
      try {
        if (startupOwner && home != null) {
          File run = new File(home, "run");
          run.mkdirs();
          Logger.atomic(
              new File(run, "last-error.txt"),
              "startup_failed:"
                  + e.getClass().getSimpleName()
                  + "; unlock then use restart; no polling fallback");
        }
      } catch (Exception ignored) {
      }
      System.out.println("ERROR " + e.getClass().getSimpleName());
    } finally {
      try {
        if (lock != null) lock.release();
        if (lockChannel != null) lockChannel.close();
      } catch (Exception ignored) {
      }
    }
    System.exit(code);
  }

  static Process process(String mode, File home) throws IOException {
    ProcessBuilder b =
        new ProcessBuilder(
            "/system/bin/app_process",
            "/system/bin",
            "--nice-name=smsrelay-" + mode,
            "dev.smsrelay.Main",
            mode,
            home.getAbsolutePath());
    b.environment().put("CLASSPATH", System.getenv("CLASSPATH"));
    return b.start();
  }

  static void discard(InputStream in) {
    Thread t =
        new Thread(
            () -> {
              try {
                byte[] b = new byte[2048];
                while (in.read(b) != -1) {}
              } catch (IOException ignored) {
              } finally {
                try {
                  in.close();
                } catch (IOException ignored) {
                }
              }
            },
            "smsrelay-pipe");
    t.setDaemon(true);
    t.start();
  }

  static void supervise(File home) throws Exception {
    int failures=0;
    BootGate gate=null;
    try {
      while(!blocked(home)) {
        int result;
        long started=-1;
        try {
          // 构造器失败也计入同一个有限重试预算，不退回常驻轮询。
          if(gate==null)gate=new BootGate(home);
          if(!gate.ready())break;
          if(gate.cancelled())break;
          Process p=gate.spawn(() -> process("daemon",home));
          if(p==null)break;
          discard(p.getInputStream());discard(p.getErrorStream());
          // 子进程等待是阻塞式的，不使用定时存活巡检。
          started=SystemClock.elapsedRealtime();
          result=p.waitFor();gate.child=null;
        } catch(InterruptedException interrupted) {
          Thread.currentThread().interrupt();throw interrupted;
        } catch(Exception failure) {
          supervisorState(home,gate,"startup_failed:"+failure.getClass().getSimpleName());
          result=78;
        }
        if(blocked(home) || (gate!=null&&gate.cancelled()) || result==0)break;
        if(started>=0&&SystemClock.elapsedRealtime()-started>=600000)failures=0;
        long delay=Lifecycle.backoff(++failures);
        if(delay<0) {
          supervisorState(home,gate,"crash_limit_reached:5_attempts");notifyStopped("crash_limit");break;
        }
        supervisorState(home,gate,"retry_wait:"+failures+":exit_"+result);
        if(gate!=null) { if(!gate.pause(delay))break; }
        else Thread.sleep(delay); // 仅构造失败后的有限退避；不用于开机/解锁或存活巡检。
      }
      String terminal=moduleDisabled()?"module_disabled":
          new File(home,"run/user-stopped").exists()?"user_stopped":
          gate!=null&&gate.watcherLost()?"startup_failed:watcher_lost":null;
      if(terminal!=null)Logger.atomic(new File(home,"run/last-error.txt"),terminal);
    } finally {
      if(gate!=null)gate.close();
    }
  }

  private static void supervisorState(File home,BootGate gate,String state) throws Exception {
    if(gate!=null)gate.state(state);
    else Logger.atomic(new File(home,"run/last-error.txt"),state);
  }

  static boolean moduleDisabled() {
    File module=new File(module());
    return !module.isDirectory() || new File(module,"disable").exists()
        || new File(module,"remove").exists();
  }

  static boolean blocked(File dir) {
    return moduleDisabled() || new File(dir,"run/user-stopped").exists();
  }

  static void markStopped(File dir) throws Exception {
    new File(dir,"run").mkdirs();
    try(RandomAccessFile file=new RandomAccessFile(new File(dir,"run/stop.lock"),"rw");
        FileChannel channel=file.getChannel(); FileLock marker=commandLock(channel)) {
      Logger.atomic(new File(dir,"run/user-stopped"),"user_stopped:"+UUID.randomUUID());
    }
  }

  static String stopToken(File dir) throws IOException {
    File stop=new File(dir,"run/user-stopped");
    return stop.isFile()?Config.read(stop):null;
  }

  static boolean clearStop(File dir,String expected) throws Exception {
    try(RandomAccessFile file=new RandomAccessFile(new File(dir,"run/stop.lock"),"rw");
        FileChannel channel=file.getChannel(); FileLock marker=commandLock(channel)) {
      if(!Lifecycle.sameStop(expected,stopToken(dir)))return false;
      File stop=new File(dir,"run/user-stopped");
      if(stop.exists()&&!stop.delete())throw new IOException("clear_stop_failed");
      return true;
    }
  }

  private static void notifyStopped(String reason) {
    File script = new File(module(), "notify-stopped.sh");
    if (!script.isFile()) return;
    try {
      new ProcessBuilder("/system/bin/sh", script.getAbsolutePath(), reason).start().waitFor();
    } catch (IOException ignored) {
      // 告警只是提示；启动错误已留在 run/last-error.txt。
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  static String module() {
    String jar = System.getenv("CLASSPATH");
    return new File(jar).getParent();
  }

  static void start(File home) throws Exception {
    new File(home, "run").mkdirs();
    // 仅人工命令使用有界等待。持锁直到新 supervisor 确认持有自己的锁，串行重复 start。
    try(RandomAccessFile file=new RandomAccessFile(new File(home,"run/start.lock"),"rw");
        FileChannel channel=file.getChannel(); FileLock command=commandLock(channel)) {
      if(moduleDisabled())throw new IllegalStateException("module_disabled");
      String stopped=stopToken(home);
      if(stopped!=null) {
        try { Control.request(home,"stop"); } catch(IOException absent) {}
        stopped=stopToken(home);
        waitStopped(home);
      } else if(lockHeld(home,"supervisor.lock")) return;
      else if(lockHeld(home,"daemon.lock")) {
        // 不把一个没有监督者的旧 daemon 误认为新监督者已成功接管。
        markStopped(home);
        try { Control.request(home,"stop"); } catch(IOException absent) {}
        stopped=stopToken(home);
        waitStopped(home);
      }
      if(moduleDisabled())throw new IllegalStateException("module_disabled");
      // 等待旧实例退出期间到来的更新 stop 属于后来的命令，不能被本次 start 吞掉。
      if(!clearStop(home,stopped))return;
    String line =
        "CLASSPATH='"
            + System.getenv("CLASSPATH")
            + "' nohup /system/bin/app_process /system/bin --nice-name=smsrelay-supervise"
            + " dev.smsrelay.Main supervise '"
            + home.getAbsolutePath()
            + "' >/dev/null 2>&1 </dev/null &";
    Process p = new ProcessBuilder("/system/bin/sh", "-c", line).start();
      if(p.waitFor()!=0)throw new IOException("supervisor_launch_failed");
      long end=SystemClock.elapsedRealtime()+5000;
      while(SystemClock.elapsedRealtime()<end) {
        if(blocked(home))return;
        if(lockHeld(home,"supervisor.lock"))return;
        Thread.sleep(50);
      }
      throw new IOException("supervisor_start_not_confirmed");
    }
  }

  private static FileLock commandLock(FileChannel channel) throws Exception {
    long end=SystemClock.elapsedRealtime()+40000;
    while(SystemClock.elapsedRealtime()<end) {
      FileLock result=channel.tryLock();
      if(result!=null)return result;
      Thread.sleep(100);
    }
    throw new IOException("start_busy");
  }

  static boolean lockHeld(File home,String name) throws IOException {
    if(!new File(home,"run").isDirectory())return false;
    try(RandomAccessFile file=new RandomAccessFile(new File(new File(home,"run"),name),"rw");
        FileChannel channel=file.getChannel()) {
      try(FileLock probe=channel.tryLock()) { return probe==null; }
      catch(OverlappingFileLockException heldHere) { return true; }
    }
  }

  static String await(File home) throws Exception {
    long end = SystemClock.elapsedRealtime() + 20000;
    while (SystemClock.elapsedRealtime() < end) {
      if(blocked(home))return offline(home,"status")+"; start_cancelled";
      try {
        String s = Control.request(home, "status");
        org.json.JSONObject status=new org.json.JSONObject(s);
        if (status.getBoolean("running")&&!status.optBoolean("stopping")&&!blocked(home)) return s;
      } catch (Exception ignored) {
      }
      Thread.sleep(400);
    }
    return offline(home, "status") + "; start_not_confirmed";
  }

  static void waitStopped(File home) throws Exception {
    long end = SystemClock.elapsedRealtime() + 35000;
    while (SystemClock.elapsedRealtime() < end) {
      if(!lockHeld(home,"daemon.lock")&&!lockHeld(home,"supervisor.lock"))return;
      Thread.sleep(100);
    }
    throw new IOException("stop not confirmed");
  }

  // 只在用户读取概览时检查已有守护模块的标志和日志时间，不把旧 PID 文件当成存活证明。
  static org.json.JSONObject externalGuard(File home) throws org.json.JSONException {
    File adb = home.getParentFile();
    File guard = new File(adb, "modules/smsrelay_guard");
    if (!new File(guard, "module.prop").isFile()) return null;
    String state = new File(guard, "remove").exists() ? "removing" :
        new File(guard, "disable").exists() ? "disabled" : "installed";
    return new org.json.JSONObject().put("state", state)
        .put("log_mtime", new File(adb, "smsrelay-guard/guard.log").lastModified());
  }

  // 控制套接字不可用时只做本地诊断。页面不取旧 ready.json 充当实时状态。
  static org.json.JSONObject offlineWeb(File home, org.json.JSONObject request) throws Exception {
    File marker = new File(home, "run/last-error.txt");
    String detail = marker.isFile() ? Config.read(marker) : "";
    String lastReason = "";
    for (String known : new String[]{"startup_wait_timeout", "startup_waiting_for_unlock", "waiting_boot",
        "retry_wait", "user_stopped", "module_disabled", "crash_limit_reached", "startup_initializing", "startup_failed"}) {
      if (detail.startsWith(known)) { lastReason = known; break; }
    }
    boolean supervised=lockHeld(home,"supervisor.lock");
    boolean daemonHeld=lockHeld(home,"daemon.lock");
    String reason=Lifecycle.offlineReason(supervised,daemonHeld,lastReason);
    if(new File(home,"run/user-stopped").exists())reason="user_stopped";
    if(moduleDisabled())reason="module_disabled";
    org.json.JSONObject status = new org.json.JSONObject().put("running", false).put("reason", reason)
        .put("supervised",supervised).put("last_reason",lastReason);
    org.json.JSONObject result = new org.json.JSONObject();
    switch (request.optString("op")) {
      case "dashboard": return result.put("status", status).put("external_guard", externalGuard(home));
      case "status": return status;
      case "stop":
        if(!request.optBoolean("confirmed"))return WebPanel.error("stop_confirmation_required");
        markStopped(home);return result.put("stopping",true);
      case "logs": return result.put("text", Control.tail(home, request.optBoolean("warnings", true)));
      case "export":
        String path = Control.export(home, status.toString());
        return result.put("path", path).put("text", Config.read(new File(path)));
      default: return WebPanel.error("service_offline");
    }
  }

  static String offline(File home, String command) throws Exception {
    if (command.equals("logs")) return Control.tail(home, false);
    if (command.equals("warnings")) return Control.tail(home, true);
    if (command.equals("export")) return Control.export(home, "service_not_running");
    if (command.equals("check") || command.equals("reload")) {
      Config.load(home);
      return "config_valid; service_not_running";
    }
    if (command.equals("maintain")) {
      File f = new File(home, "run/daemon.lock");
      try (RandomAccessFile r = new RandomAccessFile(f, "rw");
          FileChannel c = r.getChannel();
          FileLock l = c.tryLock()) {
        if (l == null) throw new IOException("daemon still owns log");
        try (Logger log = new Logger(home, RelayCore.loadEffective(home))) {
          log.maintain(false);
        }
        return "logs_maintained; queue_untouched";
      }
    }
    File err = new File(home, "run/last-error.txt");
    return "service_not_running" + (err.exists() ? "; " + Config.read(err) : "");
  }
}
