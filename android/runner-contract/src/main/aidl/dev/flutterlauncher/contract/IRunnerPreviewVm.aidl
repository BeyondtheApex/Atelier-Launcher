package dev.flutterlauncher.contract;
import android.os.ParcelFileDescriptor;
import dev.flutterlauncher.contract.IPreviewEnded;

interface IRunnerPreviewVm {
    boolean observe(int protocol, String project, String session, IPreviewEnded observer);
    oneway void forget(IPreviewEnded observer);
    oneway void openWebSocket(int protocol, String session, String headers, in ParcelFileDescriptor channel);
    String frameStats(int protocol, String project, String session);
    String reloadPrepared(int protocol, String project, String session);
    String reloadAssets(int protocol, String project, String session, String path, String revision);
    oneway void capture(int protocol, String project, String session, int edge, in ParcelFileDescriptor channel);
}
