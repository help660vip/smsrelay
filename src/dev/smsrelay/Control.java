package dev.smsrelay;

import android.net.*;
import android.os.Handler;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;
import org.json.JSONTokener;

public final class Control implements Closeable {
  static final String WEB_END = "SMSRELAY_WEB_JSON_END";
  interface Command { String run(String command) throws Exception; }
  private final Handler handler;
  private final Command command;
  private final Object stateLock = new Object();
  private final Set<LocalSocket> clients = new HashSet<>();
  private final Set<FutureTask<String>> pending = new HashSet<>();
  private final File webPath;
  private LocalServerSocket server, webServer;
  private LocalSocket webBinding;
  private StructStat webIdentity;
  private Thread controlThread, webThread;
  private volatile boolean closed;

  static String name(File home) {
    return "smsrelay." + Rules.hash(home.getAbsolutePath()).substring(0, 16);
  }

  public Control(File home, Handler handler, RelayCore core) throws Exception {
    this(home, handler, core::command);
  }

  // Package-private callback constructor supports a synthetic Android socket fixture, not a daemon.
  Control(File home, Handler handler, Command command) throws Exception {
    this.handler = Objects.requireNonNull(handler);
    this.command = Objects.requireNonNull(command);
    File run = new File(home, "run");
    webPath = new File(run, "web.sock");
    try {
      server = new LocalServerSocket(name(home));
      if (!run.isDirectory() && !run.mkdirs()) throw new IOException("run_directory_unavailable");
      StructStat directory = Os.lstat(run.getPath());
      if (!OsConstants.S_ISDIR(directory.st_mode) || directory.st_uid != 0)
        throw new IOException("unsafe_run_directory");
      Os.chmod(run.getPath(), 0700);
      try {
        StructStat previous = Os.lstat(webPath.getPath());
        if (!OsConstants.S_ISSOCK(previous.st_mode) || previous.st_uid != 0)
          throw new IOException("unsafe_web_socket_path");
        // The caller holds the daemon lock: an existing root-owned socket is stale.
        Os.remove(webPath.getPath());
      } catch (ErrnoException missing) {
        if (missing.errno != OsConstants.ENOENT) throw missing;
      }
      webBinding = new LocalSocket();
      webBinding.bind(new LocalSocketAddress(webPath.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
      webIdentity = Os.lstat(webPath.getPath());
      Os.chmod(webPath.getPath(), 0600);
      webServer = new LocalServerSocket(webBinding.getFileDescriptor());
      controlThread = listener(server, false, "smsrelay-control");
      webThread = listener(webServer, true, "smsrelay-web-read");
      controlThread.start();
      webThread.start();
    } catch (Exception | Error failure) {
      try { close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
      throw failure;
    }
  }

  static void validateWebRead(String token) throws Exception {
    JSONObject request = WebPanel.decode(token == null ? "" : token);
    switch (request.optString("op")) {
      case "dashboard": case "status": case "settings": case "history":
      case "detail": case "logs": case "apps": return;
      default: throw new IllegalArgumentException("read_only_operation_required");
    }
  }

  private static String jsonError(String reason) {
    // Only internal constant identifiers are passed here, never exception text or user input.
    return "{\"error\":\"" + reason + "\"}";
  }

  private static String webResult(String result) {
    if ("ERROR control_timeout".equals(result)) return jsonError("control_timeout");
    if ("ERROR control_closed".equals(result)) return jsonError("service_stopping");
    try {
      if (result != null && result.getBytes("UTF-8").length > 1048576)
        return jsonError("response_too_large");
      JSONTokener parser = new JSONTokener(result == null ? "" : result);
      Object value = parser.nextValue();
      if (!(value instanceof JSONObject) || parser.nextClean() != 0)
        return jsonError("control_failed");
      // One complete JSON object on one line; only the filesystem protocol adds a terminator.
      return value.toString();
    } catch (Exception bad) { return jsonError("control_failed"); }
  }

  private String process(String incoming, boolean readOnlySocket) {
    boolean read = incoming.startsWith("web-read ");
    if (readOnlySocket && !read) return jsonError("read_only_operation_required");
    String routed = incoming;
    if (read) {
      String token = incoming.substring(9);
      try { validateWebRead(token); }
      catch (IllegalArgumentException rejected) { return jsonError("read_only_operation_required"); }
      catch (Exception malformed) { return jsonError("bad_request"); }
      routed = "web " + token;
    }
    final String request = routed;
    FutureTask<String> task = new FutureTask<>(() -> {
      try { return command.run(request); }
      catch (Exception error) {
        return "ERROR " + error.getClass().getSimpleName() + "; active configuration preserved";
      }
    });
    boolean posted;
    synchronized (stateLock) {
      posted = !closed && handler.post(task);
      if (posted) pending.add(task); else task.cancel(false);
    }
    String result;
    try { result = posted ? awaitResult(task, 30000) : "ERROR control_closed"; }
    finally {
      if (task.isCancelled()) handler.removeCallbacks(task);
      synchronized (stateLock) { pending.remove(task); }
    }
    return read ? webResult(result) : result;
  }

  private Thread listener(LocalServerSocket endpoint, boolean readOnlySocket, String threadName) {
    Thread thread = new Thread(() -> {
      while (!closed) {
        LocalSocket accepted;
        try { accepted = endpoint.accept(); }
        catch (IOException unavailable) { break; }
        try (LocalSocket socket = accepted) {
          synchronized (stateLock) {
            if (closed) break;
            clients.add(socket);
          }
          socket.setSoTimeout(5000);
          if (socket.getPeerCredentials().getUid() != 0) continue;
          String request = boundedLine(socket.getInputStream(), 49168);
          if (request == null) continue;
          String result = process(request, readOnlySocket);
          byte[] bytes = (result + "\n" + (readOnlySocket ? WEB_END + "\n" : "")).getBytes("UTF-8");
          socket.getOutputStream().write(bytes);
        } catch (Exception ignored) {
          // A disconnected/malformed client must not terminate the daemon or replay its request.
        } finally {
          synchronized (stateLock) { clients.remove(accepted); }
        }
      }
    }, threadName);
    thread.setDaemon(true);
    return thread;
  }

  static String awaitResult(FutureTask<String> task, long millis) {
    try {
      return task.get(millis, TimeUnit.MILLISECONDS);
    } catch (TimeoutException | InterruptedException e) {
      // 取消尚未运行的命令，避免超时返回后又发生配置写入。不打断已经开始的事务。
      task.cancel(false);
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      return "ERROR control_timeout";
    } catch (ExecutionException | CancellationException e) {
      return "ERROR control_failed";
    }
  }

  static String boundedLine(InputStream in, int max) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    int c;
    while ((c = in.read()) != -1 && c != '\n') {
      if (b.size() >= max) throw new IOException("line too long");
      b.write(c);
    }
    return b.size() == 0 ? null : b.toString("UTF-8");
  }

  public static String request(File home, String command) throws Exception {
    try (LocalSocket s = new LocalSocket()) {
      s.connect(new LocalSocketAddress(name(home)));
      s.setSoTimeout(35000);
      s.getOutputStream().write((command + "\n").getBytes("UTF-8"));
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      byte[] x = new byte[4096];
      int n;
      while ((n = s.getInputStream().read(x)) != -1) {
        b.write(x, 0, n);
        if (b.size() > 1048576) throw new IOException("response too large");
      }
      return b.toString("UTF-8").trim();
    }
  }

  static String redact(String s) {
    return s.replaceAll("https?://[^\\s]+", "[URL]")
        .replaceAll("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}", "[EMAIL]")
        .replaceAll("(?<![0-9])\\+?[0-9]{7,}(?![0-9])", "[NUMBER]");
  }

  private static boolean isWarning(String line) {
    int first = line.indexOf('|');
    int second = first < 0 ? -1 : line.indexOf('|', first + 1);
    return second >= 0 && (line.startsWith("WARN|", second + 1) || line.startsWith("ERROR|", second + 1));
  }

  static String tail(File home, boolean warnings) throws IOException {
    File f = new File(home, "logs/service.log");
    if (!f.exists()) return "no service log";
    ArrayDeque<String> lines = new ArrayDeque<>();
    // 从文件尾按块找换行，整行拼好才解码 UTF-8。损坏的超长行整条跳过。
    byte[] block = new byte[8192], line = new byte[32768];
    int start = line.length;
    boolean tooLong = false;
    try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
      long pos = in.length();
      while (pos > 0 && lines.size() < 50) {
        int count = (int)Math.min(pos, block.length);
        pos -= count;
        in.seek(pos);
        in.readFully(block, 0, count);
        for (int i = count - 1; i >= 0 && lines.size() < 50; i--) {
          if (block[i] != '\n') {
            if (start > 0) line[--start] = block[i]; else tooLong = true;
            if (pos > 0 || i > 0) continue;
          }
          int end = line.length;
          if (end > start && line[end - 1] == '\r') end--;
          if (!tooLong && end > start) {
            String s = new String(line, start, end - start, "UTF-8");
            if (!warnings || isWarning(s)) lines.addFirst(s);
          }
          start = line.length;
          tooLong = false;
        }
      }
    }
    StringBuilder b = new StringBuilder();
    for (String s : lines) b.append(redact(s)).append('\n');
    return b.toString();
  }

  static String export(File home, String status) throws Exception {
    File dir = new File(home, "exports");
    dir.mkdirs();
    android.system.Os.chmod(dir.getPath(), 0700);
    File output = new File(dir, "diagnostic-" + System.currentTimeMillis() + ".txt");
    Logger.atomic(
        output,
        "smsrelay diagnostic (no config, SMS body, SIM numbers, device serial)\n"
            + redact(status)
            + "\n"
            + tail(home, false));
    return output.getAbsolutePath();
  }

  @Override
  public void close() throws IOException {
    List<Closeable> resources = new ArrayList<>();
    synchronized (stateLock) {
      if (closed) return;
      closed = true;
      for (FutureTask<String> task : pending) {
        task.cancel(false);
        handler.removeCallbacks(task);
      }
      pending.clear();
      resources.addAll(clients);
      clients.clear();
    }
    resources.add(server);
    resources.add(webServer);
    // The LocalSocket owns the descriptor supplied to LocalServerSocket(fd).
    resources.add(webBinding);
    IOException failure = null;
    // Linux 上仅 close(fd) 不保证打断另一线程正在阻塞的 accept/read；
    // 先 shutdown 才能释放内核对监听端点的引用，否则立即重建会 EADDRINUSE。
    for(Closeable resource:resources) {
      if(resource instanceof LocalSocket) {
        try { ((LocalSocket)resource).shutdownInput(); } catch(IOException ignored) {}
        try { ((LocalSocket)resource).shutdownOutput(); } catch(IOException ignored) {}
      }
    }
    for(LocalServerSocket endpoint:new LocalServerSocket[]{server,webServer}) {
      if(endpoint==null)continue;
      try { Os.shutdown(endpoint.getFileDescriptor(),OsConstants.SHUT_RDWR); }
      catch(ErrnoException ignored) {}
    }
    for (Closeable resource : resources) {
      if (resource == null) continue;
      try { resource.close(); }
      catch (IOException error) {
        if (failure == null) failure = error; else failure.addSuppressed(error);
      }
    }
    if (controlThread != null) controlThread.interrupt();
    if (webThread != null) webThread.interrupt();
    for(Thread listener:new Thread[]{controlThread,webThread}) {
      if(listener==null||listener==Thread.currentThread())continue;
      try {
        listener.join(1500);
        if(listener.isAlive()&&failure==null)failure=new IOException("control_listener_close_incomplete");
      } catch(InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        if(failure==null)failure=new IOException("control_close_interrupted",interrupted);
      }
    }
    if (webIdentity != null) {
      try {
        StructStat current = Os.lstat(webPath.getPath());
        if (current.st_dev == webIdentity.st_dev && current.st_ino == webIdentity.st_ino
            && OsConstants.S_ISSOCK(current.st_mode)) Os.remove(webPath.getPath());
      } catch (ErrnoException error) {
        if (error.errno != OsConstants.ENOENT) {
          IOException wrapped = new IOException("web_socket_cleanup_failed", error);
          if (failure == null) failure = wrapped; else failure.addSuppressed(wrapped);
        }
      }
    }
    if (failure != null) throw failure;
  }
}
