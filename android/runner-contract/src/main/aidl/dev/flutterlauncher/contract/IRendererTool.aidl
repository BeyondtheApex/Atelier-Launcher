package dev.flutterlauncher.contract;
import dev.flutterlauncher.contract.IToolReply;

oneway interface IRendererTool {
    void invoke(String id, String name, String version, String arguments, IToolReply reply);
    void cancel(String id);
    void frame(String request, in android.os.ParcelFileDescriptor output);
}
