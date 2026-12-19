package dev.smsrelay;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONObject;

/** 升级后只读对比：只输出计数/结论，绝不输出任务正文、目标、凭据或真实事件ID。 */
public final class UpgradeAudit {
  private static JSONObject counts(SQLiteDatabase db) throws Exception {
    JSONObject result=new JSONObject();
    try(Cursor c=db.rawQuery("SELECT state,COUNT(*) FROM tasks GROUP BY state",null)) {
      while(c.moveToNext())result.put(c.getString(0),c.getLong(1));
    }
    return result;
  }
  private static boolean integrity(SQLiteDatabase db) {
    try(Cursor c=db.rawQuery("PRAGMA quick_check",null)) {
      return c.moveToFirst()&&c.getString(0).equals("ok")&&!c.moveToNext();
    }
  }
  public static void main(String[] args) throws Exception {
    if(android.os.Process.myUid()!=0||args.length!=1)throw new SecurityException("root audit required");
    File before=new File(args[0]).getCanonicalFile();
    if(!before.getPath().startsWith("/data/adb/smsrelay-backups/")||!before.isFile())throw new SecurityException("backup required");
    Config cfg=Config.load(new File("/data/adb/smsrelay"));
    long cutoff=System.currentTimeMillis()-cfg.retention.getInt("dedup_days")*86400000L;
    try(SQLiteDatabase old=SQLiteDatabase.openDatabase(before.getPath(),null,SQLiteDatabase.OPEN_READONLY);
        SQLiteDatabase now=SQLiteDatabase.openDatabase("/data/adb/smsrelay/state.db",null,SQLiteDatabase.OPEN_READONLY)) {
      Set<Long> present=new HashSet<>();
      try(Cursor c=now.rawQuery("SELECT id FROM tasks",null)){while(c.moveToNext())present.add(c.getLong(0));}
      int removed=0,expiredCompleted=0,unfinishedRemoved=0;
      try(Cursor c=old.rawQuery("SELECT t.id,t.state,m.created FROM tasks t JOIN messages m ON m.id=t.message",null)) {
        while(c.moveToNext())if(!present.contains(c.getLong(0))) {
          removed++;
          if(c.getString(1).equals("SUCCEEDED")&&c.getLong(2)<cutoff)expiredCompleted++;
          if(!c.getString(1).equals("SUCCEEDED"))unfinishedRemoved++;
        }
      }
      boolean ok=integrity(old)&&integrity(now)&&removed==expiredCompleted&&unfinishedRemoved==0;
      System.out.println(new JSONObject().put("before",counts(old)).put("after",counts(now))
          .put("removed_tasks",removed).put("expired_completed_only",expiredCompleted)
          .put("unfinished_removed",unfinishedRemoved).put("quick_check",ok?"ok":"check_required")
          .put("read_only",true).put("private_content_exported",false));
      if(!ok)throw new AssertionError("upgrade audit requires investigation");
    }
    System.out.flush();System.exit(0);
  }
}
