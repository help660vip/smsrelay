package dev.smsrelay;

import org.json.JSONArray;
import org.json.JSONObject;

/** Pure host checks: synthetic configuration only; no database, device, or network access. */
public final class QueueConfigTest {
  private static JSONObject fixture() throws Exception {
    return new JSONObject("{\"schema_version\":1,\"enabled\":true,"
        + "\"filters\":{\"sim_slots\":[],\"numbers\":[],\"keywords\":[]},"
        + "\"wecom\":{\"enabled\":false,\"webhook\":\"\"},"
        + "\"smtp\":{\"enabled\":true,\"host\":\"smtp.example.invalid\",\"port\":465,"
        + "\"tls\":\"implicit\",\"username\":\"synthetic\",\"password\":\"synthetic\","
        + "\"from\":\"sender@example.invalid\",\"to\":[\"recipient@example.invalid\"]},"
        + "\"retry_seconds\":[30,120],\"timeouts\":{\"connect_seconds\":10,\"io_seconds\":10,\"total_seconds\":30},"
        + "\"logging\":{\"level\":\"INFO\",\"timezone\":\"UTC\",\"days\":7,\"max_bytes\":65536,\"trim_bytes\":32768},"
        + "\"retention\":{\"dedup_days\":30,\"max_messages\":1000,\"completed_body_hours\":24,\"history_days\":7}}");
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
    System.out.println("PASS " + message);
  }

  private static void reject(Object value) throws Exception {
    JSONObject input=fixture();
    input.getJSONObject("smtp").put("port",value);
    try { new Config(input.toString()); throw new AssertionError("invalid integer accepted: "+value); }
    catch (IllegalArgumentException expected) { check(expected.getMessage().equals("port"),"reject integer "+value); }
  }

  public static void main(String[] args) throws Exception {
    JSONObject input=fixture();
    input.getJSONObject("smtp").put("port"," 465 ");
    input.getJSONObject("retention").put("dedup_days",30.0).put("history_days","7e0");
    input.getJSONObject("filters").put("sim_slots",new JSONArray().put(" 1 "));
    input.put("retry_seconds",new JSONArray().put("3e1").put(120.0));
    Config cfg=new Config(input.toString());
    check(cfg.smtp.get("port") instanceof Integer && cfg.smtp.getInt("port")==465,
        "integer strings are normalized before platform getInt");
    check(cfg.retention.get("dedup_days") instanceof Integer && cfg.retention.getInt("history_days")==7
        && cfg.retry[0]==30 && cfg.accepts(1,"synthetic","synthetic"),
        "integral decimals, exponents, arrays and slot matching remain compatible");
    Config numeric=new Config(fixture().toString().replace("\"dedup_days\":30","\"dedup_days\":3e1")
        .replace("\"port\":465","\"port\":465.0"));
    check(numeric.retention.get("dedup_days") instanceof Integer && numeric.smtp.get("port") instanceof Integer,
        "literal JSON exponent and decimal integers are normalized");
    for(Object value:new Object[]{1.5,"1.5",4294967761L,"1e100",true,JSONObject.NULL}) reject(value);
    JSONObject duplicate=fixture();
    duplicate.getJSONObject("smtp").getJSONArray("to").put("recipient@example.invalid");
    try { new Config(duplicate.toString()); throw new AssertionError("duplicate SMTP target accepted"); }
    catch (IllegalArgumentException expected) {
      check(expected.getMessage().equals("smtp.to"),"duplicate SMTP target fails validation before queue insertion");
    }

    JSONObject old=fixture().put("message_subject","synthetic original subject")
        .put("task_metadata",new JSONObject().put("synthetic",true));
    JSONObject refreshed=fixture();
    refreshed.getJSONObject("smtp").put("password","synthetic-new")
        .getJSONArray("to").put("other@example.invalid");
    Config current=new Config(refreshed.toString());
    JSONObject result=new JSONObject(StateDb.retrySettings(old.toString(),current,"smtp"));
    check(result.getString("message_subject").equals("synthetic original subject")
        && result.getJSONObject("task_metadata").getBoolean("synthetic"),"retry preserves per-task metadata");
    check(result.getJSONObject("smtp").getString("password").equals("synthetic-new")
        && result.getJSONObject("smtp").getJSONArray("to").length()==1
        && current.smtp.getJSONArray("to").length()==2,"retry refreshes credentials without mutating destinations");
    System.out.println("QUEUE_CONFIG_OK no_network=true no_private_config=true");
  }
}
