package dev.smsrelay;

import android.database.*;
import android.os.*;
import java.io.*;
import java.util.*;
import org.json.*;

/** 使用隔离数据验证采集和队列逻辑，无需读取真实短信或连接网络。 */
public final class SelfTest {
  static int checks;

  static void check(boolean condition, String name) {
    checks++;
    if (!condition) throw new AssertionError(name);
    System.out.println("PASS " + name);
  }

  static long count(StateDb db, String sql) {
    return android.database.DatabaseUtils.longForQuery(db.db, sql, null);
  }

  static StateDb.Sms sms(long id, String body) {
    StateDb.Sms s = new StateDb.Sms();
    s.providerId = id;
    s.date = System.currentTimeMillis();
    s.sub = 1;
    s.slot = 1;
    s.address = "SMSRELAY_TEST";
    s.body = body;
    return s;
  }

  static final class Fake implements SmsSource.Input {
    final List<StateDb.Sms> rows = new ArrayList<>();
    long n;
    ContentObserver observer;
    Runnable afterTop;

    public Cursor query(String[] cols, String where, String[] args, String sort) {
      n++;
      List<StateDb.Sms> chosen = new ArrayList<>();
      for (StateDb.Sms s : rows) {
        boolean include = true;
        if (where != null) {
          if (where.startsWith("date")) include = s.date >= Long.parseLong(args[0]);
          else
            include = s.providerId > Long.parseLong(args[0]) || s.date >= Long.parseLong(args[1]);
        }
        if (include) chosen.add(s);
      }
      if (sort != null && sort.startsWith("date DESC"))
        Collections.sort(chosen, (a, b) -> a.date == b.date
            ? Long.compare(b.providerId,a.providerId) : Long.compare(b.date, a.date));
      else
        Collections.sort(
            chosen,
            (a, b) ->
                sort != null && sort.contains("DESC")
                    ? Long.compare(b.providerId, a.providerId)
                    : Long.compare(a.providerId, b.providerId));
      if (sort != null
          && sort.contains("LIMIT 1")
          && !sort.contains("LIMIT 512")
          && chosen.size() > 1) chosen = new ArrayList<>(chosen.subList(0, 1));
      if (sort != null && sort.contains("LIMIT 512") && chosen.size() > 512)
        chosen = new ArrayList<>(chosen.subList(0,512));
      MatrixCursor c = new MatrixCursor(cols);
      for (StateDb.Sms s : chosen) {
        Object[] values = new Object[cols.length];
        for (int i = 0; i < cols.length; i++)
          switch (cols[i]) {
            case "_id":
              values[i] = s.providerId;
              break;
            case "date":
              values[i] = s.date;
              break;
            case "sub_id":
              values[i] = s.sub;
              break;
            case "address":
              values[i] = s.address;
              break;
            case "body":
              values[i] = s.body;
              break;
          }
        c.addRow(values);
      }
      if (afterTop != null && sort != null && sort.equals("_id DESC LIMIT 1")) {
        Runnable arrived = afterTop;
        afterTop = null;
        arrived.run();
      }
      return c;
    }

    public void observe(ContentObserver o) {
      observer = o;
    }

    public void death(Runnable r) {}

    public void close() {}

    public String branch() {
      return "fake";
    }

    public long queries() {
      return n;
    }
  }

  static final class FakeClock implements Logger.Clock {
    long wall = 1795017600000L, mono = 1;

    public long wall() {
      return wall;
    }

    public long mono() {
      return mono;
    }

    void step(long w, long m) {
      wall += w;
      mono += m;
    }
  }

  public static void run(File home) throws Exception {
    if (!home.getAbsolutePath().contains("smsrelay-test-"))
      throw new SecurityException("isolated test directory required");
    home.mkdirs();
    Config cfg = Config.load(home);
    Looper.prepareMainLooper();
    Handler h = new Handler(Looper.myLooper());
    String text = "中文\n引号\"\\body= & 😀";
    List<String> parts = Rules.split(String.join("", Collections.nCopies(500, text)), 1900);
    StringBuilder joined = new StringBuilder();
    for (String p : parts) {
      check(p.getBytes("UTF-8").length <= 1900, "UTF8 segment bounded");
      joined.append(p);
    }
    check(
        joined.toString().equals(String.join("", Collections.nCopies(500, text))),
        "Unicode complete and ordered");
    check(
        Rules.delay(1, new int[] {30, 120, 600}) == 30000
            && Rules.delay(4, new int[] {30, 120, 600}) == -1,
        "finite retry schedule");
    try (Logger log = new Logger(home, cfg);
        StateDb db = new StateDb(home)) {
      Fake fake = new Fake();
      SmsSource source = new SmsSource(h, db, null, log, cfg, () -> {}, fake);
      check(
          db.get("initialized", "false").equals("true") && db.value("max_id") == 0,
          "empty inbox initialization independent of zero");
      fake.rows.add(sms(100, text));
      source.scan();
      long tasks = count(db, "SELECT COUNT(*) FROM tasks");
      check(tasks >= 2, "first SMS after empty inbox enqueued to both channels");
      source.scan();
      source.scan();
      check(
          count(db, "SELECT COUNT(*) FROM tasks") == tasks, "duplicate notifications deduplicated");
      StateDb.Sms low = sms(2, "SMSRELAY_TEST low ID");
      fake.rows.add(low);
      source.scan();
      check(count(db, "SELECT COUNT(*) FROM tasks") > tasks, "lower ID caught by overlap");
      StateDb.Task t = db.due(System.currentTimeMillis());
      db.sending(t);
      db.result(t, true, false, "mock accepted", cfg, System.currentTimeMillis());
      long succeeded = count(db, "SELECT COUNT(*) FROM tasks WHERE state='SUCCEEDED'");
      StateDb.Task failed = db.due(System.currentTimeMillis());
      db.sending(failed);
      db.result(failed, false, true, "mock auth", cfg, System.currentTimeMillis());
      db.retry();
      check(
          count(db, "SELECT COUNT(*) FROM tasks WHERE state='SUCCEEDED'") == succeeded,
          "manual retry preserves successful targets");
      StateDb.Task sending = db.due(System.currentTimeMillis());
      db.sending(sending);
      source.close();
    }
    try (StateDb recovered = new StateDb(home)) {
      check(
          count(recovered, "SELECT COUNT(*) FROM tasks WHERE state='SENDING'") == 0,
          "interrupted SENDING recovered");
      check(recovered.pending() > 0, "restart preserves pending queue");
      recovered.cleanup(cfg);
      check(
          count(recovered, "SELECT COUNT(*) FROM messages WHERE body IS NOT NULL") > 0,
          "pending message body preserved");
    }
    File history = new File(home, "history");
    history.mkdirs();
    try (Logger log = new Logger(history, cfg);
        StateDb db = new StateDb(history)) {
      Fake fake = new Fake();
      fake.rows.add(sms(1000, "history"));
      SmsSource source = new SmsSource(h, db, null, log, cfg, () -> {}, fake);
      source.scan();
      check(db.pending() == 0, "existing history skipped");
      fake.rows.add(sms(1001, "new"));
      fake.rows.add(sms(1002, "batch"));
      source.scan();
      check(db.pending() >= 4, "batch arrivals queued");
      long pending = db.pending();
      StateDb.Sms stale = sms(1003, "SMSRELAY_TEST restored history");
      stale.date -= (cfg.retention.getInt("dedup_days") + 2L) * 86400000L;
      fake.rows.add(stale);
      db.cleanup(cfg);
      source.scan();
      check(db.pending() == pending, "old inbox row outside dedup window cannot be queued");
      long mixed = count(db, "SELECT id FROM messages WHERE provider_id=1001");
      db.db.execSQL("UPDATE tasks SET state=CASE WHEN channel='smtp' THEN 'FAILED' ELSE 'SUCCEEDED' END WHERE message=?",
          new Object[]{mixed});
      check(db.history.list("sms","FAILED",Long.MAX_VALUE,0,"wecom","").length()==0,
          "channel and state must match the same task");
      check(db.history.list("sms","FAILED",Long.MAX_VALUE,0,"smtp","").length()==1,
          "failed SMTP task remains visible");
      source.close();
    }
    try {
      new Config("{invalid");
      throw new AssertionError("invalid config accepted");
    } catch (JSONException expected) {
      check(true, "invalid JSON rejected without applying");
    }
    File stopped = new File(home, "offline-panel");
    new File(stopped,"run").mkdirs();
    new File(stopped,"logs").mkdirs();
    Logger.atomic(new File(stopped,"run/last-error.txt"),"startup_wait_timeout; unlock then use start");
    Logger.atomic(new File(stopped,"logs/service.log"),"0|date|INFO|started\n0|date|WARN|test_warning\n");
    JSONObject offline = Main.offlineWeb(stopped,new JSONObject().put("op","dashboard")).getJSONObject("status");
    check(!offline.getBoolean("running") && offline.getString("reason").equals("stopped")
        && offline.getString("last_reason").equals("startup_wait_timeout"),
        "offline dashboard separates stale error from current stopped state");
    File metricsHome=new File(home,"sql-metrics");metricsHome.mkdirs();
    try(StateDb measured=new StateDb(metricsHome)) {
      long before=measured.readQueries();
      measured.history.list("sms","",Long.MAX_VALUE,0,"","");
      check(measured.readQueries()==before+1,"SQLite read metrics include history and do not query on observation");
    }
    File atomicHome=new File(home,"sending-atomic");atomicHome.mkdirs();
    try(StateDb atomic=new StateDb(atomicHome)) {
      atomic.begin();
      try { atomic.add(sms(1,"SMSRELAY_TEST transaction failure"),cfg,false);atomic.commit(); }
      finally { atomic.end(); }
      StateDb.Task task=atomic.due(System.currentTimeMillis()+1000,atomic.allowed(cfg));
      if(task==null)throw new AssertionError("missing synthetic task");
      atomic.db.execSQL("CREATE TEMP TRIGGER synthetic_step_failure BEFORE INSERT ON relay_steps"
          +" WHEN NEW.state='sending' BEGIN SELECT RAISE(ABORT,'synthetic history failure'); END");
      boolean rejected=false;
      try { atomic.sending(task); } catch(android.database.sqlite.SQLiteException expected) { rejected=true; }
      check(rejected,"synthetic history write failure is observable");
      check(task.attempt==0&&count(atomic,"SELECT COUNT(*) FROM tasks WHERE id="+task.id
          +" AND state='PENDING' AND attempt=0")==1
          &&count(atomic,"SELECT COUNT(*) FROM relay_steps WHERE state='sending'")==0,
          "sending failure rolls back task state, attempt and timeline together");
      atomic.db.execSQL("DROP TRIGGER synthetic_step_failure");
      atomic.sending(task);
      check(task.attempt==1&&count(atomic,"SELECT COUNT(*) FROM tasks WHERE id="+task.id
          +" AND state='SENDING' AND attempt=1")==1
          &&count(atomic,"SELECT COUNT(*) FROM relay_steps WHERE state='sending'")==1,
           "sending state and timeline commit together after failure is removed");
     }
    File mailHome=new File(home,"automatic-mail");mailHome.mkdirs();
    try(StateDb mailDb=new StateDb(mailHome)) {
      StateDb.Sms sms=sms(901,"SMSRELAY_TEST 虚构验证码482913\n<原文>&");
      sms.number="TEST_SIM_NUMBER";sms.carrier="TEST_CARRIER";sms.slot=2;
      mailDb.add(sms,cfg,false);
      StateDb.Task task=mailDb.due(System.currentTimeMillis()+1000,"t.channel='smtp'");
      JSONObject meta=mailDb.smsMailMetadata(task);
      check(meta!=null&&meta.getString("body").equals(sms.body)&&meta.getInt("slot")==2
          &&meta.getString("receiver").equals(sms.number)&&meta.getString("carrier").equals(sms.carrier),
          "automatic SMTP metadata comes from Provider SMS and retains receiving SIM");
      String payload=task.payload,settings=task.settings;
      JSONObject job=new JSONObject().put("message_id","synthetic-auto-mail").put("kind",task.kind)
          .put("payload",payload).put("relay_marker",mailDb.marker).put("sms_meta",meta);
      javax.mail.internet.MimeMessage mail=SendWorker.prepareSmtp(new Config(task.settings),job);
      ByteArrayOutputStream wire=new ByteArrayOutputStream();mail.writeTo(wire);
      javax.mail.internet.MimeMessage parsed=new javax.mail.internet.MimeMessage(mail.getSession(),
          new ByteArrayInputStream(wire.toByteArray()));
      javax.mail.internet.MimeMultipart autoMailParts=(javax.mail.internet.MimeMultipart)parsed.getContent();
      check(parsed.isMimeType("multipart/alternative")&&autoMailParts.getCount()==2
          &&autoMailParts.getBodyPart(1).isMimeType("text/html"),"real SMTP constructor serializes HTML alternative on Android");
      check(autoMailParts.getBodyPart(0).getContent().toString().replace("\r\n","\n").equals(payload)
          &&task.payload.equals(payload)&&task.settings.equals(settings),"automatic HTML preserves exact plain payload and task snapshot");
      check(mailDb.smsMailMetadata(mailDb.due(System.currentTimeMillis()+1000,"t.channel='wecom'"))==null,
          "automatic mail metadata never changes WeCom tasks");
      mailDb.db.execSQL("UPDATE relay_events SET receiver='not-json'");
      check(mailDb.smsMailMetadata(task)==null,"invalid old receiver metadata falls back without losing payload");
      mailDb.db.execSQL("DELETE FROM relay_events");job.remove("sms_meta");
      check(mailDb.smsMailMetadata(task)==null&&SendWorker.prepareSmtp(new Config(task.settings),job)
          .isMimeType("multipart/alternative"),"old SMS tasks without retained history still get safe HTML and plain alternatives");
    }
    String warnings = Main.offlineWeb(stopped,new JSONObject().put("op","logs")).getString("text");
    check(warnings.contains("test_warning") && !warnings.contains("started"), "offline log filtering");
    check(Main.offlineWeb(stopped,new JSONObject().put("op","export")).getString("text").contains("startup_wait_timeout"),
        "offline diagnostic includes boot reason");
    File guardRoot = new File(home, "guard-layout");
    File module = new File(guardRoot, "modules/smsrelay_guard");
    File relayData = new File(guardRoot, "smsrelay");
    check(Main.externalGuard(relayData)==null, "missing companion guard is omitted");
    if (!module.mkdirs()) throw new IOException("could not create synthetic guard layout");
    Logger.atomic(new File(module,"module.prop"),"id=smsrelay_guard");
    JSONObject guard = Main.externalGuard(relayData);
    check(guard.getString("state").equals("installed") && guard.getLong("log_mtime")==0,
        "installed guard without a log does not imply running");
    new File(module, "disable").createNewFile();
    check(Main.externalGuard(relayData).getString("state").equals("disabled"), "guard disable marker");
    new File(module, "remove").createNewFile();
    File guardLog = new File(guardRoot, "smsrelay-guard/guard.log");
    guardLog.getParentFile().mkdirs();
    Logger.atomic(guardLog,"synthetic");
    guard = Main.externalGuard(relayData);
    check(guard.getString("state").equals("removing") && guard.getLong("log_mtime")==guardLog.lastModified(),
        "guard removal takes precedence and file time is preserved");
    File logs = new File(home, "log-test");
    logs.mkdirs();
    JSONObject raw = new JSONObject(cfg.raw.toString());
    raw.getJSONObject("logging").put("max_bytes", 65536).put("trim_bytes", 32768);
    Config small = new Config(raw.toString());
    FakeClock clock = new FakeClock();
    try (Logger log = new Logger(logs, small, clock)) {
      log.log("INFO", "initial marker");
      clock.step(30L * 86400000, 1000);
      log.log("INFO", "clock jumped");
      check(
          Config.read(new File(logs, "logs/service.log")).contains("initial marker"),
          "clock jump defers age deletion");
      for (int i = 0; i < 1500; i++)
        log.log("INFO", "size " + i + String.join("", Collections.nCopies(160, "x")));
      check(
          new File(logs, "logs/service.log").length() < 65536,
          "log capacity bounded with complete records");
      log.maintain(false);
    }
    File tmp = new File(logs, "logs/service.log.tmp");
    try (FileOutputStream w = new FileOutputStream(tmp)) {
      w.write("incomplete".getBytes("UTF-8"));
    }
    try (Logger log = new Logger(logs, small, clock)) {
      check(
          !tmp.exists() && new File(logs, "logs/service.log").length() > 0,
          "interrupted trim preserves old log");
    }
    long now = clock.wall;
    check(
        Rules.cutoff(now, "Asia/Shanghai", 7) < now - 5L * 86400000
            && Rules.cutoff(now, "Asia/Shanghai", 7) > now - 7L * 86400000,
        "seven natural day boundary");
    check(
        Menu.isPress("EV_KEY KEY_VOLUMEDOWN DOWN")
            && !Menu.isPress("EV_KEY KEY_VOLUMEDOWN UP")
            && !Menu.isPress("EV_KEY KEY_VOLUMEUP UP"),
        "menu ignores releases");
    File calendarHome = new File(home, "calendar");
    new File(calendarHome, "logs").mkdirs();
    FakeClock calendarClock = new FakeClock();
    long edge = Rules.cutoff(calendarClock.wall, "Asia/Shanghai", 7);
    Logger.atomic(
        new File(calendarHome, "logs/service.log"),
        (edge - 1)
            + "|date|INFO|expired\n"
            + edge
            + "|date|INFO|boundary\n"
            + calendarClock.wall
            + "|date|INFO|today\n");
    try (Logger log = new Logger(calendarHome, cfg, calendarClock)) {
      String records = Config.read(new File(calendarHome, "logs/service.log"));
      check(
          !records.contains("expired") && records.contains("boundary"),
          "age pruning uses record timestamps");
      calendarClock.step(86400000, 86400000);
      log.log("INFO", "next day");
      check(
          !Config.read(new File(calendarHome, "logs/service.log")).contains("boundary"),
          "first real log on new day advances boundary");
    }
    try (Logger log = new Logger(calendarHome, cfg, calendarClock)) {
      check(
          Config.read(new File(calendarHome, "logs/service.log")).contains("today"),
          "restart does not restart retention age");
    }
    File forwardHome = new File(home, "clock-restart");
    forwardHome.mkdirs();
    FakeClock forward = new FakeClock();
    try (Logger log = new Logger(forwardHome, cfg, forward)) {
      log.log("INFO", "pre jump retained");
    }
    forward.step(30L * 86400000, 1000);
    try (Logger log = new Logger(forwardHome, cfg, forward)) {
      check(
          Config.read(new File(forwardHome, "logs/service.log")).contains("pre jump retained"),
          "same-boot time jump across restart defers age pruning");
    }
    File corruptHome = new File(home, "corrupt");
    corruptHome.mkdirs();
    File corrupt = new File(corruptHome, "state.db");
    byte[] damage = new byte[4096];
    Arrays.fill(damage, (byte) 0x55);
    try (FileOutputStream out = new FileOutputStream(corrupt)) {
      out.write(damage);
    }
    try {
      new StateDb(corruptHome);
      throw new AssertionError("corrupt db accepted");
    } catch (android.database.sqlite.SQLiteException expected) {
      check(corrupt.exists() && corrupt.length() == 4096, "corrupt state database preserved");
    }
    File capacityHome = new File(home, "capacity");
    capacityHome.mkdirs();
    JSONObject cappedRaw = new JSONObject(cfg.raw.toString());
    cappedRaw.getJSONObject("retention").put("max_messages", 1000);
    Config capped = new Config(cappedRaw.toString());
    try (Logger log = new Logger(capacityHome, capped);
        StateDb db = new StateDb(capacityHome)) {
      Fake fake = new Fake();
      SmsSource source = new SmsSource(h, db, null, log, capped, () -> {}, fake);
      db.begin();
      try {
        for (int i = 0; i < 1000; i++) db.add(sms(i, "capacity " + i), capped, true);
        db.commit();
      } finally {
        db.end();
      }
      fake.rows.add(sms(5000, "new after capacity"));
      try {
        source.scan();
        throw new AssertionError("capacity exceeded");
      } catch (IOException expected) {
        check(
            db.value("max_id") == 0 && count(db, "SELECT COUNT(*) FROM messages") == 1000,
            "failed capture transaction never advances cursor");
      }
      db.db.execSQL("UPDATE messages SET created=?",new Object[]{System.currentTimeMillis()
          -(capped.retention.getInt("dedup_days")+1L)*86400000L});
      source.scan();
      check(db.value("max_id")==5000 && count(db,"SELECT COUNT(*) FROM messages")==1,
          "capture event reclaims expired baseline capacity without a timer or a send callback");
      source.close();
    }
    queueRegressions(home,cfg,h);
    routingAndHistory(home,cfg);
    System.out.println(
        "SELFTEST_OK checks=" + checks + " no_network=true no_system_SMS_mutation=true");
  }

  private static void queueRegressions(File home, Config original, Handler handler) throws Exception {
    JSONObject raw = new JSONObject(original.raw.toString());
    raw.getJSONObject("retention").put("dedup_days",30).put("max_messages",1000);
    raw.getJSONObject("wecom").put("enabled",true)
        .put("webhook","https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=SYNTHETIC");
    raw.getJSONObject("smtp").put("enabled",true).put("host","smtp.example.invalid")
        .put("port",465).put("tls","implicit").put("username","synthetic")
        .put("password","synthetic").put("from","sender@example.invalid")
        .put("to",new JSONArray().put("recipient@example.invalid"));
    for (String key : new String[]{"sim_slots","numbers","keywords"})
      raw.getJSONObject("filters").put(key,new JSONArray());
    JSONObject routing = Routing.defaults(original);
    routing.getJSONObject("sms").put("enabled",true).put("wecom",true).put("smtp",true);
    routing.getJSONObject("call").put("enabled",true).put("wecom",false).put("smtp",true);
    raw.put("routing",routing);
    Config cfg = new Config(raw.toString());
    File baseline = new File(home,"queue-baseline");
    baseline.mkdirs();
    Fake fake = new Fake();
    long oldDate=System.currentTimeMillis()-3L*86400000L;
    for(int i=1;i<=600;i++) {
      StateDb.Sms s=sms(i,"synthetic history "+i); s.date=oldDate; fake.rows.add(s);
    }
    fake.afterTop=() -> {
      StateDb.Sms delayed=sms(601,"synthetic delayed arrival");
      delayed.date=oldDate;
      fake.rows.add(delayed);
    };
    try(Logger log=new Logger(baseline,cfg); StateDb db=new StateDb(baseline)) {
      SmsSource source=new SmsSource(handler,db,null,log,cfg,() -> {},fake);
      check(count(db,"SELECT COUNT(*) FROM messages")==601 && db.pending()==2,
          "first baseline covers over 512 old rows but keeps a delayed new arrival after snapshot");
      for(StateDb.Sms s:fake.rows) s.providerId+=1000;
      source.scan();
      check(db.pending()==2,"restoring and renumbering baseline history does not create old sends");
      source.close();
      StateDb.Sms delayed=sms(9999,"synthetic arrival after restart");
      delayed.date=oldDate; fake.rows.add(delayed);
      source=new SmsSource(handler,db,null,log,cfg,() -> {},fake);
      check(db.pending()==4,"restarting never treats a new backdated provider row as initial history");
      source.close();
    }

    File firstCapacity=new File(home,"queue-first-capacity");
    firstCapacity.mkdirs();
    try(Logger log=new Logger(firstCapacity,cfg); StateDb db=new StateDb(firstCapacity)) {
      Fake full=new Fake();
      for(int i=1;i<=1001;i++) {
        StateDb.Sms s=sms(i,"synthetic first baseline "+i); s.date=oldDate; full.rows.add(s);
      }
      try {
        new SmsSource(handler,db,null,log,cfg,() -> {},full);
        throw new AssertionError("oversized initial baseline accepted");
      } catch(IOException expected) {
        check(db.value("max_id")==0 && !db.get("initialized","false").equals("true")
            && count(db,"SELECT COUNT(*) FROM messages")==0,
            "initial baseline capacity failure rolls back fingerprints and initialization watermark");
      }
    }

    File retries=new File(home,"queue-retries");
    retries.mkdirs();
    try(StateDb db=new StateDb(retries)) {
      StateDb.Sms sms=sms(1,String.join("",Collections.nCopies(2600,"x")));
      db.begin();
      try { db.add(sms,cfg,false); db.commit(); } finally { db.end(); }
      long now=System.currentTimeMillis();
      StateDb.Task first=db.due(now,"t.channel='wecom'");
      StateDb.Task mail=db.due(now,"t.channel='smtp'");
      db.sending(mail); db.result(mail,true,false,"synthetic_accepted",cfg,now);
      db.sending(first); db.result(first,false,true,"synthetic_failure",cfg,now);
      long later=count(db,"SELECT id FROM tasks WHERE channel='wecom' AND part=2");
      check(db.retryOne(later,cfg) && db.due(now,"t.channel='wecom'").id==first.id,
          "retrying a blocked segment restores its first failed predecessor");
      check(count(db,"SELECT COUNT(*) FROM tasks WHERE state='SUCCEEDED'")==1,
          "retrying segments never replays a successful other channel");

      db.begin();
      try {
        db.add(sms(2,"synthetic second message"),cfg,false);
        db.addEvent(new Routing.Event("call","expired-retry","synthetic caller","synthetic call",
            "","","",now-600001,1,false),cfg,true,"queued");
        db.commit();
      } finally { db.end(); }
      Map<Long,String> metadata=new HashMap<>();
      try(Cursor c=db.db.rawQuery("SELECT id,settings FROM tasks WHERE state!='SUCCEEDED'",null)) {
        while(c.moveToNext()) metadata.put(c.getLong(0),new JSONObject(c.getString(1))
            .put("task_metadata","synthetic-"+c.getLong(0)).toString());
      }
      for(Map.Entry<Long,String> entry:metadata.entrySet())
        db.db.execSQL("UPDATE tasks SET state='FAILED',settings=? WHERE id=?",
            new Object[]{entry.getValue(),entry.getKey()});
      JSONObject paused=new JSONObject(cfg.raw.toString());
      paused.getJSONObject("routing").getJSONObject("sms").put("enabled",false);
      db.retry(new Config(paused.toString()));
      check(db.pending()==0,"bulk retry respects disabled features and call expiry");

      JSONObject changed=new JSONObject(cfg.raw.toString());
      changed.getJSONObject("smtp").put("password","synthetic-new")
          .put("to",new JSONArray().put("recipient@example.invalid").put("other@example.invalid"));
      Config refreshed=new Config(changed.toString());
      db.retry(refreshed);
      check(db.pending()>0 && refreshed.smtp.getJSONArray("to").length()==2,
          "bulk retry restores eligible tasks without changing the shared recipient list");
      try(Cursor c=db.db.rawQuery("SELECT t.id,t.settings,t.channel FROM tasks t WHERE state='PENDING'",null)) {
        while(c.moveToNext()) {
          JSONObject before=new JSONObject(metadata.get(c.getLong(0))), after=new JSONObject(c.getString(1));
          check(before.getString("message_subject").equals(after.getString("message_subject"))
              && before.getString("task_metadata").equals(after.getString("task_metadata")),
              "bulk retry retains each task subject and metadata "+c.getLong(0));
          if(c.getString(2).equals("smtp")) check(after.getJSONObject("smtp").getJSONArray("to").length()==1
              && after.getJSONObject("smtp").getString("password").equals("synthetic-new"),
              "bulk retry refreshes credentials but retains the original single recipient");
        }
      }
      check(count(db,"SELECT COUNT(*) FROM tasks t JOIN relay_events e ON e.message=t.message "
          +"WHERE e.kind='call' AND t.state='FAILED'")==1,"expired failed call is not revived by bulk retry");
      check(count(db,"SELECT COUNT(*) FROM tasks WHERE state='SUCCEEDED'")==1,
          "bulk retry leaves successful tasks untouched");
    }
  }

  private static void routingAndHistory(File home, Config original) throws Exception {
    long now = System.currentTimeMillis();
    File isolated = new File(home,"routing");
    isolated.mkdirs();
    JSONObject raw = new JSONObject(original.raw.toString());
    JSONObject rules = Routing.defaults(original);
    rules.getJSONObject("notification").put("enabled",true).put("wecom",true)
        .put("smtp",true).put("apps",new JSONArray().put("com.example.good"));
    rules.getJSONObject("call").put("enabled",true).put("wecom",false).put("smtp",true);
    Config cfg = new Config(raw.put("routing",rules).toString());
    try (StateDb db = new StateDb(isolated)) {
      Routing.Event app = new Routing.Event("notification","notice1","合成应用","合成标题",
          "包含完整正文\n第二行","com.example.good","message",now,0,false);
      Routing.Event second = new Routing.Event("notification","notice2","合成应用","合成标题",
          app.body,app.pkg,app.category,now+1,0,false);
      Routing.Event other = new Routing.Event("notification","noticeX","其他应用","合成标题",
          app.body,"com.example.other","message",now,0,false);
      Routing.Event loop = new Routing.Event("notification","noticeY","合成应用","系统消息",
          db.marker+"\n已转发过的内容",app.pkg,app.category,now,0,false);
      Routing.Event call = new Routing.Event("call","call1","+12025550148","来电测试",
          "","", "",now,2,false,"+12025550149","合成运营商");
      check(Routing.effect(cfg,other,db.marker).equals("app_not_selected"),"unselected application is rejected");
      check(Routing.effect(cfg,loop,db.marker).equals("loop_prevented"),"same relay marker blocks either channel");
      long id, callId;
      db.begin();
      try {
        id=db.addEvent(app,cfg,true,null);
        db.addEvent(second,cfg,true,null);
        db.addEvent(loop,cfg,true,null);
        callId=db.addEvent(call,cfg,true,null);
        db.commit();
      } finally { db.end(); }
      check(db.pending()==5,"equal text with different event IDs is not discarded");
      StateDb.Task ring = db.due(now,db.allowed(cfg));
      check(ring.kind.equals("call"),"ring alert precedes ordinary notices");
      JSONObject callHistory=db.history.detail(callId,db.allowed(cfg));
      check(ring.payload.contains("来电号码：+12025550148")
          && ring.payload.contains("本机号码：+12025550149")
          && callHistory.getJSONObject("receiver").getInt("slot")==2
          && callHistory.getJSONObject("receiver").getString("number").equals("+12025550149"),
          "ring payload and history distinguish caller and receiving SIM number");
      StateDb.Sms sms=new StateDb.Sms();
      sms.date=now;sms.slot=1;sms.number="+12025550147";sms.carrier="合成运营商";sms.address="TEST";
      sms.body="合成正文";
      check(Routing.Event.sms(sms).message().contains("本机号码：+12025550147"),
          "SMS formatter identifies its receiving SIM number");
      db.expire(now+600001);
      check(db.pending()==4,"stale ring alert expires without sending");
      JSONObject entry=db.history.detail(id,db.allowed(cfg));
      check(entry.getString("body").equals(app.body) && entry.getJSONArray("tasks").length()==2,
          "history preserves notice content and independent channel tasks");
      StateDb.Task t=db.due(now+2,db.allowed(cfg));
      db.sending(t);
      db.result(t,true,false,"server_accepted",cfg,now+3);
      check(db.history.detail(id,db.allowed(cfg)).getJSONArray("steps").length()>=4,
          "send attempt and acceptance appear on detail timeline");
      JSONObject changed = new JSONObject(cfg.raw.toString());
      changed.getJSONObject("smtp").put("to",new JSONArray().put("another@example.invalid"));
      check(db.held(new Config(changed.toString()))==2,"old destination is held when recipient changes");

      // 限定到本次合成事件，不能误用真实短信或以前版本的队列任务。
      Routing.Event sample = new Routing.Event("sms",SampleSms.KEY_PREFIX+"isolated","106900003028",
          "[测试] 书店到货通知","【青禾书店】图书已到店。","","",now,2,false);
      long sampleId;
      db.begin();
      try { sampleId=db.addEvent(sample,cfg,true,"queued"); db.commit(); }
      finally { db.end(); }
      StateDb.Task demo=db.due(now+3,"t.message="+sampleId+" AND t.channel='smtp'");
      check(demo!=null && db.webSample(demo)!=null && db.webSample(demo).slot==2
          && demo.payload.contains("模拟接收：") && !demo.payload.contains("本机号码"),
          "模拟邮件独立排版，不附带真实 SIM 信息");
      check(db.history.detail(sampleId,db.allowed(cfg)).getBoolean("synthetic") && db.webSample(t)==null,
          "历史区分模拟记录，原通知任务不使用模拟模板");
    }
    String jsonc="{\n  // keep this\n  \"smtp\": {\"password\": \"first\"} // keep this too\n}\n";
    String changed=JsonEdits.set(jsonc,"smtp.password","embedded \" quotes // text");
    changed=JsonEdits.set(changed,"routing.sms.enabled",true);
    check(changed.contains("// keep this") && changed.contains("// keep this too")
        && new JSONObject(changed).getJSONObject("smtp").getString("password").equals("embedded \" quotes // text"),
        "form changes preserve unrelated JSON comments and escape values");
  }
}
