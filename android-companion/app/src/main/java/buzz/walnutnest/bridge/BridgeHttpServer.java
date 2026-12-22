package buzz.walnutnest.bridge;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import org.json.JSONObject;
import org.json.JSONArray;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class BridgeHttpServer {
    static final int PORT = 8766;
    private final Context context;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running;
    private ServerSocket socket;

    BridgeHttpServer(Context context) { this.context = context.getApplicationContext(); }
    void start() {
        if (running) return;
        running = true; BridgeState.mark(context, "starting", null);
        pool.execute(() -> {
            try {
                socket = new ServerSocket();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress("127.0.0.1", PORT));
                BridgeState.mark(context, "listening on 127.0.0.1:" + PORT, null);
                while (running) pool.execute(new Client(socket.accept()));
            } catch (Throwable error) { running = false; BridgeState.mark(context, "server failed", error.getClass().getSimpleName() + ": " + String.valueOf(error.getMessage())); }
        });
    }
    void stop() { running = false; try { if (socket != null) socket.close(); } catch (IOException ignored) {} pool.shutdownNow(); }

    private final class Client implements Runnable {
        private final Socket client;
        Client(Socket client) { this.client = client; }
        @Override public void run() {
            try (Socket c = client; BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8)); OutputStream out = c.getOutputStream()) {
                String first = in.readLine(); if (first == null) return;
                String[] request = first.split(" "); String path = request.length > 1 ? request[1] : "/";
                String token = null; int contentLength = 0; String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':'); if (colon < 0) continue;
                    String key=line.substring(0,colon).trim().toLowerCase(Locale.ROOT); String value=line.substring(colon+1).trim(); if(key.equals("x-walnut-token")) token=value; if(key.equals("content-length")) contentLength=Integer.parseInt(value);
                }
                if(contentLength<0 || contentLength>65536){ respond(out,413,json(false,"request body too large")); return; }
                char[] bodyChars=new char[Math.max(0,contentLength)]; int read=0; while(read<bodyChars.length){int n=in.read(bodyChars,read,bodyChars.length-read);if(n<0)break;read+=n;} JSONObject body=read>0?new JSONObject(new String(bodyChars,0,read)):new JSONObject();
                if (!BridgeToken.matches(context, token)) { respond(out, 401, json(false, "unauthorized")); return; }
                WalnutAccessibilityService service = WalnutAccessibilityService.get();
                if (path.equals("/v1/status")) {
                    JSONObject data = new JSONObject(); data.put("accessibility", service != null); data.put("version", context.getPackageManager().getPackageInfo(context.getPackageName(),0).versionName); data.put("port", PORT); data.put("server_build", context.getPackageManager().getPackageInfo(context.getPackageName(),0).getLongVersionCode()); data.put("server_started_at_ms", BridgeState.at(context)); data.put("server_state", BridgeState.status(context)); data.put("server_error", BridgeState.error(context));
                    respond(out, 200, envelope(true, null, data));
                } else if (path.equals("/v1/drop/ready")) {
                    String key=body.optString("key","").trim(), name=body.optString("name","已收录").trim();
                    if(key.isEmpty()){respond(out,400,json(false,"key is required"));return;}
                    MainActivity.markDropReady(context,key,name); JSONObject data=new JSONObject(); data.put("key",key); data.put("name",name); respond(out,200,envelope(true,null,data));
                } else if (path.equals("/v1/apps")) {
                    respond(out, 200, envelope(true, null, new JSONArray(launcherApps())));
                } else if (path.equals("/v1/open")) {
                    String query=body.optString("query","").trim(); JSONObject app=findLauncherApp(query);
                    if(app==null){respond(out,404,json(false,"launcher app not found"));return;}
                    String pkg=app.getString("package"); Intent launch=context.getPackageManager().getLaunchIntentForPackage(pkg);
                    if(launch==null){respond(out,404,json(false,"launcher intent unavailable"));return;}
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    try {
                        context.startActivity(launch);
                        app.put("launch_requested", true);
                        // startActivity() returning is not proof that Android actually foregrounded
                        // the target app. The Termux client verifies foreground context separately.
                        respond(out,202,envelope(true,null,app));
                    } catch (Throwable error) {
                        app.put("launch_requested", false);
                        app.put("exception", error.getClass().getSimpleName());
                        respond(out,409,envelope(false,"launch request rejected",app));
                    }
                } else if (path.equals("/v1/gadgetbridge/probe")) {
                    JSONObject data = new JSONObject();
                    try {
                        context.getPackageManager().getPackageInfo("nodomain.freeyourgadget.gadgetbridge", 0);
                        data.put("package_visible", true);
                    } catch (Throwable error) { data.put("package_visible", false); data.put("package_error", error.getClass().getSimpleName()); }
                    Intent probe = new Intent("nodomain.freeyourgadget.gadgetbridge.command.ACTIVITY_SYNC");
                    probe.setPackage("nodomain.freeyourgadget.gadgetbridge");
                    List<ResolveInfo> receivers = context.getPackageManager().queryBroadcastReceivers(probe, PackageManager.MATCH_ALL);
                    data.put("receiver_count", receivers.size());
                    JSONArray names = new JSONArray();
                    for (ResolveInfo r : receivers) if (r.activityInfo != null) names.put(r.activityInfo.name);
                    data.put("receivers", names);
                    respond(out,200,envelope(true,null,data));
                } else if (path.equals("/v1/gadgetbridge/sync")) {
                    Intent sync = new Intent("nodomain.freeyourgadget.gadgetbridge.command.ACTIVITY_SYNC");
                    sync.setPackage("nodomain.freeyourgadget.gadgetbridge");
                    String dataTypesHex = body.optString("dataTypesHex", "0x000003e1");
                    sync.putExtra("dataTypesHex", dataTypesHex);
                    context.sendBroadcast(sync);
                    JSONObject data = new JSONObject(); data.put("requested", true); data.put("dataTypesHex", dataTypesHex);
                    respond(out,202,envelope(true,null,data));
                } else if (path.equals("/v1/gadgetbridge/event")) {
                    respond(out,200,envelope(true,null,GadgetbridgeReceiver.lastEvent()));
                } else if (path.equals("/v1/context")) {
                    if(service==null){respond(out,409,json(false,"accessibility service unavailable"));return;}
                    String pkg=body.optString("package","");
                    JSONObject ctx=pkg.isEmpty()?service.currentContext():service.windowContext(pkg);
                    respond(out,ctx.optBoolean("success",false)?200:404,envelope(ctx.optBoolean("success",false),ctx.optBoolean("success",false)?null:"package window unavailable",ctx));
                } else if (path.equals("/v1/events")) {
                    if(service==null){respond(out,409,json(false,"accessibility service unavailable"));return;}
                    String pkg=body.optString("package",""); long afterSeq=Math.max(0L,body.optLong("after_seq",0L)); int limit=Math.max(1,Math.min(128,body.optInt("limit",64)));
                    respond(out,200,envelope(true,null,service.recentEvents(pkg,afterSeq,limit)));
                } else if (path.equals("/v1/evidence-events")) {
                    if(service==null){respond(out,409,json(false,"accessibility service unavailable"));return;}
                    String pkg=body.optString("package",""); long afterSeq=Math.max(0L,body.optLong("after_seq",0L)); int limit=Math.max(1,Math.min(64,body.optInt("limit",32)));
                    respond(out,200,envelope(true,null,service.recentEvidence(pkg,afterSeq,limit)));
                } else if (path.equals("/v1/ui")) {
                    if(service==null){respond(out,409,json(false,"accessibility service unavailable"));return;}
                    String pkg=body.optString("package",""); android.view.accessibility.AccessibilityNodeInfo root=service.rootForPackage(pkg);
                    if(root==null){respond(out,404,json(false,"package window unavailable"));return;}
                    int depth=Math.max(1,Math.min(NodeTree.MAX_DEPTH,body.optInt("max_depth",6))); respond(out,200,envelope(true,null,NodeTree.compact(root,0,depth)));
                } else if (path.equals("/v1/text-nodes")) {
                    if(service==null){respond(out,409,json(false,"accessibility service unavailable"));return;}
                    String pkg=body.optString("package","");
                    android.view.accessibility.AccessibilityNodeInfo root=service.rootForPackage(pkg);
                    if(root==null){respond(out,404,json(false,"package window unavailable"));return;}
                    // Return a compact bounded text candidate list; no raw full UI tree.
                    respond(out,200,envelope(true,null,NodeTextScan.scan(root)));
                } else if (path.equals("/v1/screenshot")) {
                    if(service==null){respond(out,409,json(false,"accessibility service unavailable"));return;}
                    JSONObject shot=service.screenshotPngBase64(); boolean ok=shot.optBoolean("success",false);
                    respond(out,ok?200:409,envelope(ok,ok?null:shot.optString("error","screenshot unavailable"),shot));
                } else if (path.equals("/v1/click-selector")) {
                    if(service==null){respond(out,409,json(false,"accessibility service unavailable"));return;}
                    JSONObject click=service.clickSelectorDetailed(body.optString("text",""),body.optString("view_id",""),body.optString("desc",""),body.optInt("index",0),body.optString("package",""));
                    boolean ok=click.optBoolean("success",false); respond(out,ok?200:404,envelope(ok,ok?null:"selector not found or not clickable",click));
                } else if (path.equals("/v1/click")) {
                    String text=body.optString("text","");
                    if(text.isEmpty()||service==null){respond(out,404,json(false,"node not found or not clickable"));return;}
                    JSONObject click=service.clickTextDetailed(text,body.optString("package","")); boolean ok=click.optBoolean("success",false);
                    respond(out,ok?200:404,envelope(ok,ok?null:"node not found or not clickable",click));
                } else if (path.equals("/v1/tap")) {
                    boolean ok=service!=null&&service.tap((float)body.optDouble("x"),(float)body.optDouble("y"));
                    respond(out,ok?200:409,json(ok,ok?null:"tap unavailable"));
                } else if (path.equals("/v1/type")) {
                    boolean ok=service!=null&&service.setFocusedText(body.optString("text",""),body.optString("package","")); respond(out,ok?200:409,json(ok,ok?null:"focused editable node unavailable"));
                } else if (path.equals("/v1/swipe")) {
                    boolean ok=service!=null&&service.swipe((float)body.optDouble("x1"),(float)body.optDouble("y1"),(float)body.optDouble("x2"),(float)body.optDouble("y2"),body.optLong("duration",300)); respond(out,ok?200:409,json(ok,ok?null:"gesture unavailable"));
                } else if (path.equals("/v1/back")) {
                    boolean ok = service != null && service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
                    respond(out, ok ? 200 : 409, json(ok, ok ? null : "accessibility service unavailable"));
                } else respond(out, 404, json(false, "not_found"));
            } catch (Exception ignored) {}
        }
    }

    private List<JSONObject> launcherApps() throws Exception {
        PackageManager pm=context.getPackageManager(); Intent intent=new Intent(Intent.ACTION_MAIN); intent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> infos=pm.queryIntentActivities(intent,PackageManager.MATCH_ALL); List<JSONObject> apps=new ArrayList<>();
        for(ResolveInfo info:infos){String pkg=info.activityInfo.packageName; String label=String.valueOf(info.loadLabel(pm)); JSONObject app=new JSONObject(); app.put("label",label); app.put("package",pkg); apps.add(app);}
        apps.sort(Comparator.comparing(a->a.optString("label","").toLowerCase(Locale.ROOT))); return apps;
    }
    private JSONObject findLauncherApp(String query) throws Exception {
        if(query.isEmpty())return null; String needle=query.toLowerCase(Locale.ROOT); JSONObject partial=null;
        for(JSONObject app:launcherApps()){String label=app.optString("label"); String pkg=app.optString("package"); if(label.equalsIgnoreCase(query)||pkg.equalsIgnoreCase(query))return app; if(partial==null&&(label.toLowerCase(Locale.ROOT).contains(needle)||pkg.toLowerCase(Locale.ROOT).contains(needle)))partial=app;} return partial;
    }
    private static JSONObject envelope(boolean ok, String error, Object data) throws Exception { JSONObject j=new JSONObject(); j.put("ok",ok); if(error!=null)j.put("error",error); if(data!=null)j.put("data",data); return j; }
    private static JSONObject json(boolean ok, String error) throws Exception { return envelope(ok,error,null); }
    private static void respond(OutputStream out, int status, JSONObject body) throws IOException { byte[] b=body.toString().getBytes(StandardCharsets.UTF_8); String h="HTTP/1.1 "+status+"\r\nContent-Type: application/json\r\nContent-Length: "+b.length+"\r\nConnection: close\r\n\r\n"; out.write(h.getBytes(StandardCharsets.US_ASCII)); out.write(b); out.flush(); }
}
