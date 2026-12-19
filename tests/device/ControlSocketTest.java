package dev.smsrelay;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.HandlerThread;
import android.system.Os;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** Android-only synthetic Unix-socket fixture. Never instantiates RelayCore or a transport. */
public final class ControlSocketTest {
  private static int checks;

  private static void check(boolean condition, String label) {
    if (!condition) throw new AssertionError(label);
    checks++;
  }

  private static String token(String operation) throws Exception {
    return Base64.encodeToString(new JSONObject().put("op", operation).toString().getBytes("UTF-8"),
        Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
  }

  private static String nativeRequest(File home, String request) throws Exception {
    try (LocalSocket socket = new LocalSocket()) {
      socket.connect(new LocalSocketAddress(new File(home, "run/web.sock").getPath(),
          LocalSocketAddress.Namespace.FILESYSTEM));
      socket.setSoTimeout(3000);
      socket.getOutputStream().write((request + "\n").getBytes("UTF-8"));
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int count;
      while ((count = socket.getInputStream().read(buffer)) != -1) {
        out.write(buffer, 0, count);
        if (out.size() > 1048576) throw new AssertionError("fixture response too large");
      }
      String result = out.toString("UTF-8");
      String ending = "\n" + Control.WEB_END + "\n";
      check(result.endsWith(ending), "complete native response marker");
      return result.substring(0, result.length() - ending.length());
    }
  }

  private static String child(List<String> arguments, String input, String classpath, long deadline) throws Exception {
    long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    if (remaining <= 0) throw new AssertionError("fixture 32 second work budget exhausted");
    ProcessBuilder builder = new ProcessBuilder(arguments).redirectErrorStream(true);
    if (classpath != null) builder.environment().put("CLASSPATH", classpath);
    // Inherit BOOTCLASSPATH; do not inspect or change any device process environment.
    Process process = builder.start();
    AtomicReference<Exception> failed = new AtomicReference<>();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    Thread reader = new Thread(() -> {
      try {
        byte[] buffer = new byte[4096]; int count;
        while ((count = process.getInputStream().read(buffer)) != -1) {
          bytes.write(buffer, 0, count);
          if (bytes.size() > 1048576) throw new java.io.IOException("fixture child output too large");
        }
      } catch (Exception error) { failed.set(error); }
    }, "smsrelay-fixture-output");
    reader.setDaemon(true);
    reader.start();
    try {
      process.getOutputStream().write(input.getBytes("UTF-8"));
      process.getOutputStream().close();
      // Android的Process.waitFor(timeout)可能以100ms轮询，不能把该量化误差算进原生请求延迟。
      java.util.concurrent.FutureTask<Integer> exit = new java.util.concurrent.FutureTask<>(process::waitFor);
      Thread reaper = new Thread(exit,"smsrelay-fixture-wait");
      reaper.setDaemon(true);reaper.start();
      try { exit.get(Math.min(4000,remaining),TimeUnit.MILLISECONDS); }
      catch(java.util.concurrent.TimeoutException timeout) { throw new AssertionError("fixture child timed out",timeout); }
      reader.join(1000);
      if (reader.isAlive() || failed.get() != null) throw new AssertionError("fixture child output incomplete");
      String result = bytes.toString("UTF-8").trim();
      if (process.exitValue() != 0) throw new AssertionError("fixture child failed: " + result);
      return result;
    } finally {
      process.destroyForcibly();
      process.getInputStream().close();
      process.getOutputStream().close();
      process.getErrorStream().close();
    }
  }

  private static List<String> javaChild(String target, String... arguments) {
    List<String> command = new ArrayList<>(Arrays.asList("/system/bin/app_process", "/system/bin",
        "--nice-name=smsrelay-control-fixture-child", target));
    command.addAll(Arrays.asList(arguments));
    return command;
  }

  private static void benchmark(File home, String oldJar, long deadline) throws Exception {
    String encoded = token("status");
    for (String mode : oldJar == null ? new String[]{"java_read", "native_read"}
        : new String[]{"java_read", "native_read", "old_java_web"}) {
      double[] elapsed = new double[8];
      for (int i = 0; i < elapsed.length; i++) {
        List<String> argv;
        String input, classpath = null;
        if (mode.equals("native_read")) {
          argv = Arrays.asList("/system/bin/toybox", "nc", "-U", "-w", "2", "-W", "3",
              new File(home, "run/web.sock").getPath());
          input = "web-read " + encoded + "\n";
        } else {
          argv = javaChild("dev.smsrelay.Main", "web", home.getPath());
          if (mode.equals("java_read")) argv.add("read"); else classpath = oldJar;
          input = encoded + "\n";
        }
        long start = System.nanoTime();
        String result = child(argv, input, classpath, deadline);
        elapsed[i] = (System.nanoTime() - start) / 1000000.0;
        if (mode.equals("native_read")) {
          String end = "\n" + Control.WEB_END;
          check(result.endsWith(end), "bench native complete marker");
          result = result.substring(0, result.length() - end.length());
        }
        check(new JSONObject(result).optBoolean("synthetic"), "bench uses only synthetic response");
      }
      double[] repeat = Arrays.copyOfRange(elapsed, 1, elapsed.length);
      Arrays.sort(repeat);
      System.out.println("CONTROL_BENCH mode=" + mode + " first_ms=" + elapsed[0]
          + " subsequent_7_median_ms=" + repeat[3] + " samples_ms=" + Arrays.toString(elapsed)
          + " cache=false synthetic=true");
    }
  }

  private static void droppedUid(File home, String mode) throws Exception {
    Os.setgid(2000);
    Os.setuid(2000);
    try (LocalSocket socket = new LocalSocket()) {
      try {
        socket.connect(new LocalSocketAddress(new File(home, "run/web.sock").getPath(),
            LocalSocketAddress.Namespace.FILESYSTEM));
      } catch (java.io.IOException denied) {
        if (!mode.equals("deny-access")) throw new AssertionError("peer test could not connect; DAC/SELinux blocked it", denied);
        System.out.println("CONTROL_UID_DENIED mode=" + mode + " connected=false uid=" + android.os.Process.myUid());
        return;
      }
      if (mode.equals("deny-access")) throw new AssertionError("non-root bypassed filesystem permissions");
      try {
        socket.setSoTimeout(2000);
        socket.getOutputStream().write(("web-read " + token("status") + "\n").getBytes("UTF-8"));
        check(socket.getInputStream().read() == -1, "non-root peer receives no response");
      } catch (java.net.SocketTimeoutException timeout) {
        throw new AssertionError("non-root peer was not promptly closed", timeout);
      } catch (java.io.IOException denied) { checks++; }
    }
    System.out.println("CONTROL_UID_DENIED mode=" + mode + " connected=true uid=" + android.os.Process.myUid());
  }

  private static boolean hasPending(Control control) throws Exception {
    java.lang.reflect.Field lock = Control.class.getDeclaredField("stateLock");
    java.lang.reflect.Field pending = Control.class.getDeclaredField("pending");
    lock.setAccessible(true); pending.setAccessible(true);
    synchronized (lock.get(control)) {
      return !((java.util.Set<?>) pending.get(control)).isEmpty();
    }
  }

  private static void run(String[] args) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(32);
    if (android.os.Process.myUid() != 0) throw new IllegalArgumentException("root fixture required");
    if (args.length < 1 || args.length > 3) throw new IllegalArgumentException("fixture directory [bench [old.jar]|serve]");
    File home = new File(args[0]).getCanonicalFile();
    if (!home.getPath().startsWith("/data/local/tmp/smsrelay-control-fixture-"))
      throw new IllegalArgumentException("dedicated synthetic fixture directory required");
    if (args.length == 2 && (args[1].equals("deny-access") || args[1].equals("deny-peer"))) {
      droppedUid(home, args[1]);
      return;
    }
    if (args.length > 1 && !args[1].equals("bench") && !args[1].equals("serve"))
      throw new IllegalArgumentException("unknown fixture mode");
    if (args.length == 3 && (!args[1].equals("bench") || !new File(args[2]).isFile()))
      throw new IllegalArgumentException("optional old JAR must exist and only accompanies bench");
    if (!home.isDirectory() && !home.mkdirs()) throw new IllegalArgumentException("fixture mkdir failed");
    Os.chmod(home.getPath(), 0700);
    HandlerThread thread = new HandlerThread("smsrelay-fixture-handler");
    thread.start();
    Handler handler = new Handler(thread.getLooper());
    AtomicInteger calls = new AtomicInteger();
    CountDownLatch release = new CountDownLatch(1);
    Control control = null;
    try {
      control = new Control(home, handler, request -> {
        calls.incrementAndGet();
        check(Thread.currentThread() == thread, "request runs on handler thread");
        if (request.equals("fixture-error")) throw new IllegalStateException("synthetic");
        if (request.startsWith("web ")) {
          JSONObject decoded = WebPanel.decode(request.substring(4));
          if (decoded.optString("op").equals("detail")) return "ERROR control_timeout";
          if (decoded.optString("op").equals("logs")) return "{\"partial\":true}trailing";
          return new JSONObject().put("synthetic", true).put("op", decoded.optString("op")).toString();
        }
        return new JSONObject().put("synthetic", true).toString();
      });
      if (args.length > 1 && args[1].equals("serve")) {
        System.out.println("CONTROL_FIXTURE_READY " + home + "; synthetic only; expires in 30 seconds");
        System.out.flush();
        release.await(30, TimeUnit.SECONDS);
        return;
      }
      check((Os.stat(new File(home, "run").getPath()).st_mode & 0777) == 0700, "run mode 0700");
      check((Os.stat(new File(home, "run/web.sock").getPath()).st_mode & 0777) == 0600, "socket mode 0600");
      check(new JSONObject(Control.request(home, "fixture-ping")).getBoolean("synthetic"), "abstract unchanged");
      for (String op : new String[]{"dashboard", "status", "settings", "history", "apps"}) {
        String encoded = token(op);
        String nativeReply = nativeRequest(home, "web-read " + encoded);
        check(new JSONObject(nativeReply).getString("op").equals(op), "native allowed " + op);
        String abstractReply = Control.request(home, "web-read " + encoded);
        check(!abstractReply.contains(Control.WEB_END) && nativeReply.equals(abstractReply), "abstract JSON " + op);
      }
      check(new JSONObject(nativeRequest(home, "web-read " + token("detail")))
          .getString("error").equals("control_timeout"), "timeout becomes complete JSON, not fallback text");
      check(new JSONObject(nativeRequest(home, "web-read " + token("logs")))
          .getString("error").equals("control_failed"), "invalid callback JSON is not passed through");
      int before = calls.get();
      for (String op : new String[]{"save", "start", "stop", "retry", "test", "preview", "listeners", "share", "export", "unknown"}) {
        check(new JSONObject(nativeRequest(home, "web-read " + token(op))).has("error"), "native rejects " + op);
        check(new JSONObject(Control.request(home, "web-read " + token(op))).has("error"), "abstract rejects " + op);
      }
      check(new JSONObject(nativeRequest(home, "stop")).has("error"), "native rejects unrestricted command");
      check(new JSONObject(nativeRequest(home, "web-read invalid!")).has("error"), "native rejects malformed token");
      check(calls.get() == before, "rejected requests never reach callback");
      String denied = child(javaChild("dev.smsrelay.ControlSocketTest", home.getPath(), "deny-access"),
          "", null, deadline);
      check(denied.contains("CONTROL_UID_DENIED"), "non-root filesystem access denied");
      // Only this synthetic fixture is opened briefly to distinguish peer UID checks from DAC.
      File run = new File(home, "run"), path = new File(run, "web.sock");
      try {
        Os.chmod(home.getPath(), 0755); Os.chmod(run.getPath(), 0755); Os.chmod(path.getPath(), 0666);
        denied = child(javaChild("dev.smsrelay.ControlSocketTest", home.getPath(), "deny-peer"),
            "", null, deadline);
        check(denied.contains("CONTROL_UID_DENIED"), "non-root peer credentials rejected");
      } finally {
        Os.chmod(path.getPath(), 0600); Os.chmod(run.getPath(), 0700); Os.chmod(home.getPath(), 0700);
      }
      check(calls.get() == before, "UID-denied clients never reach callback");
      if (args.length > 1 && args[1].equals("bench")) benchmark(home, args.length == 3 ? args[2] : null, deadline);
      CountDownLatch blocked = new CountDownLatch(1);
      handler.post(() -> {
        blocked.countDown();
        try { release.await(5, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
      });
      check(blocked.await(5, TimeUnit.SECONDS), "handler deliberately blocked");
      int beforeClose = calls.get();
      try (LocalSocket idle = new LocalSocket()) {
        idle.connect(new LocalSocketAddress(new File(home, "run/web.sock").getPath(),
            LocalSocketAddress.Namespace.FILESYSTEM));
        idle.setSoTimeout(3000);
        idle.getOutputStream().write(("web-read " + token("status") + "\n").getBytes("UTF-8"));
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!hasPending(control) && System.nanoTime() < until) Thread.sleep(10);
        check(hasPending(control), "read task queued behind blocked handler");
        control.close();
        try {
          // Cancellation may win the write race and emit a JSON error before close; either is safe.
          int drainedBytes = 0;
          while (idle.getInputStream().read() != -1)
            if (++drainedBytes > 1048576) throw new AssertionError("unexpected close response size");
          check(true, "queued client reaches EOF");
        } catch (java.net.SocketTimeoutException timeout) {
          throw new AssertionError("queued client remained open after close", timeout);
        }
        catch (java.io.IOException expectedClosed) { checks++; }
      }
      release.countDown();
      CountDownLatch drained = new CountDownLatch(1);
      handler.post(drained::countDown);
      check(drained.await(3, TimeUnit.SECONDS) && calls.get() == beforeClose,
          "close cancels queued future without executing it later");
      check(!new File(home, "run/web.sock").exists(), "filesystem socket removed on close");
      try (LocalServerSocket rebound = new LocalServerSocket(Control.name(home))) {
        check(true, "abstract name released on close");
      }
      File badHome = new File(home, "constructor-failure");
      File badRun = new File(badHome, "run");
      check(badRun.mkdirs(), "failure fixture mkdir");
      File regular = new File(badRun, "web.sock");
      try (FileOutputStream out = new FileOutputStream(regular)) { out.write(7); }
      try {
        Control unexpected = new Control(badHome, handler, request -> "{}");
        unexpected.close();
        throw new AssertionError("regular socket path accepted");
      } catch (java.io.IOException expected) { check(regular.isFile(), "constructor preserves unrelated file"); }
      try (LocalServerSocket rebound = new LocalServerSocket(Control.name(badHome))) {
        check(true, "constructor failure releases abstract socket");
      }
      System.out.println("CONTROL_SOCKET_OK checks=" + checks + " no_sms=true no_network=true");
    } finally {
      release.countDown();
      if (control != null) control.close();
      thread.quitSafely();
      thread.join(5000);
      if (thread.isAlive()) throw new AssertionError("fixture handler did not stop");
    }
  }

  public static void main(String[] args) {
    int code = 0;
    try { run(args); }
    catch (Throwable failure) { failure.printStackTrace(); code = 1; }
    // app_process may have Binder/native helper threads unrelated to the fixture handler.
    System.exit(code);
  }
}
