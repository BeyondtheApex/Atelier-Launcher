package dev.flutterlauncher.checks;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.json.*;

/** Exercises the installed host through its private management IPC, using disposable projects on a QA emulator. */
public final class ChecklistProbe extends Instrumentation {
    private final String a=UUID.randomUUID().toString(), b=UUID.randomUUID().toString();
    private final String profile=UUID.randomUUID().toString(), session=UUID.randomUUID().toString();
    private final List<String> tools=List.of("files.read","files.search","files.list","files.applyPatch","files.diff","changes.restore");
    private Context context;
    private final String engine=UUID.randomUUID().toString();
    private dev.flutterlauncher.contract.IRendererTool peer;
    private int dartCalls;
    private JSONObject bind(String op,JSONObject args) throws Exception {
        var extras=new Bundle(); extras.putBinder("peer",peer.asBinder()); extras.putInt("peerUid",android.os.Process.myUid());extras.putString("engine",engine);
        extras.putString("json",args.toString());
        Bundle reply=context.getContentResolver().call(Uri.parse("content://dev.flutterlauncher.home.models"),op,a,extras);
        if(reply.containsKey("error")) throw new AssertionError(reply.toString());
        return new JSONObject(reply.getString("json"));
    }
    private void providedTool() throws Exception {
        peer=new dev.flutterlauncher.contract.IRendererTool.Stub() {
            public void invoke(String id,String name,String version,String args,dev.flutterlauncher.contract.IToolReply reply)
                    throws android.os.RemoteException {
                dartCalls++;
                reply.finish("{\"result\":\"pong\"}");
            }
            public void cancel(String id) {}
            public void frame(String request, android.os.ParcelFileDescriptor output) {}
        };
        var spec=json("name","echo","version","1","description","Return pong",
                "parameters",json("type","object"),"returns",json("type","string"));
        String tool=bind("agent.registerTool",spec).getString("id");
        bind("agent.unregisterTool",json("name","echo"));
        require(bind("agent.registerTool",spec).getString("id").equals(tool),"provider identity changed after unregister");
        require(bind("agent.registerTool",spec.put("version","2")).getString("id").equals(tool),"provider identity changed");
        call("agent.configure",json("session",session,"projects",json(a,"edit"),"tools",new JSONArray().put(tool)));
        call("agent.send",json("session",session,"turn","provider","task","checklist:provider"));
        waitFor("done");
        require(dartCalls==1,"provider did not receive call");
        bind("disconnect",json());
        call("agent.send",json("session",session,"turn","offline","task","checklist:offline"));
        waitFor("done");
    }
    private static JSONObject json(Object... pairs) throws JSONException {
        JSONObject object=new JSONObject();
        for(int i=0;i<pairs.length;i+=2) object.put((String)pairs[i],pairs[i+1]);
        return object;
    }
    private JSONObject raw(String op,String project,JSONObject request,boolean panel) throws Exception {
        Bundle extras=new Bundle();
        extras.putString("json",request.toString()); extras.putString("runtime","checklist-test");
        var declarations=new ArrayList<>(tools);
        if (options.containsKey("consoleDraft")) declarations.addAll(List.of("dart.capture", "dart.reload", "dart.list", "dart.start", "dart.read", "dart.input", "dart.cancel"));
        if (options.containsKey("referenceTools")) declarations.addAll(List.of("reference.lookup","web.search","web.fetch"));
        if (options.containsKey("historyDraft")) declarations.addAll(List.of("changes.checkpoint", "changes.list"));
        if (options.containsKey("agentFrameProject")) declarations.addAll(List.of("preview.current", "preview.capture"));
        if (options.containsKey("reloadFrame")) declarations.add("preview.reload");
        declarations.addAll(List.of("iconSets.put","iconSets.get","iconSets.remove","iconSets.copy","iconSets.move","iconSets.sources","iconSets.setFallback"));
        extras.putStringArrayList("declarations",declarations); extras.putBoolean("nativePanel",panel);
        Bundle reply=context.getContentResolver().call(Uri.parse("content://dev.flutterlauncher.home.models"),op,project,extras);
        if(reply.containsKey("error")) return json("error",reply.getString("error"),"message",reply.getString("message"));
        return new JSONObject(reply.getString("json"));
    }
    private JSONObject call(String op,JSONObject args) throws Exception {
        JSONObject out=raw(op,"builtin",args,true);
        if(out.has("error")) throw new AssertionError(op+" "+out);
        return out;
    }
    private JSONObject page(String id) throws Exception {
        long after=0;
        JSONArray events=new JSONArray();
        JSONObject out;
        do {
            out=call("agent.events",json("session",id,"after",after,"limit",100));
            JSONArray batch=out.getJSONArray("items");
            for(int i=0;i<batch.length();i++) events.put(batch.get(i));
            after=out.getLong("cursor");
        } while(out.getBoolean("more"));
        return out.put("items",events);
    }
    private JSONObject waitFor(String expected) throws Exception { return waitFor(session,expected); }

    private JSONObject waitFor(String id,String expected) throws Exception {
        long deadline=SystemClock.elapsedRealtime()+120000;
        while(SystemClock.elapsedRealtime()<deadline) {
            var p=page(id);
            if(expected.equals(p.getString("state"))) return p;
            if(!List.of("running","queued").contains(p.getString("state"))) throw new AssertionError(p.toString());
            SystemClock.sleep(100);
        }
        throw new AssertionError("Timeout waiting for "+expected);
    }
    private void vectorTools() throws Exception {
        String id=UUID.randomUUID().toString();
        var tools=new JSONArray(List.of("iconSets.put","iconSets.get","iconSets.remove","iconSets.copy","iconSets.move","iconSets.sources","iconSets.setFallback"));
        try {
            call("agent.start",json("session",id,"turn","draw","task","checklist:draw "+id,
                "projects",json("builtin","edit"),"profile",profile,"tools",tools));
            waitFor(id,"done");
            call("agent.configure",json("session",id,"projects",json("builtin","read"),"tools",tools));
            call("agent.send",json("session",id,"turn","readonly","task","checklist:vectorReadOnly"));
            waitFor(id,"done");
        } finally { call("agent.delete",json("session",id)); }
    }

    private void project(String id,String value) throws Exception {
        Path dir=context.getFilesDir().toPath().resolve("projects").resolve(id);
        Files.createDirectories(dir.resolve("lib")); Files.createDirectories(dir.resolve("empty"));
        Files.write(dir.resolve("launcher.json"),json("formatVersion",1,"entry","lib/main.dart","name","Checklist "+id).toString().getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("pubspec.yaml"),"name: checklist_probe\n".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("lib/main.dart"),value.getBytes(StandardCharsets.UTF_8));
    }
    private SQLiteDatabase profiles() {
        return SQLiteDatabase.openDatabase(new File(context.getNoBackupFilesDir(),"model-profiles.sqlite").toString(),null,SQLiteDatabase.OPEN_READWRITE);
    }
    private JSONObject restrictedAgent(String projectId, String probe) throws Exception {
        var rejected = new JSONObject();
        var grant = json(projectId, "read");
        var input = json("session",session,"turn","scope","task","Verify the selected project scope",
                "projects",grant,"profile",profile);
        for (String name : List.of("runtime.activate", "runtime.rollback", "access.request", "models.readSecret")) {
            var denied = raw("agent.start", "builtin", input.put("tools", new JSONArray(List.of(name))), true);
            require("undeclared".equals(denied.optString("error")), name + " " + denied);
            rejected.put(name, denied.getString("error"));
        }
        raw("ai.profiles", "builtin", json(), false);
        try (var db = profiles()) {
            db.execSQL("INSERT INTO profiles(id,name,endpoint,model,streaming,tools,source,logs,images,secret,protocol,contextLength,maxOutputTokens) VALUES(?,?,?,?,0,1,1,0,0,?,'responses',65536,4096)",
                    new Object[]{profile, "Scope QA", "http://127.0.0.1:18929/v1/responses", "scope", new byte[0]});
        }
        File reached = new File(context.getCacheDir(), "agent-guard-" + probe);
        try {
            call("agent.start", input.put("tools", new JSONArray(List.of("files.read"))));
            var first = waitFor("done");
            require(first.toString().contains("Scope verified"), "missing model reply");
            boolean deniedEvent = false;
            var items = first.getJSONArray("items");
            for (int i = 0; i < items.length(); i++) {
                var item = items.getJSONObject(i);
                var data = item.optJSONObject("data");
                if (data != null && "undeclared".equals(data.optString("outcome"))) deniedEvent = true;
            }
            require(deniedEvent, "project denial missing from timeline");
            require(reached.createNewFile(), "test marker exists");
            call("agent.send", json("session",session,"turn","cancel","task","Hold this turn for cancellation"));
            long deadline = SystemClock.elapsedRealtime() + 45000;
            while (reached.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100);
            require(!reached.exists(), "model request did not reach the test server");
            call("agent.cancel", json("session",session,"turn","cancel"));
            require("cancelled".equals(waitFor("cancelled").getString("state")), "turn still active");
            require(raw("agent.history", "builtin", json(), true).toString().contains(session), "missing history");
            String image = UUID.randomUUID() + ".png";
            Path picture = context.getNoBackupFilesDir().toPath().resolve("agent-images/builtin").resolve(image);
            Files.createDirectories(picture.getParent());
            Files.write(picture, android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNQWuUCAAICARHx5UZwAAAAAElFTkSuQmCC",0));
            String imageSession = UUID.randomUUID().toString();
            try {
                var attachment = json("session",imageSession,"turn","image","task","Check the attached pixel",
                        "projects",grant,"profile",profile,"image",image,"tools",new JSONArray());
                var disabled = raw("agent.start","builtin",attachment,true);
                require("attachment_denied".equals(disabled.optString("error")), "image sent by disabled profile");
                try (var db = profiles()) {
                    db.execSQL("UPDATE profiles SET images=1 WHERE id=?",new String[]{profile});
                }
                call("agent.start",attachment);
                require(waitFor(imageSession,"done").toString().contains("Attachment verified"), "missing attachment reply");
            } finally {
                raw("agent.delete","builtin",json("session",imageSession),true);
                Files.deleteIfExists(picture);
            }
            return json("deniedTools",rejected,"denialRecorded",deniedEvent,"cancelled",true,
                    "history",session,"hostUid",android.os.Process.myUid(),"attachmentDeniedThenSent",true);
        } finally {
            Files.deleteIfExists(reached.toPath());
            raw("agent.delete", "builtin", json("session",session), true);
            try (var db = profiles()) { db.delete("profiles","id=?",new String[]{profile}); }
        }
    }

    private Bundle options;
    @Override public void onCreate(Bundle args) { super.onCreate(args); options=args; start(); }
    @Override public void onStart() {
        context=getTargetContext();
        var result=new Bundle();
        try {
            if(!("ranchu".equals(android.os.Build.HARDWARE) || "goldfish".equals(android.os.Build.HARDWARE))) throw new AssertionError("Use the QA emulator");
            if(options.containsKey("referenceLibrary")) {
                result.putString("stream", ReferenceCheck.run(this,context));
            } else if(options.containsKey("otherRunnerUid")) {
                RunnerUserCheck.run(context.getApplicationContext(), Integer.parseInt(options.getString("otherRunnerUid")), result);
            } else if("true".equals(options.getString("readableWallpaper"))) {
                var automation=getUiAutomation(android.app.UiAutomation.FLAG_DONT_USE_ACCESSIBILITY);
                automation.adoptShellPermissionIdentity("android.permission.READ_WALLPAPER_INTERNAL");
                File done=new File(context.getCacheDir(),"end-wallpaper-probe");
                try {
                    done.delete();
                    var manager=context.getSystemService(android.app.WallpaperManager.class);
                    try(var fd=manager.getWallpaperFile(android.app.WallpaperManager.FLAG_SYSTEM)) {
                        require(fd!=null,"static QA wallpaper could not be read");
                    }
                    var status=new Bundle(); status.putString("stream","Wallpaper reader ready"); sendStatus(1,status);
                    long until=SystemClock.elapsedRealtime()+120000;
                    while(!done.exists() && SystemClock.elapsedRealtime()<until) SystemClock.sleep(100);
                } finally { done.delete(); automation.dropShellPermissionIdentity(); }
                result.putString("stream","PASS: wallpaper reader released");
            } else if("true".equals(options.getString("wallpaper"))) {
                var bitmap=android.graphics.Bitmap.createBitmap(128,256,android.graphics.Bitmap.Config.ARGB_8888);
                bitmap.eraseColor(0xff3ba95c);
                try { context.getSystemService(android.app.WallpaperManager.class).setBitmap(bitmap,null,false,android.app.WallpaperManager.FLAG_SYSTEM); }
                finally { bitmap.recycle(); }
                result.putString("stream","PASS: static QA wallpaper installed");
            } else if (options.containsKey("backupConversation")) {
                String id = UUID.fromString(options.getString("backupConversation")).toString();
                raw("ai.profiles", "builtin", json(), true);
                try (var db = profiles()) {
                    db.execSQL("INSERT INTO profiles(id,name,endpoint,model,streaming,tools,source,logs,images,secret,protocol,contextLength,maxOutputTokens) VALUES(?,?,?,?,0,1,0,0,0,?,'responses',65536,4096)",
                            new Object[]{profile, "Backup QA", "http://127.0.0.1:18929/v1/responses", "proof", new byte[0]});
                }
                try {
                    call("agent.start", json("session", id, "turn", "backup", "task", "Archive conversation " + id,
                            "profile", profile, "projects", json("builtin", "read"), "tools", new JSONArray(List.of("files.read"))));
                    require(waitFor(id, "done").toString().contains("Archive answer " + id), "missing test reply");
                } finally {
                    try (var db = profiles()) { db.delete("profiles", "id=?", new String[]{profile}); }
                }
                result.putString("stream", "PASS: backup conversation ready");
            } else if (options.containsKey("formalModelId")) {
                String id = UUID.fromString(options.getString("formalModelId")).toString();
                raw("ai.profiles", "builtin", json(), false);
                try (var db = profiles()) {
                    if ("remove".equals(options.getString("formalModelAction"))) {
                        db.delete("profiles", "id=? AND name=?", new String[]{id, "Formal QA " + id});
                    } else {
                        int tools = options.getString("formalModelAction").equals("createTools") ? 1 : 0;
                        db.execSQL("INSERT INTO profiles(id,name,endpoint,model,streaming,tools,source,logs,images,secret,protocol,contextLength,maxOutputTokens) VALUES(?,?,?,?,0,?,?,0,0,?,'responses',65536,4096)",
                                new Object[]{id, "Formal QA " + id, "http://127.0.0.1:18929/v1/responses", "proof", tools, tools, new byte[0]});
                    }
                }
                result.putString("stream", "PASS: formal model fixture");
            } else if (options.containsKey("agentFrameProject")) {
                String projectId = UUID.fromString(options.getString("agentFrameProject")).toString();
                raw("ai.profiles", "builtin", json(), false);
                Path ready = context.getCacheDir().toPath().resolve("frame-agent-" + UUID.fromString(options.getString("frameRun")));
                Files.createFile(ready);
                try {
                    long deadline = SystemClock.elapsedRealtime() + 300_000;
                    while (Files.exists(ready) && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(200);
                    require(!Files.exists(ready), "preview never appeared");
                    for (boolean allow : List.of(false, true)) {
                        String id = UUID.randomUUID().toString();
                        String config = UUID.randomUUID().toString();
                        boolean edit = allow && options.containsKey("reloadFrame");
                        try (var db = profiles()) {
                            db.execSQL("INSERT INTO profiles(id,name,endpoint,model,streaming,tools,source,logs,images,secret,protocol,contextLength,maxOutputTokens) VALUES(?,?,?,?,0,1,?,0,?,?,'responses',65536,4096)",
                                    new Object[]{config, "Preview frame QA", "http://127.0.0.1:18929/v1/responses",
                                            allow ? "with-image" : "metadata-only", edit ? 1 : 0, allow ? 1 : 0, new byte[0]});
                        }
                        try {
                            call("agent.start", json("session", id, "turn", "frame", "task", "Inspect the selected preview",
                                    "projects", json(projectId, edit ? "edit" : "read"), "profile", config,
                                    "tools", new JSONArray(edit ? List.of("preview.current", "preview.capture", "preview.reload", "files.read", "files.applyPatch")
                                            : List.of("preview.current", "preview.capture"))));
                            JSONObject events = waitFor(id, "done");
                            require(events.toString().contains("Frame disclosure verified"), "missing response");
                        } finally {
                            try { raw("agent.delete", "builtin", json("session", id), true); }
                            finally { try (var db = profiles()) { db.delete("profiles", "id=?", new String[]{config}); } }
                        }
                    }
                } finally { Files.deleteIfExists(ready); }
                result.putString("stream", "PASS: frame disclosure verified");
            } else if (options.containsKey("guardProbe")) {
                String id = UUID.fromString(options.getString("editPublishedProject")).toString();
                String probe = UUID.fromString(options.getString("guardProbe")).toString();
                result.putString("stream", "PASS: guarded Agent " + restrictedAgent(id, probe));
            } else if (options.containsKey("editPublishedProject")) {
                String projectId = UUID.fromString(options.getString("editPublishedProject")).toString();
                boolean console = options.containsKey("consoleDraft");
                raw("ai.profiles", "builtin", json(), false);
                try (var db = profiles()) {
                    db.execSQL("INSERT INTO profiles(id,name,endpoint,model,streaming,tools,source,logs,images,secret,protocol,contextLength,maxOutputTokens) VALUES(?,?,?,?,0,1,1,?,0,?,'responses',65536,4096)",
                            new Object[]{profile, "Published project QA", "http://127.0.0.1:18929/v1/responses", "checklist", console ? 1 : 0, new byte[0]});
                }
                try {
                    call("agent.start", json("session", session, "turn", "edit", "task", "Change the test draft caption and verify the edit",
                            "projects", options.containsKey("scratchExperiment") ? json() : json(projectId, "edit"), "profile", profile,
                            "tools", new JSONArray(options.containsKey("referenceTools") ? List.of("reference.lookup","web.search","web.fetch") : console ? List.of("dart.capture", "dart.reload", "dart.list", "dart.start", "dart.read", "dart.input", "dart.cancel") : options.containsKey("historyDraft") ?
                                List.of("files.read", "files.applyPatch", "files.diff", "changes.checkpoint", "changes.list", "changes.restore") :
                                options.containsKey("inspectDraft") ?
                                List.of("files.read","files.list","files.search") : List.of("files.read", "files.applyPatch"))));
                    require(waitFor("done").toString().contains("Draft edit verified"), "missing model confirmation");
                    result.putString("stream", "PASS: published project draft edited");
                } finally {
                    try { raw("agent.delete", "builtin", json("session", session), true); }
                    finally { try (var db = profiles()) { db.delete("profiles", "id=?", new String[]{profile}); } }
                }
            } else if ("true".equals(options.getString("builtinSource"))) {
                boolean absent = "true".equals(options.getString("runnerAbsent"));
                raw("ai.profiles", "builtin", json(), false);
                try (var db = profiles()) {
                    db.execSQL("INSERT INTO profiles(id,name,endpoint,model,streaming,tools,source,logs,images,secret,protocol,contextLength,maxOutputTokens) VALUES(?,?,?,?,0,1,1,0,0,?,'responses',65536,4096)",
                            new Object[]{profile, "Builtin source QA", "http://127.0.0.1:18929/v1/responses", "checklist", new byte[0]});
                }
                try {
                    call("agent.start", json("session", session, "turn", "inspect", "task", "Verify bundled sources",
                            "projects", json("builtin", "read"), "profile", profile,
                            "tools", new JSONArray(List.of("files.read", "files.search", "files.list"))));
                    JSONObject turn = waitFor("done");
                    require(turn.toString().contains(absent ? "Chat continued with runner absent" : "Bundled bytes verified"), "missing model confirmation");
                } finally {
                    call("agent.delete", json("session", session));
                    try (var db = profiles()) { db.delete("profiles", "id=?", new String[]{profile}); }
                }
                result.putString("stream", absent ? "PASS: chat continued with runner absent" : "PASS: model verified source read, directory and search");
            } else if("true".equals(options.getString("legacy"))) {
                legacyUpgrade();
                result.putString("stream","PASS: v4 session, history, project grant and attachment upgraded");
            } else {
                exercise();
                result.putString("stream","PASS: empty chat, live grants, vector editing and routing, provider lifecycle, workspace recovery, ZIP restore and concurrent queue");
            }
            finish(Activity.RESULT_OK,result);
        } catch(Throwable failure) {
            result.putString("stream",android.util.Log.getStackTraceString(failure)); finish(Activity.RESULT_CANCELED,result);
        }
    }
    private void legacyUpgrade() throws Exception {
        File file=new File(context.getNoBackupFilesDir(),"agents.sqlite");
        if(!file.createNewFile()) throw new AssertionError("Legacy fixture requires a fresh QA installation");
        String image=UUID.randomUUID()+".png";
        byte[] png=android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNQWuUCAAICARHx5UZwAAAAAElFTkSuQmCC",0);
        Path attachment=context.getNoBackupFilesDir().toPath().resolve("agent-images/"+a+"/"+image);
        Files.createDirectories(attachment.getParent());
        Files.write(attachment,png);
        try(var db=SQLiteDatabase.openDatabase(file.toString(),null,SQLiteDatabase.OPEN_READWRITE)) {
            db.execSQL("CREATE TABLE sessions(id TEXT PRIMARY KEY,project TEXT,profile TEXT,binding TEXT,tools TEXT,title TEXT,state TEXT,turn TEXT,updated INTEGER,memory TEXT DEFAULT '',memoryCursor INTEGER DEFAULT 0)");
            db.execSQL("CREATE TABLE turns(session TEXT,nonce TEXT,task TEXT,answer TEXT,state TEXT,revisions TEXT,snapshot BLOB,location TEXT,image TEXT,PRIMARY KEY(session,nonce))");
            db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT,session TEXT,turn TEXT,timeMs INTEGER,kind TEXT,data TEXT)");
            db.execSQL("INSERT INTO sessions(id,project,profile,binding,tools,title,state,turn,updated) VALUES(?,?,?,'[]',?,'legacy','done','one',1)",
                    new Object[]{session,a,profile,new JSONArray(tools).toString()});
            db.execSQL("INSERT INTO turns VALUES(?,'one','old task','old answer','done','{}',NULL,NULL,?)",new Object[]{session,image});
            db.execSQL("INSERT INTO events(session,turn,timeMs,kind,data) VALUES(?,'one',1,'user',?)",new Object[]{session,json("text","old task","image",image).toString()});
            db.setVersion(4);
        }
        var p=page(session);
        require(p.getJSONObject("projects").getString(a).equals("edit") && p.getString("imageOwner").equals(a)
                && p.getJSONArray("tools").length()==tools.size(),"legacy grants or attachment owner");
        require(p.getJSONArray("items").getJSONObject(0).getJSONObject("data").getString("image").equals(image)
                && Arrays.equals(png,Files.readAllBytes(attachment)),"legacy attachment");
        for(String project:List.of(a,b)) require(raw("agent.history",project,json(),true).toString().contains(session),"cross-page history");
        require(raw("agent.events",b,json("session",session),false).has("error"),"foreign shell");
        try(var db=SQLiteDatabase.openDatabase(file.toString(),null,SQLiteDatabase.OPEN_READONLY);
            var row=db.rawQuery("SELECT task,answer,image FROM turns WHERE session=?",new String[]{session})) {
            require(db.getVersion()==5 && row.moveToFirst() && row.getString(0).equals("old task") && row.getString(1).equals("old answer") && row.getString(2).equals(image),"v4 turn changed");
        }
    }
    private void signal(String key) throws Exception {
        try(var stream=new java.net.URL("http://127.0.0.1:18929/"+key).openStream()) { stream.read(); }
    }

    private void queue() throws Exception {
        var ids=new ArrayList<String>();
        try {
            for(int i=0;i<6;i++) {
                String id=UUID.randomUUID().toString(); ids.add(id);
                call("agent.start",json("session",id,"turn","queue","task","checklist:queue","projects",json(),"profile",profile,"tools",new JSONArray()));
            }
            signal("wait-queue");
            for(int i=0;i<6;i++) require(page(ids.get(i)).getString("state").equals(i<3?"running":"queued"),"queue state "+i);
            call("agent.cancel",json("session",ids.get(5),"turn","queue"));
            require(page(ids.get(5)).getString("state").equals("cancelled"),"queued cancel");
            call("agent.delete",json("session",ids.get(4)));
            require(raw("agent.events","builtin",json("session",ids.get(4)),true).optString("error").equals("session_missing"),"queued delete");
            ids.remove(4);
        } finally {
            signal("release-queue");
            for(String id:ids) call("agent.delete",json("session",id));
        }
    }

    private void exercise() throws Exception {
        raw("ai.profiles","builtin",json(),false);
        try(var db=profiles()) {
            db.execSQL("INSERT INTO profiles(id,name,endpoint,model,streaming,tools,source,logs,images,secret,protocol,contextLength,maxOutputTokens) VALUES(?,?,?,?,1,1,1,0,1,?,'responses',65536,4096)",
                    new Object[]{profile,"Checklist test","http://127.0.0.1:18929/v1/responses","checklist",new byte[0]});
        }
        project(a,"alpha\r\nalpha\n"); project(b,"reference\nreference\n");
        String image=UUID.randomUUID()+".png";
        Path picture=context.getNoBackupFilesDir().toPath().resolve("agent-images/builtin").resolve(image);
        Files.createDirectories(picture.getParent());
        byte[] original=android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNQWuUCAAICARHx5UZwAAAAAElFTkSuQmCC",0);
        if("true".equals(options.getString("previewImage"))) {
            Path captures=context.getCacheDir().toPath().resolve("preview-captures");
            try(var files=Files.walk(captures)) {
                Path last=files.filter(f->f.getFileName().toString().endsWith(".png"))
                        .max(Comparator.comparingLong(f->f.toFile().lastModified())).orElseThrow();
                original=Files.readAllBytes(last);
            }
        }
        String digest=android.util.Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(original),android.util.Base64.NO_WRAP);
        Files.write(picture,original);
        Uri archive=null;
        String restored=null;
        try {
            call("agent.start",json("session",session,"turn","hello","task","checklist:hello sha256="+digest,"image",image,"projects",json(),"profile",profile,"tools",new JSONArray()));
            waitFor("done");
            require(raw("agent.events",a,json("session",session),false).optString("error").equals("session_missing"),"Shell saw native conversation");
            call("agent.configure",json("session",session,"projects",json(a,"edit",b,"read"),"tools",new JSONArray(tools)));
            String task="checklist:edit "+a+" "+b;
            call("agent.send",json("session",session,"turn","edit","task",task));
            var interrupted=waitFor("interrupted");
            require(new String(Files.readAllBytes(context.getFilesDir().toPath().resolve("projects/"+a+"/lib/main.dart")),StandardCharsets.UTF_8).equals("updated\n"),"write missing");
            var values=new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME,"checklist-"+session+".zip");
            values.put(MediaStore.Downloads.MIME_TYPE,"application/zip");
            archive=context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
            var receipt=call("agent.exportArchive",json("session",session,"uri",archive.toString()));
            JSONObject doc=manifest(archive);
            require(doc.getLong("cutoffEvent")==receipt.getLong("cutoffEvent"),"cutoff");
            boolean diagnosis=false;
            for(int i=0;i<doc.getJSONArray("events").length();i++){
                var event=doc.getJSONArray("events").getJSONObject(i);
                var data=event.getJSONObject("data");
                require(!data.has("preview") && !data.has("text"),"unrequested private data");
                if(event.getString("kind").equals("interrupted")) diagnosis=data.getInt("requestNumber")>=4
                        && data.has("exceptionType") && !data.getBoolean("streamCompleted") && data.getInt("httpStatus")==200;
            }
            require(diagnosis,"missing stream diagnostics: "+interrupted);
            try(var signal=new java.net.URL("http://127.0.0.1:18929/resume").openStream()) { signal.read(); }
            call("agent.send",json("session",session,"turn","edit","task",task,"resume",true));
            var completed=waitFor("done");
            int writes=0;
            var history=completed.getJSONArray("items");
            for(int i=0;i<history.length();i++) {
                var e=history.getJSONObject(i); var data=e.getJSONObject("data");
                if(e.getString("kind").equals("tool_result") && data.optString("operation").equals("files.applyPatch") &&
                        data.optString("outcome").equals("ok") && !data.optJSONObject("revisions").toString().equals("{}")) {
                    require(data.getString("project").equals(a),"wrong write owner"); writes++;
                }
            }
            long inputUsage=0, outputUsage=0, requestsWithUsage=0;
            JSONObject finishedUsage=null;
            for(int i=0;i<history.length();i++) {
                var event=history.getJSONObject(i);
                if(!event.getString("turn").equals("edit")) continue;
                var data=event.getJSONObject("data");
                if(event.getString("kind").equals("request_usage")) {
                    inputUsage+=data.getLong("prompt_tokens");
                    outputUsage+=data.getLong("completion_tokens");
                    requestsWithUsage++;
                }
                if(event.getString("kind").equals("done")) finishedUsage=data.getJSONObject("usage");
            }
            require(requestsWithUsage>=5 && finishedUsage!=null && finishedUsage.getLong("prompt_tokens")==inputUsage
                    && finishedUsage.getLong("completion_tokens")==outputUsage && finishedUsage.getLong("total_tokens")==inputUsage+outputUsage,
                    "resumed turn usage did not match reported requests");
            require(writes==1,"write replayed or missing: "+writes);
            call("agent.send",json("session",session,"turn","workspace","task","checklist:workspace "+a));
            waitFor("done");
            require(Files.isDirectory(context.getFilesDir().toPath().resolve("projects/"+a+"/empty")),"empty directory not restored");
            require(new String(Files.readAllBytes(context.getFilesDir().toPath().resolve("projects/"+a+"/lib/main.dart")),StandardCharsets.UTF_8).equals("updated\n"),"move restore failed");
            call("agent.send",json("session",session,"turn","revoke","task","checklist:revoke "+b));
            signal("wait-revoke");
            var activeExport=call("agent.exportArchive",json("session",session,"uri",archive.toString(),"backup",true));
            var snapshot=manifest(archive);
            var captured=snapshot.getJSONArray("events");
            long cutoff=captured.getJSONObject(captured.length()-1).getLong("id");
            require(snapshot.getString("state").equals("running") && snapshot.getJSONObject("images").has(image)
                    && cutoff==activeExport.getLong("cutoffEvent"),"running backup lost its cutoff or image");
            call("agent.configure",json("session",session,"projects",json(a,"edit"),"tools",new JSONArray(tools)));
            signal("release-revoke");
            require(waitFor("done").toString().contains("undeclared"),"revoked read succeeded");
            vectorTools();
            providedTool();
            call("agent.configure",json("session",session,"projects",json(),"tools",new JSONArray()));
            call("agent.send",json("session",session,"turn","end","task","checklist:detached"));
            waitFor("done");
            call("agent.exportArchive",json("session",session,"uri",archive.toString(),"backup",true));
            restored=call("agent.importArchive",json("uri",archive.toString())).getString("session");
            require(Arrays.equals(original,Files.readAllBytes(context.getNoBackupFilesDir().toPath().resolve("agent-images/"+restored+"/"+image))),"restored picture");
            require(page(restored).getJSONArray("items").length()==page(session).getJSONArray("items").length(),"restored timeline");
            queue();
        } finally {
            if(archive!=null) context.getContentResolver().delete(archive,null,null);
            if(restored!=null) call("agent.delete",json("session",restored));
            call("agent.delete",json("session",session));
            require(!Files.exists(picture),"attachment not deleted");
            try(var db=profiles()){db.delete("profiles","id=?",new String[]{profile});}
            for(String id:List.of(a,b)) for(Path dir:List.of(context.getFilesDir().toPath().resolve("projects/"+id),context.getNoBackupFilesDir().toPath().resolve("changes/"+id))) {
                if(Files.exists(dir)) try(var paths=Files.walk(dir)){ for(Path p:(Iterable<Path>)paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(p); }
            }
        }
    }
    private JSONObject manifest(Uri uri) throws Exception {
        try(var zip=new ZipInputStream(context.getContentResolver().openInputStream(uri))) {
            for(ZipEntry entry;(entry=zip.getNextEntry())!=null;) if(entry.getName().equals("manifest.json")) {
                var bytes=new ByteArrayOutputStream();
                byte[] buffer=new byte[4096];
                for(int n;(n=zip.read(buffer))!=-1;) bytes.write(buffer,0,n);
                return new JSONObject(bytes.toString("UTF-8"));
            }
        }
        throw new AssertionError("missing manifest");
    }
    private static void require(boolean condition,String message) { if(!condition) throw new AssertionError(message); }
}
