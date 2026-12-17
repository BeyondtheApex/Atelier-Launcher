package dev.flutterlauncher.checks;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import dev.flutterlauncher.home.*;
import org.json.JSONObject;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Run only on the QA emulator. The expanded SQLite is staged with adb push. */
final class ReferenceCheck {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static JSONObject tool(Context c, String mode, String query) throws Exception {
        return ReferenceQuery.INSTANCE.run(c,new JSONObject().put("mode",mode).put("query",query));
    }
    static String run(Instrumentation test, Context c) throws Exception {
        var lib=ReferenceLibrary.INSTANCE;
        var web=AgentWeb.INSTANCE;
        var workspace=new File(c.getCacheDir(),"reference-check.sqlite");
        try {
            lib.reset(c);
            var first=tool(c,"operation","dart.input");
            check(first.getJSONArray("results").length()>=3,"No contract and route");
            String old=first.getString("version");
            try (var fd=test.getUiAutomation().executeShellCommand("cat /data/local/tmp/launcher-reference-full.sqlite");
                 var input=new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                Files.copy(input,workspace.toPath(),StandardCopyOption.REPLACE_EXISTING);
            }
            lib.install(c,Uri.fromFile(workspace));
            var result=tool(c,"symbol","FlameGame.update");
            var symbol=result.getJSONArray("results").getJSONObject(0);
            var read=new JSONObject().put("mode","read").put("version",result.getString("version"))
                    .put("query",symbol.getString("path")).put("line",symbol.getInt("first"));
            check(ReferenceQuery.INSTANCE.run(c,read).getString("source").contains("updateTree(dt)"),"Missing Flame source");
            try { ReferenceQuery.INSTANCE.run(c,read.put("version",old)); throw new AssertionError("Old handle accepted"); }
            catch (HostError e) { check("reference_changed".equals(e.code),"Wrong stale handle error"); }
            Files.write(workspace.toPath(),new byte[]{1,2,3});
            try { lib.install(c,Uri.fromFile(workspace)); throw new AssertionError("Invalid reference accepted"); }
            catch (Exception expected) { check(lib.info(c).getVersion().equals(result.getString("version")),"Failed import lost active reference"); }
            var sample=ResourceSnapshot.Companion.sample(c);
            long bytes=sample.getDisk().entrySet().stream().filter(e->DiskGroup.Companion.forPath(e.getKey())==DiskGroup.Reference)
                    .mapToLong(e->e.getValue().getLogical()).sum();
            check(bytes>=lib.info(c).getBytes(),"Missing resource accounting");
            lib.reset(c);
            check(lib.info(c).getVersion().equals(old),"Restore failed");
            check(tool(c,"symbol","FlameGame.update").getJSONArray("results").length()==0,"Old database still active");
            for (var provider : AgentWeb.Provider.values()) {
                var req=web.searchRequest(provider,"https://example.com/search","test-secret","dart test",3);
                String body="{\"results\":[{\"title\":\"T\",\"url\":\"https://example.org/\",\"content\":\"body\"}]}";
                if (provider==AgentWeb.Provider.Brave) {
                    check("test-secret".equals(req.header("X-Subscription-Token")) && "dart test".equals(req.url().queryParameter("q")),"Brave request");
                    body="{\"web\":{\"results\":[{\"title\":\"T\",\"url\":\"https://example.org/\",\"description\":\"<b>body</b>\"}]}}";
                } else if (provider==AgentWeb.Provider.Tavily) {
                    check("POST".equals(req.method()) && "Bearer test-secret".equals(req.header("Authorization")),"Tavily request");
                    var buffer=new okio.Buffer(); req.body().writeTo(buffer);
                    check(new JSONObject(buffer.readUtf8()).getInt("max_results")==3,"Tavily body");
                } else body="<div id='results'><article class='result'><h3><a href='https://example.org/'>T</a></h3><p class='content'>body</p></article></div>";
                check(web.parseResults(provider,"https://example.com/search",body,3).getJSONArray("results").getJSONObject(0).getString("snippet").equals("body"),"Search result mismatch");
            }
            return "PASS: import expanded reference, stale handles, invalid import rollback, source read, resource accounting, restore, three search adapters";
        } finally { workspace.delete();lib.reset(c); }
    }
}

