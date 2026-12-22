package dev.atelier.launcher.checks;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.UserHandle;
import dev.flutterlauncher.contract.RunnerPeer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Same signed Home caller and same component, with only the Android user changed. */
final class RunnerUserCheck {
    static void run(Context context, int otherUid, Bundle result) throws Exception {
        Intent intent = new Intent().setClassName(RunnerPeer.RUNNER, RunnerPeer.SERVICE);
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder endpoint) {
                if (intent.getComponent().equals(name) && endpoint.isBinderAlive()) connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) {}
        };
        UserHandle other = UserHandle.getUserHandleForUid(otherUid);
        if (Process.myUserHandle().equals(other)) throw new AssertionError("Expected another Android user");
        if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) throw new AssertionError("No runner");
        try {
            if (!connected.await(10, TimeUnit.SECONDS)) throw new AssertionError("Local runner did not connect");
        } finally {
            context.unbindService(connection);
        }
        try {
            if (context.bindServiceAsUser(intent, connection, Context.BIND_AUTO_CREATE, other))
                context.unbindService(connection);
            throw new AssertionError("Expected Android to reject cross-user bind");
        } catch (SecurityException denied) {
            result.putString("stream", "PASS caller=" + Process.myUid() + " otherRunnerUid=" + otherUid
                    + " sameUserConnected=true crossUserDenied=" + denied.getMessage());
        }
    }
}
